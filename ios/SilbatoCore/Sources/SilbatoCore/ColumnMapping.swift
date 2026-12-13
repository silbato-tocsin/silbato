import Foundation

/// Which column holds what. -1 means "not present". The user confirms or edits this before import.
public struct ColumnMapping: Equatable {
    public var plate, make, model, color, state, notes, confirmed: Int
    public var hasHeader: Bool
    /// 0...1, how sure the detector is about the plate column. Low values should prompt the user harder.
    public var confidence: Double

    public init(plate: Int, make: Int, model: Int, color: Int, state: Int, notes: Int, confirmed: Int,
                hasHeader: Bool, confidence: Double) {
        self.plate = plate; self.make = make; self.model = model; self.color = color
        self.state = state; self.notes = notes; self.confirmed = confirmed
        self.hasHeader = hasHeader; self.confidence = confidence
    }

    public func withPlate(_ col: Int) -> ColumnMapping {
        var m = self; m.plate = col; m.confidence = 1.0; return m
    }

    public func withHeader(_ header: Bool) -> ColumnMapping {
        var m = self; m.hasHeader = header; return m
    }

    public var usable: Bool { plate >= 0 }
}
