import CoreGraphics
import Foundation
#if canImport(OnnxRuntimeBindings)
import OnnxRuntimeBindings      // Swift Package Manager build
#else
import onnxruntime_objc          // CocoaPods build (what CI uses)
#endif

/// One plate read from one camera frame. Held in memory only, for the length of one frame.
struct PlateRead {
    var text: String
    var confidence: Float
    var box: CGRect
}

/// Two-stage on-device reader, fully offline:
///   1. a YOLO plate detector finds plate boxes in the frame
///   2. a small OCR model reads the characters in each box
///
/// Built for the open models published with fast-alpr (open-image-models detector and fast-plate-ocr).
/// Model shapes and the character set come from models.json, shared with the Android app.
final class PlateReader {

    enum LoadError: Error, LocalizedError {
        case missing(String)
        var errorDescription: String? {
            switch self { case .missing(let f): return "Plate models missing (\(f)). See docs/MODELS.md" }
        }
    }

    /// Contrast boost for dim or washed-out scenes.
    var boost = true

    private let env: ORTEnv
    private let detSession: ORTSession
    private let ocrSession: ORTSession
    private let detSize: Int
    private let detThreshold: Float
    private let ocrW: Int, ocrH: Int
    private let alphabet: [Character]
    private let padChar: Character
    private let slots: Int

    init() throws {
        guard let cfgURL = Bundle.main.url(forResource: "models", withExtension: "json"),
              let cfgData = try? Data(contentsOf: cfgURL),
              let cfg = try JSONSerialization.jsonObject(with: cfgData) as? [String: Any],
              let det = cfg["detector"] as? [String: Any],
              let ocr = cfg["ocr"] as? [String: Any],
              let detFile = det["file"] as? String, let ocrFile = ocr["file"] as? String else {
            throw LoadError.missing("models.json")
        }
        func path(_ file: String) throws -> String {
            let ns = file as NSString
            guard let p = Bundle.main.path(forResource: ns.deletingPathExtension, ofType: ns.pathExtension) else {
                throw LoadError.missing(file)
            }
            return p
        }
        detSize = det["input_size"] as? Int ?? 640
        detThreshold = Float(det["score_threshold"] as? Double ?? 0.25)
        ocrW = ocr["input_width"] as? Int ?? 128
        ocrH = ocr["input_height"] as? Int ?? 64
        alphabet = Array(ocr["alphabet"] as? String ?? "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_")
        padChar = Array(ocr["pad_char"] as? String ?? "_").first ?? "_"
        slots = ocr["max_slots"] as? Int ?? 10

        let e = try ORTEnv(loggingLevel: ORTLoggingLevel.warning)
        let dOpts = try ORTSessionOptions()
        try dOpts.setIntraOpNumThreads(Int32(max(2, min(4, ProcessInfo.processInfo.activeProcessorCount))))
        try dOpts.setGraphOptimizationLevel(ORTGraphOptimizationLevel.all)
        let oOpts = try ORTSessionOptions()
        try oOpts.setIntraOpNumThreads(2)
        try oOpts.setGraphOptimizationLevel(ORTGraphOptimizationLevel.all)
        env = e
        detSession = try ORTSession(env: e, modelPath: try path(detFile), sessionOptions: dOpts)
        ocrSession = try ORTSession(env: e, modelPath: try path(ocrFile), sessionOptions: oOpts)
    }

    // MARK: stage 1, detection

    /// A wide frame is searched as two overlapping square tiles (left and right), each shrunk to the
    /// detector's input size. That keeps far more of each plate's pixels than shrinking the whole wide frame,
    /// which is what lets plates a few car lengths away be found. Boxes from both tiles are merged.
    func detectBoxes(_ image: CGImage) throws -> [CGRect] {
        let w = image.width, h = image.height
        let tiles: [CGRect] = w > h * 5 / 4
            ? [CGRect(x: 0, y: 0, width: h, height: h), CGRect(x: w - h, y: 0, width: h, height: h)]
            : [CGRect(x: 0, y: 0, width: w, height: h)]
        var found: [(CGRect, Float)] = []
        for t in tiles { found += try detectTile(image, tile: t) }
        return mergeBoxes(found)
    }

    private func area(_ r: CGRect) -> CGFloat { r.width * r.height }

    /// Drops the duplicate when one plate shows up in both tiles (or is cut off by a tile edge).
    private func mergeBoxes(_ found: [(CGRect, Float)]) -> [CGRect] {
        var kept: [CGRect] = []
        for (cand, _) in found.sorted(by: { $0.1 > $1.1 }) {
            var skip = false
            var i = 0
            while i < kept.count {
                let k = kept[i]
                let inter = cand.intersection(k)
                if inter.isNull || inter.isEmpty { i += 1; continue }
                let ia = area(inter)
                let iou = ia / (area(cand) + area(k) - ia)
                if ia / area(cand) > 0.7 { skip = true; break }      // candidate sits inside a kept box
                if ia / area(k) > 0.7 { kept.remove(at: i); continue } // kept box was a cut-off piece of this one
                if iou > 0.4 { skip = true; break }
                i += 1
            }
            if !skip { kept.append(cand) }
        }
        return kept
    }

    private func detectTile(_ image: CGImage, tile: CGRect) throws -> [(CGRect, Float)] {
        let tw = Int(tile.width), th = Int(tile.height)
        guard let tileImg = image.cropping(to: tile) else { return [] }
        let scale = Double(detSize) / Double(max(tw, th))
        let w = max(1, Int(Double(tw) * scale)), h = max(1, Int(Double(th) * scale))
        let padX = (detSize - w) / 2, padY = (detSize - h) / 2

        // Letterbox onto a grey square: RGBX bytes, top row first.
        var px = [UInt8](repeating: 114, count: detSize * detSize * 4)
        px.withUnsafeMutableBytes { p in
            guard let ctx = CGContext(data: p.baseAddress, width: detSize, height: detSize, bitsPerComponent: 8,
                                      bytesPerRow: detSize * 4, space: CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return }
            ctx.interpolationQuality = .high
            ctx.draw(tileImg, in: CGRect(x: padX, y: detSize - padY - h, width: w, height: h))
        }
        if boost { boostDetectorPixels(&px, padX: padX, padY: padY, w: w, h: h) }

        let area = detSize * detSize
        var floats = [Float](repeating: 0, count: 3 * area)
        let inv: Float = 1.0 / 255.0
        for i in 0..<area {
            floats[i] = Float(px[4 * i]) * inv
            floats[area + i] = Float(px[4 * i + 1]) * inv
            floats[2 * area + i] = Float(px[4 * i + 2]) * inv
        }
        let data = NSMutableData(bytes: floats, length: floats.count * MemoryLayout<Float>.size)
        let shape: [NSNumber] = [1, 3, NSNumber(value: detSize), NSNumber(value: detSize)]
        let input = try ORTValue(tensorData: data, elementType: ORTTensorElementDataType.float, shape: shape)
        let outputs = try detSession.run(withInputs: ["images": input], outputNames: ["output0"], runOptions: nil)
        guard let out = outputs["output0"] else { return [] }
        let rows = readFloats(try out.tensorData())  // [N, 7] = batch, x1, y1, x2, y2, class, score

        var boxes: [(CGRect, Float)] = []
        var i = 0
        while i + 7 <= rows.count {
            let score = rows[i + 6]
            if score >= detThreshold {
                let x1 = clamp(Int((Double(rows[i + 1]) - Double(padX)) / scale), 0, tw - 1)
                let y1 = clamp(Int((Double(rows[i + 2]) - Double(padY)) / scale), 0, th - 1)
                let x2 = clamp(Int((Double(rows[i + 3]) - Double(padX)) / scale), x1 + 1, tw)
                let y2 = clamp(Int((Double(rows[i + 4]) - Double(padY)) / scale), y1 + 1, th)
                boxes.append((CGRect(x: Int(tile.minX) + x1, y: Int(tile.minY) + y1, width: x2 - x1, height: y2 - y1), score))
            }
            i += 7
        }
        return boxes
    }

    private func clamp(_ v: Int, _ lo: Int, _ hi: Int) -> Int { max(lo, min(hi, v)) }

    private func readFloats(_ d: NSMutableData) -> [Float] {
        let n = d.length / MemoryLayout<Float>.size
        var a = [Float](repeating: 0, count: n)
        a.withUnsafeMutableBytes { _ = d.getBytes($0.baseAddress!, length: n * MemoryLayout<Float>.size) }
        return a
    }

    // MARK: stage 2, reading

    func readBox(_ image: CGImage, _ box: CGRect) throws -> PlateRead {
        let bounds = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        let r = box.integral.intersection(bounds)
        guard !r.isNull, r.width >= 1, r.height >= 1, let crop = image.cropping(to: r) else {
            return PlateRead(text: "", confidence: 0, box: box)
        }
        return try readCrop(crop, box: box)
    }

    /// Reads characters from an image that is already just a plate (also used by the self-test).
    func readCrop(_ crop: CGImage, box: CGRect? = nil) throws -> PlateRead {
        let b = box ?? CGRect(x: 0, y: 0, width: crop.width, height: crop.height)
        guard let (text, conf) = try recognize(crop) else { return PlateRead(text: "", confidence: 0, box: b) }
        return PlateRead(text: text, confidence: conf, box: b)
    }

    /// Reads the crop as captured, and (with boost on) also with its contrast stretched to the full range;
    /// keeps whichever read is more confident. Stretching rescues dim and shaded plates but can amplify noise
    /// on washed-out ones, so neither pass is trusted blindly.
    private func recognize(_ crop: CGImage) throws -> (String, Float)? {
        let rgb = rgbBytes(crop, width: ocrW, height: ocrH)
        let first = try runOcr(rgb)
        if !boost || (first != nil && first!.1 >= 0.9) { return first }
        let stretched = try stretchedCopy(rgb).flatMap { try runOcr($0) }
        return [first, stretched].compactMap { $0 }.max(by: { $0.1 < $1.1 })
    }

    private func rgbBytes(_ image: CGImage, width: Int, height: Int) -> [UInt8] {
        var rgba = [UInt8](repeating: 0, count: width * height * 4)
        rgba.withUnsafeMutableBytes { p in
            guard let ctx = CGContext(data: p.baseAddress, width: width, height: height, bitsPerComponent: 8,
                                      bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return }
            ctx.interpolationQuality = .high
            ctx.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        }
        var rgb = [UInt8](repeating: 0, count: width * height * 3)
        for i in 0..<(width * height) {
            rgb[3 * i] = rgba[4 * i]; rgb[3 * i + 1] = rgba[4 * i + 1]; rgb[3 * i + 2] = rgba[4 * i + 2]
        }
        return rgb
    }

    private func runOcr(_ rgb: [UInt8]) throws -> (String, Float)? {
        let data = NSMutableData(bytes: rgb, length: rgb.count)
        let shape: [NSNumber] = [1, NSNumber(value: ocrH), NSNumber(value: ocrW), 3]
        let input = try ORTValue(tensorData: data, elementType: ORTTensorElementDataType.uInt8, shape: shape)
        let outputs = try ocrSession.run(withInputs: ["input": input], outputNames: ["plate"], runOptions: nil)
        guard let out = outputs["plate"] else { return nil }
        let flat = readFloats(try out.tensorData())
        let n = alphabet.count
        guard flat.count >= slots * n else { return nil }
        var text = ""
        var minConf: Float = 1
        for s in 0..<slots {
            var best = 0
            var bestP: Float = -1
            for k in 0..<n {
                let p = flat[s * n + k]
                if p > bestP { bestP = p; best = k }
            }
            let ch = alphabet[best]
            if ch != padChar { text.append(ch); minConf = min(minConf, bestP) }
        }
        return text.count >= 2 ? (text, minConf) : nil
    }

    // MARK: contrast helpers

    private func lum(_ r: UInt8, _ g: UInt8, _ b: UInt8) -> Int {
        (Int(r) * 299 + Int(g) * 587 + Int(b) * 114) / 1000
    }

    /// Brightness at the given fractions of the histogram, e.g. 0.02 and 0.98.
    private func percentiles(_ hist: [Int], total: Int, lo loFrac: Double, hi hiFrac: Double) -> (Int, Int) {
        var acc = 0, lo = 0, hi = 255
        var gotLo = false
        for i in 0..<256 {
            acc += hist[i]
            if !gotLo && Double(acc) >= Double(total) * loFrac { lo = i; gotLo = true }
            if Double(acc) >= Double(total) * hiFrac { hi = i; break }
        }
        return (lo, hi)
    }

    private func lut(lo: Int, hi: Int, gamma: Double) -> [UInt8] {
        let range = Double(max(hi - lo, 1))
        return (0..<256).map { i in
            let x = min(1.0, max(0.0, Double(i - lo) / range))
            return UInt8(min(255.0, max(0.0, pow(x, gamma) * 255.0)))
        }
    }

    /// Full-range contrast stretch of a plate crop; nil when the crop is flat (nothing to stretch).
    private func stretchedCopy(_ rgb: [UInt8]) -> [UInt8]? {
        var hist = [Int](repeating: 0, count: 256)
        let n = rgb.count / 3
        for i in 0..<n { hist[lum(rgb[3 * i], rgb[3 * i + 1], rgb[3 * i + 2])] += 1 }
        let (lo, hi) = percentiles(hist, total: n, lo: 0.02, hi: 0.98)
        if hi - lo < 8 { return nil }
        let table = lut(lo: lo, hi: hi, gamma: 1.0)
        return rgb.map { table[Int($0)] }
    }

    /// Detector input boost: stretch brightness over the real image area (not the grey padding) and lift
    /// shadows slightly, so dark car backs in bright scenes are easier to find. The stretch is capped so a
    /// flat, noisy scene is not blown up.
    private func boostDetectorPixels(_ px: inout [UInt8], padX: Int, padY: Int, w: Int, h: Int) {
        var hist = [Int](repeating: 0, count: 256)
        var n = 0
        for y in padY..<min(padY + h, detSize) {
            for x in padX..<min(padX + w, detSize) {
                let i = 4 * (y * detSize + x)
                hist[lum(px[i], px[i + 1], px[i + 2])] += 1
                n += 1
            }
        }
        if n == 0 { return }
        var (lo, hi) = percentiles(hist, total: n, lo: 0.01, hi: 0.995)
        if hi - lo < 90 {
            let c = (lo + hi) / 2
            lo = max(c - 45, 0)
            hi = min(lo + 90, 255)
        }
        let table = lut(lo: lo, hi: hi, gamma: 0.8)
        var i = 0
        let count = detSize * detSize
        while i < count {
            let o = 4 * i
            px[o] = table[Int(px[o])]; px[o + 1] = table[Int(px[o + 1])]; px[o + 2] = table[Int(px[o + 2])]
            i += 1
        }
    }
}
