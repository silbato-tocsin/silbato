import Foundation

/// Turns plate text into comparable forms.
///
/// `normalize` keeps uppercase letters and digits only, so "7abc 123" and "7ABC-123" both become "7ABC123".
/// `canonical` also folds characters that plate readers routinely confuse into one class, so a misread
/// "8" for "B" or "0" for "O" still lines up with the list entry.
public enum PlateNormalizer {

    public static func normalize(_ raw: String?) -> String {
        guard let raw = raw else { return "" }
        var out = String.UnicodeScalarView()
        for u in raw.uppercased().unicodeScalars {
            let v = u.value
            if (v >= 65 && v <= 90) || (v >= 48 && v <= 57) { out.append(u) }
        }
        return String(out)
    }

    /// Fold commonly confused characters. Applied after `normalize`.
    public static func canonical(_ normalized: String) -> String {
        String(normalized.map { fold($0) })
    }

    static func fold(_ c: Character) -> Character {
        switch c {
        case "O", "Q", "D": return "0"
        case "I", "L": return "1"
        case "B": return "8"
        case "S": return "5"
        case "Z": return "2"
        case "G": return "6"
        default: return c
        }
    }

    /// Rough test for whether a cell value looks like a plate: 2 to 8 letters or digits once cleaned,
    /// at least one digit, and not obviously a sentence.
    public static func looksLikePlate(_ raw: String?) -> Bool {
        guard let raw = raw else { return false }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed.count > 12 { return false }
        if trimmed.split(whereSeparator: { $0.isWhitespace }).count > 3 { return false }
        let n = normalize(trimmed)
        if n.count < 2 || n.count > 8 { return false }
        return n.contains { $0 >= "0" && $0 <= "9" }
    }
}
