package org.silbato.core;

/** Which column holds what. -1 means "not present". The user confirms or edits this before import. */
public final class ColumnMapping {
    public final int plate, make, model, color, state, notes, confirmed;
    public final boolean hasHeader;
    /** 0..1, how sure the detector is about the plate column. Low values should prompt the user harder. */
    public final double confidence;

    public ColumnMapping(int plate, int make, int model, int color, int state, int notes, int confirmed,
                         boolean hasHeader, double confidence) {
        this.plate = plate; this.make = make; this.model = model; this.color = color;
        this.state = state; this.notes = notes; this.confirmed = confirmed;
        this.hasHeader = hasHeader; this.confidence = confidence;
    }

    public ColumnMapping withPlate(int col) {
        return new ColumnMapping(col, make, model, color, state, notes, confirmed, hasHeader, 1.0);
    }

    public ColumnMapping withHeader(boolean header) {
        return new ColumnMapping(plate, make, model, color, state, notes, confirmed, header, confidence);
    }

    public boolean usable() { return plate >= 0; }

    @Override public String toString() {
        return "plate=" + plate + " make=" + make + " model=" + model + " color=" + color + " state=" + state
                + " notes=" + notes + " confirmed=" + confirmed + " header=" + hasHeader
                + String.format(" confidence=%.2f", confidence);
    }
}
