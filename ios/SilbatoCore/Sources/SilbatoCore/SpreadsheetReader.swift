import Foundation

public enum SpreadsheetError: Error, LocalizedError {
    case unreadable(String)
    public var errorDescription: String? {
        switch self { case .unreadable(let m): return "Could not read spreadsheet: \(m)" }
    }
}

/// Reads whatever spreadsheet a network hands over: CSV, TSV, semicolon-separated text, or .xlsx.
/// No fixed format is required; column meaning is worked out later by `ColumnDetector`.
public enum SpreadsheetReader {

    public static func read(_ data: Data, fileName: String = "") throws -> Table {
        if isZip(data) { return try readXlsx(data) }
        let bytes = stripBom(data)
        guard let text = String(data: bytes, encoding: .utf8) ?? String(data: bytes, encoding: .isoLatin1) else {
            throw SpreadsheetError.unreadable("text encoding not recognised")
        }
        return readDelimited(text)
    }

    // ---------- delimited text ----------

    public static func readDelimited(_ text: String) -> Table {
        let s = Array(text.unicodeScalars) // scalars, so "\r\n" is two items as in the Java version
        let delim = guessDelimiter(s)
        var rows: [[String]] = []
        var row: [String] = []
        var field = String.UnicodeScalarView()
        var inQuotes = false
        var i = 0
        while i < s.count {
            let c = s[i]
            if inQuotes {
                if c == "\"" {
                    if i + 1 < s.count && s[i + 1] == "\"" { field.append("\""); i += 1 } else { inQuotes = false }
                } else { field.append(c) }
            } else if c == "\"" {
                inQuotes = true
            } else if c == delim {
                row.append(String(field)); field = String.UnicodeScalarView()
            } else if c == "\n" || c == "\r" {
                if c == "\r" && i + 1 < s.count && s[i + 1] == "\n" { i += 1 }
                row.append(String(field)); field = String.UnicodeScalarView()
                rows.append(row); row = []
            } else { field.append(c) }
            i += 1
        }
        if !field.isEmpty || !row.isEmpty { row.append(String(field)); rows.append(row) }
        return Table(rows: rows)
    }

    static func guessDelimiter(_ s: [Unicode.Scalar]) -> Unicode.Scalar {
        let sample = s.prefix(4000)
        var best: Unicode.Scalar = ","
        var bestCount = -1
        for d in [",", "\t", ";", "|"] as [Unicode.Scalar] {
            var count = 0
            var q = false
            for c in sample {
                if c == "\"" { q.toggle() } else if c == d && !q { count += 1 }
            }
            if count > bestCount { bestCount = count; best = d }
        }
        return best
    }

    // ---------- xlsx ----------

    static func readXlsx(_ data: Data) throws -> Table {
        let zip = try ZipReader(data)
        var shared: [String] = []
        if let ss = try zip.read("xl/sharedStrings.xml") { shared = try parseSharedStrings(ss) }
        guard let path = try firstSheetPath(zip), let sheet = try zip.read(path) else {
            throw SpreadsheetError.unreadable("No worksheet found in spreadsheet")
        }
        return Table(rows: try parseSheet(sheet, shared: shared))
    }

    private static func parseSharedStrings(_ xml: Data) throws -> [String] {
        var out: [String] = []
        var cur = ""
        var inSI = false, inT = false, inPh = false
        try XMLScan.run(xml) { s in
            s.onStart = { name, _ in
                switch name {
                case "si": inSI = true; cur = ""
                case "rPh": inPh = true
                case "t": if inSI && !inPh { inT = true }
                default: break
                }
            }
            s.onEnd = { name in
                switch name {
                case "si": inSI = false; out.append(cur)
                case "rPh": inPh = false
                case "t": inT = false
                default: break
                }
            }
            s.onText = { t in if inT { cur += t } }
        }
        return out
    }

    private static func parseSheet(_ xml: Data, shared: [String]) throws -> [[String]] {
        var grid: [Int: [Int: String]] = [:]
        var rowIndex = -1
        var nextCol = 0
        var ref = "", type = "", value = ""
        var inC = false, inV = false, inT = false
        try XMLScan.run(xml) { s in
            s.onStart = { name, attrs in
                switch name {
                case "row":
                    if let r = attrs["r"], let n = Int(r) { rowIndex = n - 1 } else { rowIndex += 1 }
                    nextCol = 0
                case "c":
                    inC = true; ref = attrs["r"] ?? ""; type = attrs["t"] ?? ""; value = ""
                case "v": if inC { inV = true }
                case "t": if inC { inT = true }
                default: break
                }
            }
            s.onEnd = { name in
                switch name {
                case "v": inV = false
                case "t": inT = false
                case "c":
                    inC = false
                    var r = max(rowIndex, 0), c = nextCol
                    if !ref.isEmpty, let rc = SpreadsheetReader.parseRef(ref) { r = rc.row; c = rc.col }
                    nextCol = c + 1
                    var v = value
                    if type == "s" {
                        if let idx = Int(value.trimmingCharacters(in: .whitespacesAndNewlines)), idx >= 0, idx < shared.count {
                            v = shared[idx]
                        } else { v = "" }
                    }
                    grid[r, default: [:]][c] = v
                default: break
                }
            }
            s.onText = { t in if inV || inT { value += t } }
        }
        var rows: [[String]] = []
        for r in grid.keys.sorted() {
            guard let cells = grid[r], let maxCol = cells.keys.max() else { continue }
            rows.append((0...maxCol).map { cells[$0] ?? "" })
        }
        return rows
    }

    /// Resolve the first sheet listed in the workbook; fall back to the lowest-numbered sheet file.
    private static func firstSheetPath(_ zip: ZipReader) throws -> String? {
        if let wb = try? zip.read("xl/workbook.xml"), let rels = try? zip.read("xl/_rels/workbook.xml.rels") {
            var rid: String? = nil
            try? XMLScan.run(wb) { s in
                s.onStart = { name, attrs in
                    if name == "sheet" && rid == nil {
                        rid = attrs.first(where: { $0.key == "id" || $0.key.hasSuffix(":id") })?.value
                    }
                }
            }
            if let rid = rid {
                var target: String? = nil
                try? XMLScan.run(rels) { s in
                    s.onStart = { name, attrs in
                        if name == "Relationship" && attrs["Id"] == rid { target = attrs["Target"] }
                    }
                }
                if var t = target {
                    t = t.hasPrefix("/") ? String(t.dropFirst()) : "xl/" + t
                    if zip.names.contains(t) { return t }
                }
            }
        }
        return zip.names.filter { $0.hasPrefix("xl/worksheets/sheet") }.sorted().first
    }

    static func parseRef(_ ref: String) -> (row: Int, col: Int)? {
        var col = 0
        var digits = ""
        for u in ref.unicodeScalars {
            if (u.value >= 65 && u.value <= 90) || (u.value >= 97 && u.value <= 122) {
                if !digits.isEmpty { return nil }
                col = col * 26 + Int(u.value & 0x1F)
            } else if u.value >= 48 && u.value <= 57 { digits.unicodeScalars.append(u) }
        }
        guard col > 0, let r = Int(digits), r > 0 else { return nil }
        return (r - 1, col - 1)
    }

    // ---------- helpers ----------

    private static func isZip(_ d: Data) -> Bool {
        d.count > 3 && d[d.startIndex] == 0x50 && d[d.startIndex + 1] == 0x4B && d[d.startIndex + 2] == 3 && d[d.startIndex + 3] == 4
    }

    private static func stripBom(_ d: Data) -> Data {
        if d.count >= 3 && d[d.startIndex] == 0xEF && d[d.startIndex + 1] == 0xBB && d[d.startIndex + 2] == 0xBF {
            return d.subdata(in: (d.startIndex + 3)..<d.endIndex)
        }
        return d
    }
}

/// A tiny wrapper over Foundation's XMLParser that reports element starts, ends and text with namespace
/// prefixes stripped. External entities and DTDs are never fetched.
final class XMLScan: NSObject, XMLParserDelegate {
    var onStart: (String, [String: String]) -> Void = { _, _ in }
    var onEnd: (String) -> Void = { _ in }
    var onText: (String) -> Void = { _ in }

    static func run(_ data: Data, _ configure: (XMLScan) -> Void) throws {
        let scan = XMLScan()
        configure(scan)
        let p = XMLParser(data: data)
        p.shouldResolveExternalEntities = false
        p.delegate = scan
        guard p.parse() else {
            throw SpreadsheetError.unreadable(p.parserError?.localizedDescription ?? "bad XML")
        }
    }

    private func local(_ n: String) -> String { n.split(separator: ":").last.map(String.init) ?? n }

    func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?,
                qualifiedName qName: String?, attributes attributeDict: [String: String] = [:]) {
        onStart(local(elementName), attributeDict)
    }
    func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) {
        onEnd(local(elementName))
    }
    func parser(_ parser: XMLParser, foundCharacters string: String) { onText(string) }
}
