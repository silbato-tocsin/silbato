import Foundation

/// Builds the plain-text message sent to a verifier for one confirmed alert. Needs human confirmation.
public enum MatchReport {

    public static func text(_ m: PlateMatcher.Match, timeMillis: Int64, policy: LocationPolicy,
                            lat: Double?, lon: Double?) -> String {
        var s = "Silbato: possible match, NEEDS VERIFICATION\n"
        s += "Plate on list: \(m.entry.rawPlate)"
        if !m.entry.state.isEmpty { s += " (\(m.entry.state))" }
        s += "\n"
        if m.strength != .exact {
            s += "Camera read: \(m.readText) (\(m.strength == .confusable ? "similar characters" : "one character off"))\n"
        }
        if !m.entry.listName.isEmpty { s += "List: \(m.entry.listName)\n" }
        let desc = m.entry.describe()
        if !desc.isEmpty { s += "Listed vehicle: \(desc)\n" }
        if !m.entry.notes.isEmpty { s += "List notes: \(m.entry.notes)\n" }
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm"
        s += "Time: \(f.string(from: Date(timeIntervalSince1970: Double(timeMillis) / 1000.0)))\n"
        if let lat = lat, let lon = lon, policy != .none {
            s += "Area: \(policy.format(lat: lat, lon: lon))\n"
        }
        return s
    }
}
