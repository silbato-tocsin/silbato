import Foundation

public enum WatchlistError: Error, LocalizedError {
    case noPlateColumn
    public var errorDescription: String? { "No plate column selected" }
}

/// One vehicle on a list.
public struct Entry: Hashable {
    public let plate: String      // normalized
    public let rawPlate: String   // as written in the sheet
    public let make, model, color, state, notes, confirmed: String
    /// Name of the list this entry came from; several names, comma separated, if the plate is on more than one list.
    public let listName: String

    init(rawPlate: String, make: String, model: String, color: String, state: String,
         notes: String, confirmed: String, listName: String) {
        self.rawPlate = rawPlate
        self.plate = PlateNormalizer.normalize(rawPlate)
        self.make = make; self.model = model; self.color = color
        self.state = state; self.notes = notes; self.confirmed = confirmed
        self.listName = listName
    }

    func withListName(_ name: String) -> Entry {
        Entry(rawPlate: rawPlate, make: make, model: model, color: color, state: state,
              notes: notes, confirmed: confirmed, listName: name)
    }

    public func describe() -> String {
        [color, make, model].filter { !$0.isEmpty }.joined(separator: " ")
    }
}

/// The network's list of vehicles, built from a Table plus the confirmed ColumnMapping.
public struct Watchlist {
    public let entries: [Entry]
    /// Rows skipped because the plate cell was empty or unusable. Shown to the user after import.
    public let skipped: Int

    init(entries: [Entry], skipped: Int) { self.entries = entries; self.skipped = skipped }

    public static let empty = Watchlist(entries: [], skipped: 0)

    public var size: Int { entries.count }

    public static func from(_ t: Table, mapping m: ColumnMapping, listName: String = "") throws -> Watchlist {
        guard m.usable else { throw WatchlistError.noPlateColumn }
        var order: [String] = []
        var byPlate: [String: Entry] = [:]
        var skipped = 0
        let first = m.hasHeader ? 1 : 0
        if first < t.rows.count {
            for r in first..<t.rows.count {
                let raw = t.cell(r, m.plate)
                let n = PlateNormalizer.normalize(raw)
                if n.count < 2 || n.count > 10 { skipped += 1; continue }
                if byPlate[n] != nil { continue } // duplicates: first row wins
                byPlate[n] = Entry(rawPlate: raw, make: t.cell(r, m.make), model: t.cell(r, m.model),
                                   color: t.cell(r, m.color), state: t.cell(r, m.state),
                                   notes: t.cell(r, m.notes), confirmed: t.cell(r, m.confirmed), listName: listName)
                order.append(n)
            }
        }
        return Watchlist(entries: order.compactMap { byPlate[$0] }, skipped: skipped)
    }

    /// Merge several lists into one for matching. A plate on more than one list keeps the first list's
    /// details and carries every list name, so a match can say where it came from.
    public static func combine(_ lists: [Watchlist]) -> Watchlist {
        var order: [String] = []
        var byPlate: [String: Entry] = [:]
        var skipped = 0
        for w in lists {
            skipped += w.skipped
            for e in w.entries {
                guard let have = byPlate[e.plate] else { byPlate[e.plate] = e; order.append(e.plate); continue }
                if e.listName.isEmpty || have.listName.contains(e.listName) { continue }
                byPlate[e.plate] = have.withListName(have.listName.isEmpty ? e.listName : have.listName + ", " + e.listName)
            }
        }
        return Watchlist(entries: order.compactMap { byPlate[$0] }, skipped: skipped)
    }

    /// Plates added in `newer` and plates removed from `older`, compared by cleaned plate text.
    public static func diff(older: Watchlist, newer: Watchlist) -> (added: Int, removed: Int) {
        let a = Set(older.entries.map { $0.plate }), b = Set(newer.entries.map { $0.plate })
        return (b.subtracting(a).count, a.subtracting(b).count)
    }
}
