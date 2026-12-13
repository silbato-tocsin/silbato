import Foundation

/// How precisely a confirmed match records where it happened. Adjustable per network.
///
///   none   no location attached
///   area   rounded to 0.01 degrees (roughly 1 km); enough to dispatch, not a street address. Default.
///   exact  full GPS precision
///
/// Applies to confirmed matches only. Non-matching plates never get a location because they are never kept.
public enum LocationPolicy: String, CaseIterable {
    case none, area, exact

    /// Returns (lat, lon) after applying the policy, or nil when no location should be attached.
    public func apply(lat: Double, lon: Double) -> (Double, Double)? {
        switch self {
        case .none: return nil
        case .area: return ((lat * 100.0).rounded() / 100.0, (lon * 100.0).rounded() / 100.0)
        case .exact: return (lat, lon)
        }
    }

    public func format(lat: Double, lon: Double) -> String {
        guard let p = apply(lat: lat, lon: lon) else { return "" }
        return self == .area
            ? String(format: "%.2f, %.2f (approx. 1 km)", p.0, p.1)
            : String(format: "%.5f, %.5f", p.0, p.1)
    }
}
