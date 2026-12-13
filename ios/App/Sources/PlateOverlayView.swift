import UIKit

/// Draws corner brackets over every plate the detector finds, so the driver can see scanning works.
/// Yellow = plate found but not read reliably, green = read and not on the list, red = on the list.
/// No plate text is drawn for non-matches, and boxes live in memory for a few seconds only, so a plate
/// that flashes by stays marked long enough to notice.
final class PlateOverlayView: UIView {

    enum State: Int { case seen = 0, clear = 1, listed = 2 }

    /// `vel` = how fast each edge is moving, in frame pixels per millisecond (left, top, right, bottom).
    struct Box {
        var rect: CGRect
        var state: State
        var vel: [CGFloat] = [0, 0, 0, 0]
    }

    private struct Stamped { var box: Box; var at: Double }  // `at` in ms of CACurrentMediaTime

    private var live: [Stamped] = []
    private var frameW: CGFloat = 0, frameH: CGFloat = 0
    private let maxProjectMillis = 600.0
    private var link: CADisplayLink?
    private let lock = NSLock()

    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = false
        backgroundColor = .clear
        isUserInteractionEnabled = false
    }
    required init?(coder: NSCoder) { fatalError("not used") }

    private func ttl(_ s: State) -> Double {
        switch s { case .seen: return 2500; case .clear: return 3500; case .listed: return 5000 }
    }

    /// Called from the analysis queue; boxes are in the pixel coordinates of the (already upright) frame.
    func update(frameWidth: Int, frameHeight: Int, boxes: [Box], capturedAt: Double) {
        lock.lock()
        frameW = CGFloat(frameWidth); frameH = CGFloat(frameHeight)
        // Same-frame entries are replaced (first draw, then the recolored draw). Older entries stay,
        // unless a new box now covers the same plate.
        live.removeAll { $0.at == capturedAt }
        let clock = CACurrentMediaTime() * 1000
        live.removeAll { old in
            let age = CGFloat(min(clock - old.at, maxProjectMillis))
            let r = old.box.rect, v = old.box.vel
            let proj = CGRect(x: r.minX + v[0] * age, y: r.minY + v[1] * age,
                              width: r.width + (v[2] - v[0]) * age, height: r.height + (v[3] - v[1]) * age)
            return boxes.contains { overlaps(proj, $0.rect) }
        }
        for b in boxes { live.append(Stamped(box: b, at: capturedAt)) }
        lock.unlock()
        DispatchQueue.main.async { self.startRedraw() }
    }

    private func overlaps(_ a: CGRect, _ b: CGRect) -> Bool {
        let i = a.intersection(b)
        if i.isNull || i.isEmpty { return false }
        return i.width * i.height / min(a.width * a.height, b.width * b.height) > 0.25
    }

    private func startRedraw() {
        setNeedsDisplay()
        if link == nil {
            let l = CADisplayLink(target: self, selector: #selector(tick))
            l.preferredFramesPerSecond = 30
            l.add(to: .main, forMode: .common)
            link = l
        }
    }

    @objc private func tick() {
        setNeedsDisplay()
        lock.lock(); let empty = live.isEmpty; lock.unlock()
        if empty { link?.invalidate(); link = nil }
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        let now = CACurrentMediaTime() * 1000
        lock.lock()
        live.removeAll { now - $0.at > ttl($0.box.state) }
        let items = live; let fw = frameW, fh = frameH
        lock.unlock()
        if items.isEmpty || fw == 0 || fh == 0 { return }

        // Same fill-the-screen mapping as the camera preview: scale to cover, crop the overflow evenly.
        let scale = max(bounds.width / fw, bounds.height / fh)
        let dx = (bounds.width - fw * scale) / 2, dy = (bounds.height - fh * scale) / 2
        ctx.setLineCap(.round)

        for s in items {
            // Project the box forward by how old the frame is, so it sits where the plate is now.
            let age = CGFloat(min(now - s.at, maxProjectMillis))
            let r = s.box.rect, v = s.box.vel
            let x1 = (r.minX + v[0] * age) * scale + dx, y1 = (r.minY + v[1] * age) * scale + dy
            let x2 = (r.maxX + v[2] * age) * scale + dx, y2 = (r.maxY + v[3] * age) * scale + dy
            let len = min(x2 - x1, y2 - y1) * 0.3
            let color: UIColor, width: CGFloat
            switch s.box.state {
            case .listed: color = UIColor(red: 1, green: 0.24, blue: 0.24, alpha: 1); width = 5.5
            case .clear: color = UIColor(red: 0.24, green: 0.86, blue: 0.35, alpha: 1); width = 4
            case .seen: color = UIColor(red: 1, green: 0.84, blue: 0, alpha: 1); width = 4
            }
            // fade over the last third of the bracket's life
            let life = ttl(s.box.state), left = life - (now - s.at)
            let alpha = left > life / 3 ? 1.0 : max(0.16, left / (life / 3))

            let corners: [(CGPoint, CGPoint)] = [
                (CGPoint(x: x1, y: y1), CGPoint(x: x1 + len, y: y1)), (CGPoint(x: x1, y: y1), CGPoint(x: x1, y: y1 + len)),
                (CGPoint(x: x2, y: y1), CGPoint(x: x2 - len, y: y1)), (CGPoint(x: x2, y: y1), CGPoint(x: x2, y: y1 + len)),
                (CGPoint(x: x1, y: y2), CGPoint(x: x1 + len, y: y2)), (CGPoint(x: x1, y: y2), CGPoint(x: x1, y: y2 - len)),
                (CGPoint(x: x2, y: y2), CGPoint(x: x2 - len, y: y2)), (CGPoint(x: x2, y: y2), CGPoint(x: x2, y: y2 - len)),
            ]
            // dark underlay so the brackets stay visible against bright sky and pale cars
            for (pass, w, c) in [(0, width + 4, UIColor.black.withAlphaComponent(0.67 * alpha)),
                                 (1, width, color.withAlphaComponent(alpha))] as [(Int, CGFloat, UIColor)] {
                _ = pass
                ctx.setStrokeColor(c.cgColor); ctx.setLineWidth(w)
                for (a, b) in corners { ctx.move(to: a); ctx.addLine(to: b) }
                ctx.strokePath()
            }
            if s.box.state == .listed {
                let text = "LISTED" as NSString
                let attrs: [NSAttributedString.Key: Any] = [.font: UIFont.boldSystemFont(ofSize: 16), .foregroundColor: UIColor.white]
                let size = text.size(withAttributes: attrs)
                let bg = CGRect(x: x1, y: y1 - size.height - 8, width: size.width + 12, height: size.height + 4)
                ctx.setFillColor(UIColor(red: 0.78, green: 0.12, blue: 0.12, alpha: 0.8 * alpha).cgColor)
                ctx.fill(bg)
                text.draw(at: CGPoint(x: bg.minX + 6, y: bg.minY + 2), withAttributes: attrs)
            }
        }
    }
}
