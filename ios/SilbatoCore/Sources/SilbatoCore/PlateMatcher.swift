import Foundation

/// Compares a plate read off the camera against the list.
///
/// Three strengths of match:
///   exact       the cleaned text is identical
///   confusable  identical once commonly confused characters are folded (8/B, 0/O, 5/S...)
///   near        one character off after folding (dropped, extra, or wrong); only for plates of 5+ characters
///
/// Lookups are hash-based (including a one-deletion index for near), so lists of tens of thousands stay fast.
public final class PlateMatcher {

    public enum Strength: String { case exact = "EXACT", confusable = "CONFUSABLE", near = "NEAR" }

    public struct Match {
        public let entry: Entry
        public let strength: Strength
        public let readText: String
    }

    private var exact: [String: Entry] = [:]
    private var canonical: [String: [Entry]] = [:]
    private var deletions: [String: [Entry]] = [:]
    private let allowNear: Bool

    public init(list: Watchlist, allowNear: Bool) {
        self.allowNear = allowNear
        for e in list.entries {
            exact[e.plate] = e
            let c = PlateNormalizer.canonical(e.plate)
            canonical[c, default: []].append(e)
            if c.count >= 5 {
                for d in PlateMatcher.oneDeletions(c) { deletions[d, default: []].append(e) }
                deletions[c, default: []].append(e)
            }
        }
    }

    /// Returns the best match, or nil. A nil result must be dropped by the caller, never stored.
    public func match(_ readText: String) -> Match? {
        let n = PlateNormalizer.normalize(readText)
        if n.count < 2 { return nil }
        if let e = exact[n] { return Match(entry: e, strength: .exact, readText: n) }

        let c = PlateNormalizer.canonical(n)
        if let cs = canonical[c], let first = cs.first { return Match(entry: first, strength: .confusable, readText: n) }

        if !allowNear || c.count < 4 { return nil }
        var candidates: [String: Entry] = [:]
        for k in PlateMatcher.oneDeletions(c) + [c] {
            if let hit = deletions[k] { for e in hit { candidates[e.plate] = e } }
        }
        var best: Entry? = nil
        for cand in candidates.values {
            let cc = PlateNormalizer.canonical(cand.plate)
            if cc.count >= 5 && PlateMatcher.editDistanceAtMostOne(c, cc) {
                if best == nil || cand.plate < best!.plate { best = cand }
            }
        }
        guard let b = best else { return nil }
        return Match(entry: b, strength: .near, readText: n)
    }

    static func oneDeletions(_ s: String) -> [String] {
        let chars = Array(s)
        return (0..<chars.count).map { i in
            var c = chars; c.remove(at: i); return String(c)
        }
    }

    static func editDistanceAtMostOne(_ x: String, _ y: String) -> Bool {
        var a = Array(x), b = Array(y)
        if abs(a.count - b.count) > 1 { return false }
        if a.count > b.count { swap(&a, &b) }
        let la = a.count, lb = b.count
        var i = 0, j = 0, edits = 0
        while i < la && j < lb {
            if a[i] == b[j] { i += 1; j += 1; continue }
            edits += 1
            if edits > 1 { return false }
            if la == lb { i += 1; j += 1 } else { j += 1 }
        }
        return edits + (lb - j) + (la - i) <= 1
    }
}
