import Foundation

/// CSV export of confirmed matches only. There is no way to put a non-matching plate in here:
/// the only input is rows built from matches that already passed the list.
public enum MatchLog {

    public struct Row {
        public let timeMillis: Int64
        public let list, listedPlate, matchType, area, vehicle: String
        /// What the list says about this vehicle (for example confirmed or suspected), if it has such a column.
        public let listingStatus: String
        /// Whether the person who verified the match noted agents in or with the vehicle.
        public let agentsObserved: Bool

        public init(timeMillis: Int64, list: String, listedPlate: String, matchType: String, area: String,
                    vehicle: String, listingStatus: String = "", agentsObserved: Bool = false) {
            self.timeMillis = timeMillis; self.list = list; self.listedPlate = listedPlate
            self.matchType = matchType; self.area = area; self.vehicle = vehicle
            self.listingStatus = listingStatus; self.agentsObserved = agentsObserved
        }
    }

    public static func csv(_ rows: [Row]) -> String {
        let iso = DateFormatter()
        iso.locale = Locale(identifier: "en_US_POSIX")
        iso.timeZone = TimeZone(identifier: "UTC")
        iso.dateFormat = "yyyy-MM-dd'T'HH:mm:ss'Z'"
        var out = "time_utc,list,listed_plate,match_type,area,listed_vehicle,listing_status,agents_observed\r\n"
        for r in rows {
            let t = iso.string(from: Date(timeIntervalSince1970: Double(r.timeMillis) / 1000.0))
            out += [t, cell(r.list), cell(r.listedPlate), cell(r.matchType), cell(r.area), cell(r.vehicle),
                    cell(r.listingStatus), r.agentsObserved ? "yes" : "not noted"].joined(separator: ",")
            out += "\r\n"
        }
        return out
    }

    /// Quote when needed, and defuse spreadsheet formulas (a cell starting with = + - @ would run in Excel).
    static func cell(_ value: String) -> String {
        var v = value
        if let f = v.unicodeScalars.first, "=+-@\t\r".unicodeScalars.contains(f) { v = "'" + v }
        if v.unicodeScalars.contains(where: { $0 == "," || $0 == "\"" || $0 == "\n" || $0 == "\r" }) {
            v = "\"" + v.replacingOccurrences(of: "\"", with: "\"\"") + "\""
        }
        return v
    }
}
