import AVFoundation
import CoreImage
import CoreLocation
import SilbatoCore
import SwiftUI
import UIKit

/// Label with inner padding, for the translucent status and banner boxes.
final class PaddedLabel: UILabel {
    var insets = UIEdgeInsets(top: 6, left: 10, bottom: 6, right: 10)
    override func drawText(in rect: CGRect) { super.drawText(in: rect.inset(by: insets)) }
    override var intrinsicContentSize: CGSize {
        let s = super.intrinsicContentSize
        return CGSize(width: s.width + insets.left + insets.right, height: s.height + insets.top + insets.bottom)
    }
    override func sizeThatFits(_ size: CGSize) -> CGSize {
        let s = super.sizeThatFits(CGSize(width: size.width - insets.left - insets.right, height: size.height))
        return CGSize(width: s.width + insets.left + insets.right, height: s.height + insets.top + insets.bottom)
    }
}

struct ScanScreen: UIViewControllerRepresentable {
    let onStop: () -> Void
    func makeUIViewController(context: Context) -> ScanViewController {
        let vc = ScanViewController(); vc.onStop = onStop; return vc
    }
    func updateUIViewController(_ vc: ScanViewController, context: Context) {}
}

/// The scan screen. Pipeline per frame: camera, then PlateReader, then PlateMatcher. A read that does not
/// match is drawn as a bare bracket and forgotten; a match goes through SightingTracker to the driver alert
/// and the pending list. There is no code path that keeps a non-matching plate.
final class ScanViewController: UIViewController, AVCaptureVideoDataOutputSampleBufferDelegate, CLLocationManagerDelegate {

    var onStop: (() -> Void)?

    private let settings = Settings()
    private let store = Store()
    private let alerts = Alerts()
    private var matcher = PlateMatcher(list: .empty, allowNear: false)
    private let tracker = SightingTracker()
    private var reader: PlateReader?
    private var testMode = false
    private var listSize = 0

    // camera
    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "silbato.session")
    private let analysisQueue = DispatchQueue(label: "silbato.analysis", qos: .userInitiated)
    private let videoOutput = AVCaptureVideoDataOutput()
    private var device: AVCaptureDevice?
    private let previewLayer = AVCaptureVideoPreviewLayer()
    private let ciContext = CIContext()

    // location
    private let locationManager = CLLocationManager()
    private var lastLocation: CLLocation?

    // views
    private let simpleImage = UIImageView()
    private let overlay = PlateOverlayView()
    private let statusLabel = PaddedLabel()
    private let banner = PaddedLabel()
    private var boostButton = UIButton(type: .system)
    private var simpleButton = UIButton(type: .system)
    private var statusLocked = false
    private var showDetails = false

    // flags read on the analysis queue
    private var simpleOn = true
    private var boostOn = true

    // On-screen scan counters. In memory only, reset every time the scan screen opens, never written anywhere.
    private var framesSeen = 0
    private var platesSeen = 0
    private var readErrors = 0
    private var lastError = ""
    private var shownErrors = 0, shownLastError = ""   // main-queue copies for the status line
    private var exportCount = 0          // matches waiting on the phone to export (main queue)
    // Brief de-duplication memory: hashes of recently read plates (randomly salted by Swift per launch),
    // dropped after 8 s. Holds no plate text, just enough to avoid counting one plate many times.
    private var recentReads: [Int: Double] = [:]

    /// One plate followed across frames.
    private final class Track {
        var rect: CGRect
        var at: Double
        var vel = [CGFloat](repeating: 0, count: 4)   // edge speeds, frame px per ms
        var hits = 1
        var counted = false
        var key: Int?                                  // hash of a confident read, never the text
        var state: PlateOverlayView.State = .seen
        init(rect: CGRect, at: Double) { self.rect = rect; self.at = at }
    }
    private var tracks: [Track] = []
    private var lastFrameAt = 0.0
    private var emaFrameMs = 0.0, emaWorkMs = 0.0, emaDetMs = 0.0, emaReadMs = 0.0
    private var lastStatusAt = 0.0
    private var snapshot = (frames: 0, seen: 0, fps: 0.0, work: 0.0, det: 0.0, read: 0.0)

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { .landscape }
    override var prefersStatusBarHidden: Bool { true }
    override var prefersHomeIndicatorAutoHidden: Bool { true }

    // MARK: lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black

        // With no list turned on this is a test scan: plates are found, read and counted, nothing can match.
        let loaded = store.loadWatchlist()
        testMode = loaded == nil
        let list = loaded ?? .empty
        matcher = PlateMatcher(list: list, allowNear: settings.nearMatching)
        listSize = list.size
        exportCount = store.pendingMatches(retentionHours: settings.retentionHours).count
        simpleOn = settings.simpleView
        boostOn = settings.boost

        previewLayer.session = session
        previewLayer.videoGravity = .resizeAspectFill
        view.layer.addSublayer(previewLayer)

        simpleImage.contentMode = .scaleAspectFill
        simpleImage.backgroundColor = .black
        simpleImage.clipsToBounds = true
        view.addSubview(simpleImage)
        view.addSubview(overlay)
        buildControls()
        applySimpleView()

        view.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped(_:))))
        do { reader = try PlateReader(); reader?.boost = boostOn } catch {
            statusLabel.text = error.localizedDescription
        }
        if reader != nil { statusLabel.text = idleStatus() }
        setupLocation()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        UIApplication.shared.isIdleTimerDisabled = true
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: startCamera()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { ok in
                DispatchQueue.main.async { ok ? self.startCamera() : self.cameraDenied() }
            }
        default: cameraDenied()
        }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        UIApplication.shared.isIdleTimerDisabled = false
        sessionQueue.async { if self.session.isRunning { self.session.stopRunning() } }
        locationManager.stopUpdatingLocation()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer.frame = view.bounds
        simpleImage.frame = view.bounds
        overlay.frame = view.bounds
        updateOrientation()
    }

    private func cameraDenied() { statusLabel.text = "Camera access is off. Turn it on in the iOS Settings app." }

    /// Keep the delivered frames upright for the way the phone sits, so plates are read the right way up.
    private func updateOrientation() {
        let o = view.window?.windowScene?.interfaceOrientation ?? .landscapeRight
        let v: AVCaptureVideoOrientation
        switch o {
        case .landscapeLeft: v = .landscapeLeft
        case .portrait: v = .portrait
        case .portraitUpsideDown: v = .portraitUpsideDown
        default: v = .landscapeRight
        }
        if let c = previewLayer.connection, c.isVideoOrientationSupported { c.videoOrientation = v }
        if let c = videoOutput.connection(with: .video), c.isVideoOrientationSupported { c.videoOrientation = v }
    }

    private func startCamera() {
        sessionQueue.async {
            if self.session.inputs.isEmpty {
                self.session.beginConfiguration()
                self.session.sessionPreset = self.session.canSetSessionPreset(.hd1920x1080) ? .hd1920x1080 : .high
                guard let dev = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
                      let input = try? AVCaptureDeviceInput(device: dev), self.session.canAddInput(input) else {
                    self.session.commitConfiguration()
                    DispatchQueue.main.async { self.statusLabel.text = "No back camera available" }
                    return
                }
                self.session.addInput(input)
                self.device = dev
                self.videoOutput.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
                self.videoOutput.alwaysDiscardsLateVideoFrames = true
                self.videoOutput.setSampleBufferDelegate(self, queue: self.analysisQueue)
                if self.session.canAddOutput(self.videoOutput) { self.session.addOutput(self.videoOutput) }
                self.session.commitConfiguration()
            }
            if !self.session.isRunning { self.session.startRunning() }
            DispatchQueue.main.async { self.updateOrientation() }
        }
    }

    // MARK: controls

    private func buildControls() {
        statusLabel.numberOfLines = 0
        statusLabel.textColor = .white
        statusLabel.font = .systemFont(ofSize: 16, weight: .medium)
        statusLabel.backgroundColor = UIColor.black.withAlphaComponent(0.3)
        statusLabel.layer.cornerRadius = 8; statusLabel.clipsToBounds = true
        statusLabel.isUserInteractionEnabled = true
        statusLabel.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(toggleDetails)))
        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(statusLabel)

        banner.numberOfLines = 0
        banner.textAlignment = .center
        banner.textColor = .white
        banner.font = .systemFont(ofSize: 30, weight: .bold)
        banner.backgroundColor = UIColor(red: 0.8, green: 0.1, blue: 0.1, alpha: 0.88)
        banner.layer.cornerRadius = 12; banner.clipsToBounds = true
        banner.isHidden = true
        banner.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(banner)

        styleButton(boostButton, boostOn ? "Boost: on" : "Boost: off")
        boostButton.addTarget(self, action: #selector(toggleBoost), for: .touchUpInside)
        styleButton(simpleButton, "Simple view")
        simpleButton.addTarget(self, action: #selector(toggleSimple), for: .touchUpInside)
        let stop = UIButton(type: .system); styleButton(stop, "Stop")
        stop.addTarget(self, action: #selector(stopTapped), for: .touchUpInside)
        let focus = UIButton(type: .system); styleButton(focus, "Auto focus")
        focus.addTarget(self, action: #selector(autoFocus), for: .touchUpInside)
        let test = UIButton(type: .system); styleButton(test, "Self-test")
        test.addTarget(self, action: #selector(selfTest), for: .touchUpInside)

        let stack = UIStackView(arrangedSubviews: [stop, boostButton, focus, simpleButton, test])
        stack.axis = .vertical; stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)

        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            statusLabel.topAnchor.constraint(equalTo: g.topAnchor, constant: 8),
            statusLabel.leadingAnchor.constraint(equalTo: g.leadingAnchor, constant: 12),
            statusLabel.trailingAnchor.constraint(lessThanOrEqualTo: stack.leadingAnchor, constant: -12),
            stack.topAnchor.constraint(equalTo: g.topAnchor, constant: 8),
            stack.trailingAnchor.constraint(equalTo: g.trailingAnchor, constant: -12),
            banner.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            banner.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            banner.widthAnchor.constraint(lessThanOrEqualTo: view.widthAnchor, multiplier: 0.7),
        ])
    }

    /// Mostly see-through button: faint dark tint, thin light outline, text shadow for legibility.
    private func styleButton(_ b: UIButton, _ title: String) {
        b.setTitle(title, for: .normal)
        b.setTitleColor(.white, for: .normal)
        b.titleLabel?.font = .systemFont(ofSize: 15, weight: .medium)
        b.titleLabel?.layer.shadowColor = UIColor.black.cgColor
        b.titleLabel?.layer.shadowRadius = 2; b.titleLabel?.layer.shadowOpacity = 1; b.titleLabel?.layer.shadowOffset = .zero
        b.backgroundColor = UIColor.black.withAlphaComponent(0.16)
        b.layer.borderWidth = 1
        b.layer.borderColor = UIColor.white.withAlphaComponent(0.47).cgColor
        b.layer.cornerRadius = 10
        b.widthAnchor.constraint(equalToConstant: 112).isActive = true
        b.heightAnchor.constraint(equalToConstant: 38).isActive = true
    }

    @objc private func stopTapped() { onStop?() }

    @objc private func toggleBoost() {
        boostOn.toggle()
        settings.boost = boostOn
        boostButton.setTitle(boostOn ? "Boost: on" : "Boost: off", for: .normal)
        flash(boostOn ? "Boost on: brighter, higher-contrast image for the reader" : "Boost off")
    }

    @objc private func toggleSimple() {
        simpleOn.toggle()
        settings.simpleView = simpleOn
        applySimpleView()
        flash(simpleOn ? "Simple view: black-and-white copy of what is analyzed" : "Live camera view")
    }

    /// Simple view shows the exact frame being analyzed, so brackets land on the plates with no lag.
    private func applySimpleView() {
        previewLayer.isHidden = simpleOn
        simpleImage.isHidden = !simpleOn
    }

    @objc private func toggleDetails() { showDetails.toggle(); if !statusLocked { statusLabel.text = idleStatus() } }

    /// "12 seen · 0 to export · 3 on list". Tap the line for frames, speed and any reader errors.
    private func idleStatus() -> String {
        let short = testMode
            ? "TEST SCAN · \(snapshot.seen) seen · load a list for real matching"
            : "\(snapshot.seen) seen · \(exportCount) to export · \(listSize) on list"
        let errors = shownErrors > 0 ? "\nReader error: \(shownLastError)" : ""
        if !showDetails { return short + errors }
        let fps = snapshot.fps > 0
            ? String(format: "%.1f fps (%d ms: find %d, read %d)", 1000 / snapshot.fps, Int(snapshot.work), Int(snapshot.det), Int(snapshot.read))
            : "starting"
        return "\(short)\n\(snapshot.frames) frames · \(fps)\(errors)"
    }

    private func flash(_ message: String, seconds: Double = 3) {
        statusLocked = true
        statusLabel.text = message
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { self.statusLocked = false; self.statusLabel.text = self.idleStatus() }
    }

    // MARK: focus

    /// Tap to focus and hold: lock focus on the road so the dashboard doesn't steal it.
    @objc private func tapped(_ g: UITapGestureRecognizer) {
        guard let dev = device else { return }
        let p = previewLayer.captureDevicePointConverted(fromLayerPoint: g.location(in: view))
        do {
            try dev.lockForConfiguration()
            if dev.isFocusPointOfInterestSupported && dev.isFocusModeSupported(.autoFocus) {
                dev.focusPointOfInterest = p; dev.focusMode = .autoFocus
            }
            if dev.isExposurePointOfInterestSupported && dev.isExposureModeSupported(.autoExpose) {
                dev.exposurePointOfInterest = p; dev.exposureMode = .autoExpose
            }
            dev.unlockForConfiguration()
            flash("Focus locked here. Tap Auto focus to release.")
        } catch {}
    }

    @objc private func autoFocus() {
        guard let dev = device else { return }
        do {
            try dev.lockForConfiguration()
            if dev.isFocusModeSupported(.continuousAutoFocus) { dev.focusMode = .continuousAutoFocus }
            if dev.isExposureModeSupported(.continuousAutoExposure) { dev.exposureMode = .continuousAutoExposure }
            dev.unlockForConfiguration()
            flash("Auto focus on")
        } catch {}
    }

    // MARK: location

    private func setupLocation() {
        guard settings.locationPolicy != .none else { return }
        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        locationManager.distanceFilter = 25
        locationManager.requestWhenInUseAuthorization()
        locationManager.startUpdatingLocation()
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        lastLocation = locations.last
    }

    // MARK: frame analysis

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard let reader = reader, let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        analyze(pixels, reader)
    }

    private func analyze(_ pixels: CVPixelBuffer, _ r: PlateReader) {
        let t0 = CACurrentMediaTime() * 1000
        let ci = CIImage(cvPixelBuffer: pixels)
        guard let frame = ciContext.createCGImage(ci, from: ci.extent) else { return }
        let w = frame.width, h = frame.height
        r.boost = boostOn
        if simpleOn { publishSimple(frame) }

        // Stage 1: find plates and draw brackets straight away, before any text is read.
        var found: [CGRect] = []
        do { found = try r.detectBoxes(frame) } catch { noteError(error) }
        // Plates are wider than tall; drop boxes of other shapes and specks too small to read.
        let plausible = found.filter { $0.height > 0 && ($0.width / $0.height) >= 1.2 && ($0.width / $0.height) <= 7 && $0.width >= 12 }
        let tDet = CACurrentMediaTime() * 1000
        let now = tDet
        tracks.removeAll { now - $0.at > 3000 }
        recentReads = recentReads.filter { now - $0.value <= 8000 }

        // Follow each box from frame to frame so one plate stays one track.
        var used = Set<ObjectIdentifier>()
        var items: [(CGRect, Track)] = []
        for box in plausible {
            var best: Track?
            var bestOv: CGFloat = 0.1
            for t in tracks where !used.contains(ObjectIdentifier(t)) {
                let age = CGFloat(min(now - t.at, 600))
                let predicted = Self.rect(t.rect.minX + t.vel[0] * age, t.rect.minY + t.vel[1] * age,
                                          t.rect.maxX + t.vel[2] * age, t.rect.maxY + t.vel[3] * age)
                let ov = Self.overlapRatio(predicted, box)
                if ov > bestOv { bestOv = ov; best = t }
            }
            let tr: Track
            if let b = best {
                let dt = CGFloat(now - b.at)
                if dt >= 1 && dt <= 800 {
                    b.vel[0] = 0.5 * b.vel[0] + 0.5 * (box.minX - b.rect.minX) / dt
                    b.vel[1] = 0.5 * b.vel[1] + 0.5 * (box.minY - b.rect.minY) / dt
                    b.vel[2] = 0.5 * b.vel[2] + 0.5 * (box.maxX - b.rect.maxX) / dt
                    b.vel[3] = 0.5 * b.vel[3] + 0.5 * (box.maxY - b.rect.maxY) / dt
                }
                b.rect = box; b.at = now; b.hits += 1
                tr = b
            } else {
                tr = Track(rect: box, at: now); tracks.append(tr)
            }
            used.insert(ObjectIdentifier(tr)); items.append((box, tr))
        }
        func draw() {
            overlay.update(frameWidth: w, frameHeight: h,
                           boxes: items.map { PlateOverlayView.Box(rect: $0.0, state: $0.1.state, vel: $0.1.vel) },
                           capturedAt: t0)
        }
        draw()

        // Stage 2: read the biggest (nearest) plates first, at most 6 per frame, then refresh the colors.
        let order = items.sorted { $0.0.width * $0.0.height > $1.0.width * $1.0.height }.prefix(6)
        for (box, tr) in order {
            var read = PlateRead(text: "", confidence: 0, box: box)
            do { read = try r.readBox(frame, box) } catch { noteError(error) }
            // FIXED PRIVACY RULE: a read that does not match the list is drawn as a bare bracket and then
            // forgotten. Its text is not logged, stored, or sent. The only trace is a hash in recentReads for a
            // few seconds so the on-screen count doesn't double count. Do not add any branch that keeps it longer.
            let readable = !read.text.isEmpty
            let match = readable ? matcher.match(read.text) : nil
            let seen: PlateOverlayView.State = match != nil ? .listed
                : (readable && read.confidence >= 0.8 ? .clear : .seen)
            if seen.rawValue > tr.state.rawValue { tr.state = seen } // colors only move up: yellow, green, red
            if let m = match, tracker.offer(m, ocrConfidence: read.confidence, nowMillis: Self.wallMillis()) {
                let at = Self.wallMillis()
                DispatchQueue.main.async { self.raise(m, at) }
            }
            if readable && read.confidence >= 0.6 {
                tr.key = PlateNormalizer.canonical(PlateNormalizer.normalize(read.text)).hashValue
            }
            // Count a plate once, from its first frame (at low frame rates a passing plate is rarely caught
            // twice), and only if it isn't a plate that was already counted in the last few seconds.
            if !tr.counted {
                tr.counted = true
                if let k = tr.key {
                    if recentReads[k] == nil { platesSeen += 1 }
                    recentReads[k] = now
                } else { platesSeen += 1 }
            } else if let k = tr.key { recentReads[k] = now }
        }
        let tRead = CACurrentMediaTime() * 1000 // the frame itself is never written anywhere
        framesSeen += 1
        draw()

        let done = CACurrentMediaTime() * 1000
        if lastFrameAt != 0 { emaFrameMs = emaFrameMs == 0 ? (t0 - lastFrameAt) : 0.8 * emaFrameMs + 0.2 * (t0 - lastFrameAt) }
        lastFrameAt = t0
        emaDetMs = emaDetMs == 0 ? (tDet - t0) : 0.8 * emaDetMs + 0.2 * (tDet - t0)
        emaReadMs = emaReadMs == 0 ? (tRead - tDet) : 0.8 * emaReadMs + 0.2 * (tRead - tDet)
        emaWorkMs = emaWorkMs == 0 ? (done - t0) : 0.8 * emaWorkMs + 0.2 * (done - t0)
        if done - lastStatusAt > 400 {
            lastStatusAt = done
            let snap = (frames: framesSeen, seen: platesSeen, fps: emaFrameMs, work: emaWorkMs, det: emaDetMs, read: emaReadMs)
            let errs = (readErrors, lastError)
            DispatchQueue.main.async {
                self.snapshot = snap
                self.shownErrors = errs.0; self.shownLastError = errs.1
                if !self.statusLocked { self.statusLabel.text = self.idleStatus() }
            }
        }
    }

    private func noteError(_ e: Error) { readErrors += 1; lastError = String(e.localizedDescription.prefix(60)) }
    private static func wallMillis() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    private static func rect(_ x1: CGFloat, _ y1: CGFloat, _ x2: CGFloat, _ y2: CGFloat) -> CGRect {
        CGRect(x: x1, y: y1, width: max(0, x2 - x1), height: max(0, y2 - y1))
    }
    private static func overlapRatio(_ a: CGRect, _ b: CGRect) -> CGFloat {
        let i = a.intersection(b)
        if i.isNull || i.isEmpty { return 0 }
        let inter = i.width * i.height
        return inter / (a.width * a.height + b.width * b.height - inter)
    }

    /// Black-and-white copy of the frame being analyzed, 320 px wide. With Boost on it gets the same brightness
    /// stretch and shadow lift the plate finder gets, so switching Boost changes this whole view.
    private func publishSimple(_ frame: CGImage) {
        let tw = 320, th = max(1, frame.height * tw / max(frame.width, 1))
        var g = [UInt8](repeating: 0, count: tw * th)
        g.withUnsafeMutableBytes { p in
            guard let ctx = CGContext(data: p.baseAddress, width: tw, height: th, bitsPerComponent: 8, bytesPerRow: tw,
                                      space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue) else { return }
            ctx.interpolationQuality = .medium
            ctx.draw(frame, in: CGRect(x: 0, y: 0, width: tw, height: th))
        }
        if boostOn {
            var hist = [Int](repeating: 0, count: 256)
            for v in g { hist[Int(v)] += 1 }
            var acc = 0, lo = 0, hi = 255
            var gotLo = false
            for i in 0..<256 {
                acc += hist[i]
                if !gotLo && Double(acc) >= Double(g.count) * 0.01 { lo = i; gotLo = true }
                if Double(acc) >= Double(g.count) * 0.995 { hi = i; break }
            }
            if hi - lo < 90 { let c = (lo + hi) / 2; lo = max(c - 45, 0); hi = min(lo + 90, 255) }
            let range = Double(max(hi - lo, 1))
            var table = [UInt8](repeating: 0, count: 256)
            for i in 0..<256 {
                let x = min(1.0, max(0.0, Double(i - lo) / range))
                table[i] = UInt8(min(255.0, max(0.0, pow(x, 0.8) * 255.0)))
            }
            for i in 0..<g.count { g[i] = table[Int(g[i])] }
        }
        guard let provider = CGDataProvider(data: Data(g) as CFData),
              let img = CGImage(width: tw, height: th, bitsPerComponent: 8, bitsPerPixel: 8, bytesPerRow: tw,
                                space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.none.rawValue),
                                provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent) else { return }
        let ui = UIImage(cgImage: img)
        DispatchQueue.main.async { self.simpleImage.image = ui }
    }

    // MARK: alerts

    private func raise(_ m: PlateMatcher.Match, _ now: Int64, saveReport: Bool = true) {
        let dest = settings.destination
        if dest != .verifier {
            alerts.driverAlert()
            let desc = m.entry.describe()
            banner.text = "POSSIBLE MATCH\n\(m.entry.rawPlate)" + (desc.isEmpty ? "" : "\n\(desc)")
            banner.isHidden = false
            DispatchQueue.main.asyncAfter(deadline: .now() + 8) { self.banner.isHidden = true }
        }
        if saveReport && dest != .driver {
            let policy = settings.locationPolicy
            let loc = lastLocation
            let report = MatchReport.text(m, timeMillis: now, policy: policy,
                                          lat: loc?.coordinate.latitude, lon: loc?.coordinate.longitude)
            var area = ""
            if let l = loc, policy != .none { area = policy.format(lat: l.coordinate.latitude, lon: l.coordinate.longitude) }
            store.addMatch(Store.PendingMatch(timeMillis: now, plate: m.entry.plate, report: report, list: m.entry.listName,
                                              listedPlate: m.entry.rawPlate, matchType: m.strength.rawValue, area: area,
                                              vehicle: m.entry.describe(), listing: m.entry.confirmed))
            exportCount = store.pendingMatches(retentionHours: settings.retentionHours).count
        }
    }

    /// Test without printing anything: draws the first plate on the list as an image, reads it with the OCR
    /// model, matches it, and fires the driver alert. Nothing is saved or queued for the verifier.
    @objc private func selfTest() {
        guard let r = reader else { statusLabel.text = "Self-test: plate models missing"; return }
        let target = store.loadWatchlist()?.entries.first?.plate ?? "TEST123"
        statusLocked = true
        statusLabel.text = "Self-test running..."
        analysisQueue.async {
            let renderer = UIGraphicsImageRenderer(size: CGSize(width: 640, height: 200))
            let image = renderer.image { ctx in
                UIColor.white.setFill(); ctx.fill(CGRect(x: 0, y: 0, width: 640, height: 200))
                let style = NSMutableParagraphStyle(); style.alignment = .center
                (target as NSString).draw(in: CGRect(x: 0, y: 30, width: 640, height: 150), withAttributes: [
                    .font: UIFont.boldSystemFont(ofSize: 120), .foregroundColor: UIColor.black, .paragraphStyle: style])
            }
            let read = image.cgImage.flatMap { try? r.readCrop($0) }
            let text = read?.text ?? ""
            let match = text.isEmpty ? nil : self.matcher.match(text)
            DispatchQueue.main.async {
                if text.isEmpty { self.statusLabel.text = "Self-test: could not read the test plate" }
                else if self.testMode { self.statusLabel.text = "Self-test: read \"\(text)\" (test scan, no list to match)" }
                else if match == nil { self.statusLabel.text = "Self-test: read \"\(text)\" but it did not match the list" }
                else { self.statusLabel.text = "Self-test passed: read \"\(text)\", matched the list" }
                if let m = match { self.raise(m, Self.wallMillis(), saveReport: false) }
                DispatchQueue.main.asyncAfter(deadline: .now() + 6) { self.statusLocked = false; self.statusLabel.text = self.idleStatus() }
            }
        }
    }
}
