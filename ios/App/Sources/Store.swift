import Foundation
import SilbatoCore

/// App-private storage. Only two things are ever written:
///   1. imported lists, as named lists with a few kept versions each
///   2. confirmed matches waiting to be sent or exported, auto-deleted after the retention window
///
/// Non-matching plates are never written. There is no code path that receives them.
///
/// Layout under Application Support/silbato/lists/<id>/ :
///   meta.json   name, active flag, current version, version history
///   v<N>.src    the spreadsheet exactly as imported
///   v<N>.map    the confirmed column mapping for that file
final class Store {

    struct Version: Codable { var n: Int; var at: Int64; var count: Int }

    struct ListInfo: Codable, Identifiable {
        var id: String
        var name: String
        var active: Bool
        var current: Int
        var versions: [Version]
        var currentCount: Int { versions.first { $0.n == current }?.count ?? 0 }
    }

    struct ImportResult {
        let info: ListInfo
        let newVersionOfExisting: Bool
        let total: Int, added: Int, removed: Int, skipped: Int
    }

    struct PendingMatch: Codable, Identifiable {
        var timeMillis: Int64
        var plate: String
        var report: String
        var list = ""
        var listedPlate = ""
        var matchType = ""
        var area = ""
        var vehicle = ""
        var listing = ""
        var observed = false
        var id: String { "\(timeMillis)|\(plate)" }
    }

    private struct StoredMapping: Codable {
        var plate, make, model, color, state, notes, confirmed: Int
        var header: Bool
    }

    private let lock = NSLock()
    private let fm = FileManager.default
    private let dir: URL
    private let listsDir: URL
    private let matchesFile: URL
    /// How many older versions are kept besides the current one.
    private let keepOlder = 3

    init() {
        let base = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        var d = base.appendingPathComponent("silbato", isDirectory: true)
        listsDir = d.appendingPathComponent("lists", isDirectory: true)
        matchesFile = d.appendingPathComponent("pending_matches.json")
        try? fm.createDirectory(at: listsDir, withIntermediateDirectories: true)
        // Keep everything out of iCloud and device backups.
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try? d.setResourceValues(values)
        dir = d
    }

    // MARK: lists

    func lists() -> [ListInfo] {
        lock.lock(); defer { lock.unlock() }
        return listsUnlocked()
    }

    private func listsUnlocked() -> [ListInfo] {
        let dirs = (try? fm.contentsOfDirectory(at: listsDir, includingPropertiesForKeys: nil)) ?? []
        return dirs.compactMap { readInfo($0) }.sorted { $0.name.lowercased() < $1.name.lowercased() }
    }

    func importList(name rawName: String, source: Data, mapping: ColumnMapping, table: Table) throws -> ImportResult {
        lock.lock(); defer { lock.unlock() }
        let trimmed = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
        let name = trimmed.isEmpty ? "Untitled list" : trimmed
        let fresh = try Watchlist.from(table, mapping: mapping, listName: name)
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let existing = listsUnlocked().first { $0.name.caseInsensitiveCompare(name) == .orderedSame }

        guard let existing = existing else {
            let id = "l\(now)"
            let d = listsDir.appendingPathComponent(id, isDirectory: true)
            try fm.createDirectory(at: d, withIntermediateDirectories: true)
            try write(source, to: d.appendingPathComponent("v1.src"))
            try write(mappingJSON(mapping), to: d.appendingPathComponent("v1.map"))
            let info = ListInfo(id: id, name: name, active: true, current: 1, versions: [Version(n: 1, at: now, count: fresh.size)])
            try writeInfo(d, info)
            return ImportResult(info: info, newVersionOfExisting: false, total: fresh.size, added: fresh.size, removed: 0, skipped: fresh.skipped)
        }

        let d = listsDir.appendingPathComponent(existing.id, isDirectory: true)
        let previous = loadVersion(existing, existing.current)
        let n = (existing.versions.map { $0.n }.max() ?? 0) + 1
        try write(source, to: d.appendingPathComponent("v\(n).src"))
        try write(mappingJSON(mapping), to: d.appendingPathComponent("v\(n).map"))
        var versions = existing.versions + [Version(n: n, at: now, count: fresh.size)]
        // keep the newest (keepOlder + 1) versions; the new one is always among them
        let keep = Set(versions.sorted { $0.n > $1.n }.prefix(keepOlder + 1).map { $0.n })
        for v in versions where !keep.contains(v.n) {
            secureDelete(d.appendingPathComponent("v\(v.n).src")); secureDelete(d.appendingPathComponent("v\(v.n).map"))
        }
        versions = versions.filter { keep.contains($0.n) }
        var info = existing
        info.current = n; info.versions = versions
        try writeInfo(d, info)
        let diff = previous.map { Watchlist.diff(older: $0, newer: fresh) } ?? (added: fresh.size, removed: 0)
        return ImportResult(info: info, newVersionOfExisting: true, total: fresh.size, added: diff.added, removed: diff.removed, skipped: fresh.skipped)
    }

    func setActive(_ id: String, _ active: Bool) {
        lock.lock(); defer { lock.unlock() }
        let d = listsDir.appendingPathComponent(id, isDirectory: true)
        guard var info = readInfo(d) else { return }
        info.active = active
        try? writeInfo(d, info)
    }

    func rollback(_ id: String, to version: Int) {
        lock.lock(); defer { lock.unlock() }
        let d = listsDir.appendingPathComponent(id, isDirectory: true)
        guard var info = readInfo(d), info.versions.contains(where: { $0.n == version }) else { return }
        info.current = version
        try? writeInfo(d, info)
    }

    func deleteList(_ id: String) {
        lock.lock(); defer { lock.unlock() }
        deleteListUnlocked(id)
    }

    private func deleteListUnlocked(_ id: String) {
        let d = listsDir.appendingPathComponent(id, isDirectory: true)
        for f in (try? fm.contentsOfDirectory(at: d, includingPropertiesForKeys: nil)) ?? [] { secureDelete(f) }
        try? fm.removeItem(at: d)
    }

    /// All active lists merged into one for matching, or nil when nothing is active.
    func loadWatchlist() -> Watchlist? {
        lock.lock(); defer { lock.unlock() }
        let loaded = listsUnlocked().filter { $0.active }.compactMap { loadVersion($0, $0.current) }
        return loaded.isEmpty ? nil : Watchlist.combine(loaded)
    }

    private func loadVersion(_ info: ListInfo, _ n: Int) -> Watchlist? {
        let d = listsDir.appendingPathComponent(info.id, isDirectory: true)
        guard let src = try? Data(contentsOf: d.appendingPathComponent("v\(n).src")),
              let mapData = try? Data(contentsOf: d.appendingPathComponent("v\(n).map")),
              let m = try? JSONDecoder().decode(StoredMapping.self, from: mapData),
              let table = try? SpreadsheetReader.read(src) else { return nil }
        let mapping = ColumnMapping(plate: m.plate, make: m.make, model: m.model, color: m.color, state: m.state,
                                    notes: m.notes, confirmed: m.confirmed, hasHeader: m.header, confidence: 1.0)
        return try? Watchlist.from(table, mapping: mapping, listName: info.name)
    }

    private func readInfo(_ d: URL) -> ListInfo? {
        guard let data = try? Data(contentsOf: d.appendingPathComponent("meta.json")) else { return nil }
        return try? JSONDecoder().decode(ListInfo.self, from: data)
    }

    private func writeInfo(_ d: URL, _ info: ListInfo) throws {
        try write(try JSONEncoder().encode(info), to: d.appendingPathComponent("meta.json"))
    }

    private func mappingJSON(_ m: ColumnMapping) throws -> Data {
        try JSONEncoder().encode(StoredMapping(plate: m.plate, make: m.make, model: m.model, color: m.color,
                                               state: m.state, notes: m.notes, confirmed: m.confirmed, header: m.hasHeader))
    }

    // MARK: confirmed matches

    func addMatch(_ m: PendingMatch) {
        lock.lock(); defer { lock.unlock() }
        var all = readMatches()
        all.append(m)
        saveMatches(all)
    }

    func pendingMatches(retentionHours: Int) -> [PendingMatch] {
        lock.lock(); defer { lock.unlock() }
        let cutoff = Int64(Date().timeIntervalSince1970 * 1000) - Int64(retentionHours) * 3_600_000
        let all = readMatches()
        let kept = all.filter { $0.timeMillis >= cutoff }
        if kept.count != all.count { saveMatches(kept) }
        return kept
    }

    /// Records which pending matches the verifier noted agents with; every other pending match is set to not noted.
    func setObserved(_ keys: Set<String>) {
        lock.lock(); defer { lock.unlock() }
        var all = readMatches()
        for i in all.indices { all[i].observed = keys.contains(all[i].id) }
        saveMatches(all)
    }

    func clearMatches() {
        lock.lock(); defer { lock.unlock() }
        secureDelete(matchesFile)
    }

    private func readMatches() -> [PendingMatch] {
        guard let data = try? Data(contentsOf: matchesFile) else { return [] }
        return (try? JSONDecoder().decode([PendingMatch].self, from: data)) ?? []
    }

    private func saveMatches(_ all: [PendingMatch]) {
        if let data = try? JSONEncoder().encode(all) { try? write(data, to: matchesFile) }
    }

    // MARK: wipe

    /// One-tap wipe: every list, every version, and all pending matches.
    func wipeAll() {
        lock.lock(); defer { lock.unlock() }
        for l in listsUnlocked() { deleteListUnlocked(l.id) }
        secureDelete(matchesFile)
    }

    private func write(_ data: Data, to url: URL) throws {
        try data.write(to: url, options: [.atomic, .completeFileProtection])
    }

    /// Overwrite before deleting. Flash storage limits how much this guarantees; device encryption does the rest.
    private func secureDelete(_ url: URL) {
        guard fm.fileExists(atPath: url.path) else { return }
        if let size = (try? fm.attributesOfItem(atPath: url.path))?[.size] as? Int, size > 0 {
            try? Data(count: size).write(to: url)
        }
        try? fm.removeItem(at: url)
    }
}
