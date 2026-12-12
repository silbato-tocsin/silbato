package org.silbato.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The network's list of vehicles, built from a Table plus the confirmed ColumnMapping. */
public final class Watchlist {

    public static final class Entry {
        public final String plate;       // normalized
        public final String rawPlate;    // as written in the sheet
        public final String make, model, color, state, notes, confirmed;

        Entry(String rawPlate, String make, String model, String color, String state, String notes, String confirmed) {
            this.rawPlate = rawPlate;
            this.plate = PlateNormalizer.normalize(rawPlate);
            this.make = make; this.model = model; this.color = color;
            this.state = state; this.notes = notes; this.confirmed = confirmed;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder();
            for (String s : new String[]{color, make, model}) if (!s.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append(s);
            return sb.toString();
        }
    }

    public final List<Entry> entries;
    /** Rows skipped because the plate cell was empty or unusable. Shown to the user after import. */
    public final int skipped;

    private Watchlist(List<Entry> entries, int skipped) {
        this.entries = Collections.unmodifiableList(entries);
        this.skipped = skipped;
    }

    public static Watchlist from(Table t, ColumnMapping m) {
        if (!m.usable()) throw new IllegalArgumentException("No plate column selected");
        Map<String, Entry> byPlate = new LinkedHashMap<>();
        int skipped = 0;
        for (int r = m.hasHeader ? 1 : 0; r < t.rows.size(); r++) {
            String raw = t.cell(r, m.plate);
            String n = PlateNormalizer.normalize(raw);
            if (n.length() < 2 || n.length() > 10) { skipped++; continue; }
            Entry e = new Entry(raw, t.cell(r, m.make), t.cell(r, m.model), t.cell(r, m.color),
                    t.cell(r, m.state), t.cell(r, m.notes), t.cell(r, m.confirmed));
            byPlate.putIfAbsent(n, e); // duplicates: first row wins
        }
        return new Watchlist(new ArrayList<>(byPlate.values()), skipped);
    }

    public int size() { return entries.size(); }
}
