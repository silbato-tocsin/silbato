import Foundation

/// Turns per-frame matches into alerts, cutting false alarms from single bad reads.
///
/// PRIVACY RULE (fixed, not a setting): this class only ever receives reads that already matched the list.
/// Plates that do not match are discarded by the caller the moment `PlateMatcher.match` returns nil.
/// Nothing here or anywhere else in the app keeps a log of non-matching plates.
///
/// An alert fires when either:
///   - an exact match is read with OCR confidence >= `strongConfidence`, or
///   - the same list entry is matched in >= `minFrames` reads within `windowMillis`.
/// After firing, the same entry is silenced for `cooldownMillis` so one vehicle does not alert repeatedly.
public final class SightingTracker {

    public struct Config {
        public var minFrames = 3
        public var windowMillis: Int64 = 3000
        public var cooldownMillis: Int64 = 10 * 60 * 1000
        public var strongConfidence: Float = 0.95
        public init() {}
    }

    private let cfg: Config
    private var recent: [String: [Int64]] = [:]
    private var lastAlert: [String: Int64] = [:]

    public init(_ cfg: Config = Config()) { self.cfg = cfg }

    /// Returns true if this matched read should raise an alert now.
    public func offer(_ m: PlateMatcher.Match, ocrConfidence: Float, nowMillis: Int64) -> Bool {
        let key = m.entry.plate
        if let last = lastAlert[key], nowMillis - last < cfg.cooldownMillis { return false }

        var times = recent[key] ?? []
        times.append(nowMillis)
        times.removeAll { nowMillis - $0 > cfg.windowMillis }
        recent[key] = times

        let strong = m.strength == .exact && ocrConfidence >= cfg.strongConfidence
        let needed = m.strength == .near ? cfg.minFrames + 1 : cfg.minFrames
        if strong || times.count >= needed {
            lastAlert[key] = nowMillis
            recent[key] = nil
            return true
        }
        prune(nowMillis)
        return false
    }

    private func prune(_ now: Int64) {
        for (k, v) in recent where v.isEmpty || now - (v.last ?? 0) > cfg.windowMillis { recent[k] = nil }
    }

    public func reset() { recent.removeAll(); lastAlert.removeAll() }
}
