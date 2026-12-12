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
        /** Name of the list this entry came from; several names, comma separated, if the plate is on more than one list. */
        public final String listName;

        Entry(String rawPlate, String make, String model, String color, String state, String notes, String confirmed, String listName) {
            this.rawPlate = rawPlate;
            this.plate = PlateNormalizer.normalize(rawPlate);
            this.make = make; this.model = model; this.color = color;
            this.state = state; this.notes = notes; this.confirmed = confirmed;
            this.listName = listName == null ? "" : listName;
        }

        Entry withListName(String name) {
            return new Entry(rawPlate, make, model, color, state, notes, confirmed, name);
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

    public static Watchlist from(Table t, ColumnMapping m) { return from(t, m, ""); }

    public static Watchlist from(Table t, ColumnMapping m, String listName) {
        if (!m.usable()) throw new IllegalArgumentException("No plate column selected");
        Map<String, Entry> byPlate = new LinkedHashMap<>();
        int skipped = 0;
        for (int r = m.hasHeader ? 1 : 0; r < t.rows.size(); r++) {
            String raw = t.cell(r, m.plate);
            String n = PlateNormalizer.normalize(raw);
            if (n.length() < 2 || n.length() > 10) { skipped++; continue; }
            Entry e = new Entry(raw, t.cell(r, m.make), t.cell(r, m.model), t.cell(r, m.color),
                    t.cell(r, m.state), t.cell(r, m.notes), t.cell(r, m.confirmed), listName);
            byPlate.putIfAbsent(n, e); // duplicates: first row wins
        }
        return new Watchlist(new ArrayList<>(byPlate.values()), skipped);
    }

    public int size() { return entries.size(); }

    /**
     * Merge several lists into one for matching. A plate on more than one list keeps the first list's details
     * and carries every list name, so a match can say where it came from.
     */
    public static Watchlist combine(List<Watchlist> lists) {
        Map<String, Entry> byPlate = new LinkedHashMap<>();
        int skipped = 0;
        for (Watchlist w : lists) {
            skipped += w.skipped;
            for (Entry e : w.entries) {
                Entry have = byPlate.get(e.plate);
                if (have == null) { byPlate.put(e.plate, e); continue; }
                if (e.listName.isEmpty() || have.listName.contains(e.listName)) continue;
                byPlate.put(e.plate, have.withListName(have.listName.isEmpty() ? e.listName : have.listName + ", " + e.listName));
            }
        }
        return new Watchlist(new ArrayList<>(byPlate.values()), skipped);
    }

    /** {plates added in newer, plates removed from older}. Compared by cleaned plate text. */
    public static int[] diff(Watchlist older, Watchlist newer) {
        int added = 0, removed = 0;
        java.util.Set<String> a = new java.util.HashSet<>(), b = new java.util.HashSet<>();
        for (Entry e : older.entries) a.add(e.plate);
        for (Entry e : newer.entries) b.add(e.plate);
        for (String p : b) if (!a.contains(p)) added++;
        for (String p : a) if (!b.contains(p)) removed++;
        return new int[]{added, removed};
    }
}
