import Foundation

/// A plain grid of strings read from a spreadsheet. Row 0 of the source may or may not be a header.
public struct Table {
    public let rows: [[String]]

    public init(rows: [[String]]) {
        self.rows = rows.filter { r in
            r.contains { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        }
    }

    public var columnCount: Int { rows.map { $0.count }.max() ?? 0 }
    public var isEmpty: Bool { rows.isEmpty }

    public func cell(_ row: Int, _ col: Int) -> String {
        if row < 0 || row >= rows.count { return "" }
        let r = rows[row]
        if col < 0 || col >= r.count { return "" }
        return r[col].trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
