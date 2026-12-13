import Foundation
import SilbatoCore

/// Where an alert goes.
enum AlertDestination: String, CaseIterable {
    case driver, verifier, both
    var label: String {
        switch self { case .driver: return "Driver only"; case .verifier: return "Verifier only"; case .both: return "Both" }
    }
}

/// UserDefaults keys. SwiftUI's @AppStorage in SettingsView uses the same keys.
enum SettingKey {
    static let location = "location"
    static let destination = "destination"
    static let near = "near"
    static let boost = "boost"
    static let simpleView = "simple_view"
    static let retentionHours = "retention_hours"
}

/// The adjustable settings each network can change.
///
/// Not here on purpose: any switch to keep non-matching plates. That rule is fixed in code
/// (see SightingTracker and ScanViewController) and cannot be turned off.
struct Settings {
    private let d = UserDefaults.standard

    private func bool(_ key: String, _ fallback: Bool) -> Bool {
        d.object(forKey: key) == nil ? fallback : d.bool(forKey: key)
    }

    var locationPolicy: LocationPolicy {
        get { LocationPolicy(rawValue: d.string(forKey: SettingKey.location) ?? "") ?? .area }
        nonmutating set { d.set(newValue.rawValue, forKey: SettingKey.location) }
    }
    var destination: AlertDestination {
        get { AlertDestination(rawValue: d.string(forKey: SettingKey.destination) ?? "") ?? .both }
        nonmutating set { d.set(newValue.rawValue, forKey: SettingKey.destination) }
    }
    /// Fuzzy "one character off" matching. On by default; networks with large lists may want it off.
    var nearMatching: Bool {
        get { bool(SettingKey.near, true) }
        nonmutating set { d.set(newValue, forKey: SettingKey.near) }
    }
    /// Contrast boost for dim, shaded or hazy scenes.
    var boost: Bool {
        get { bool(SettingKey.boost, true) }
        nonmutating set { d.set(newValue, forKey: SettingKey.boost) }
    }
    /// Show a simplified black-and-white copy of the analyzed frame instead of the live camera image.
    var simpleView: Bool {
        get { bool(SettingKey.simpleView, true) }
        nonmutating set { d.set(newValue, forKey: SettingKey.simpleView) }
    }
    /// Confirmed matches are deleted after this many hours.
    var retentionHours: Int {
        get { d.object(forKey: SettingKey.retentionHours) == nil ? 24 : d.integer(forKey: SettingKey.retentionHours) }
        nonmutating set { d.set(newValue, forKey: SettingKey.retentionHours) }
    }
}
