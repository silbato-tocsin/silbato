import Foundation

/// Guesses which column holds plates (and, optionally, make, model, color, state, notes) in a spreadsheet
/// with no required format. The guess is always shown to the user to confirm or change.
///
/// Scoring uses two signals: header words (English and Spanish) and what the values look like.
public enum ColumnDetector {

    private static let plateWords = ["plate", "plates", "license", "licence", "lic", "tag", "tags", "lp", "registration", "reg",
        "placa", "placas", "matricula", "patente", "numero de placa", "no placa", "plate number"]
    private static let makeWords = ["make", "marca", "manufacturer", "brand", "fabricante"]
    private static let modelWords = ["model", "modelo"]
    private static let colorWords = ["color", "colour", "colores"]
    private static let stateWords = ["state", "estado", "st", "jurisdiction", "province"]
    private static let notesWords = ["notes", "note", "notas", "nota", "description", "descripcion", "comments", "comentarios",
        "details", "detalles", "vehicle", "vehiculo"]
    private static let confirmedWords = ["confirmed", "last seen", "date", "fecha", "verified", "verificado", "updated", "visto"]

    private static let colors: Set<String> = ["white", "black", "silver", "gray", "grey", "blue", "red", "green", "tan", "gold",
        "brown", "beige", "maroon", "blanco", "blanca", "negro", "negra", "plata", "gris", "azul", "rojo", "roja", "verde",
        "cafe", "dorado"]
    private static let makes: Set<String> = ["ford", "chevrolet", "chevy", "dodge", "ram", "gmc", "toyota", "honda", "nissan",
        "jeep", "chrysler", "hyundai", "kia", "tesla", "subaru", "mazda", "volkswagen", "vw", "bmw", "mercedes", "lexus",
        "acura", "cadillac", "lincoln", "buick", "infiniti", "mitsubishi", "audi", "volvo"]

    enum ValueKind { case plate, make, color }

    public static func detect(_ t: Table) -> ColumnMapping {
        let cols = t.columnCount
        if t.isEmpty || cols == 0 {
            return ColumnMapping(plate: -1, make: -1, model: -1, color: -1, state: -1, notes: -1, confirmed: -1,
                                 hasHeader: false, confidence: 0)
        }
        let header = looksLikeHeader(t)
        let start = header ? 1 : 0

        var bestPlate = 0.0
        var plateCol = -1
        for c in 0..<cols {
            var s = header ? headerScore(t.cell(0, c), plateWords) * 2.0 : 0
            s += valueShare(t, c, start, .plate) * 3.0
            if s > bestPlate { bestPlate = s; plateCol = c }
        }
        // A plate column needs real evidence in its values, not just a header word.
        if plateCol >= 0 && valueShare(t, plateCol, start, .plate) < 0.5 {
            plateCol = -1
            bestPlate = 0
        }

        let make = pick(t, header, start, makeWords, .make, [plateCol])
        let color = pick(t, header, start, colorWords, .color, [plateCol, make])
        let model = header ? pickByHeader(t, modelWords, [plateCol, make, color]) : -1
        let state = header ? pickByHeader(t, stateWords, [plateCol, make, color, model]) : -1
        let notes = header ? pickByHeader(t, notesWords, [plateCol, make, color, model, state]) : -1
        let confirmed = header ? pickByHeader(t, confirmedWords, [plateCol, make, color, model, state, notes]) : -1

        let confidence = min(1.0, bestPlate / 5.0)
        return ColumnMapping(plate: plateCol, make: make, model: model, color: color, state: state, notes: notes,
                             confirmed: confirmed, hasHeader: header, confidence: confidence)
    }

    static func looksLikeHeader(_ t: Table) -> Bool {
        if t.rows.count < 2 { return false }
        let cols = t.columnCount
        var headerHits = 0, plateLikeInFirst = 0
        let all = [plateWords, makeWords, modelWords, colorWords, stateWords, notesWords, confirmedWords]
        for c in 0..<cols {
            let h = t.cell(0, c)
            for words in all where headerScore(h, words) > 0 { headerHits += 1; break }
            if PlateNormalizer.looksLikePlate(h) { plateLikeInFirst += 1 }
        }
        if headerHits > 0 { return true }
        // No recognised words: treat row 0 as a header only if it has no plate-like values but row 1 does.
        var plateLikeInSecond = 0
        for c in 0..<cols where PlateNormalizer.looksLikePlate(t.cell(1, c)) { plateLikeInSecond += 1 }
        return plateLikeInFirst == 0 && plateLikeInSecond > 0
    }

    static func headerScore(_ header: String, _ words: [String]) -> Double {
        let h = fold(header)
        if h.isEmpty { return 0 }
        var best = 0.0
        let tokens = h.components(separatedBy: CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyz0123456789").inverted)
        for w in words {
            if h == w { return 1.0 }
            if tokens.contains(w) { best = max(best, 0.8) }
            if w.contains(" ") && h.contains(w) { best = max(best, 0.8) }
        }
        return best
    }

    static func valueShare(_ t: Table, _ col: Int, _ start: Int, _ kind: ValueKind) -> Double {
        var total = 0, hits = 0
        let limit = min(t.rows.count, start + 200)
        if start < limit {
            for r in start..<limit {
                let v = t.cell(r, col)
                if v.isEmpty { continue }
                total += 1
                let f = fold(v)
                switch kind {
                case .plate:
                    if PlateNormalizer.looksLikePlate(v) && !isDateLike(v) { hits += 1 }
                case .make:
                    if let first = f.split(whereSeparator: { $0.isWhitespace }).first, makes.contains(String(first)) { hits += 1 }
                case .color:
                    if let first = f.split(whereSeparator: { $0.isWhitespace || $0 == "/" }).first, colors.contains(String(first)) { hits += 1 }
                }
            }
        }
        return total == 0 ? 0 : Double(hits) / Double(total)
    }

    private static func isDateLike(_ v: String) -> Bool {
        v.range(of: "^\\d{1,4}[-/.]\\d{1,2}[-/.]\\d{1,4}$", options: .regularExpression) != nil
            || v.range(of: "^\\d{5}(\\.\\d+)?$", options: .regularExpression) != nil
    }

    private static func pick(_ t: Table, _ header: Bool, _ start: Int, _ words: [String], _ kind: ValueKind, _ exclude: [Int]) -> Int {
        var best = -1
        var bestScore = 0.0
        for c in 0..<t.columnCount where !exclude.contains(c) {
            let s = (header ? headerScore(t.cell(0, c), words) * 2.0 : 0) + valueShare(t, c, start, kind) * 2.0
            if s > bestScore { bestScore = s; best = c }
        }
        return bestScore >= 1.0 ? best : -1
    }

    private static func pickByHeader(_ t: Table, _ words: [String], _ exclude: [Int]) -> Int {
        var best = -1
        var bestScore = 0.0
        for c in 0..<t.columnCount where !exclude.contains(c) {
            let s = headerScore(t.cell(0, c), words)
            if s > bestScore { bestScore = s; best = c }
        }
        return best
    }

    /// Lowercase, strip accents, collapse whitespace. "Matrícula" becomes "matricula".
    static func fold(_ s: String) -> String {
        let n = s.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: Locale(identifier: "en_US_POSIX"))
        let cleaned = n.lowercased().replacingOccurrences(of: "_", with: " ").replacingOccurrences(of: "#", with: " ")
        return cleaned.split(whereSeparator: { $0.isWhitespace }).joined(separator: " ")
    }
}
