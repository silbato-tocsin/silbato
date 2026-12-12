package org.silbato.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A plain grid of strings read from a spreadsheet. Row 0 of the source may or may not be a header. */
public final class Table {
    public final List<List<String>> rows;

    public Table(List<List<String>> rows) {
        List<List<String>> cleaned = new ArrayList<>();
        for (List<String> r : rows) {
            boolean empty = true;
            for (String c : r) if (c != null && !c.trim().isEmpty()) { empty = false; break; }
            if (!empty) cleaned.add(r);
        }
        this.rows = Collections.unmodifiableList(cleaned);
    }

    public int columnCount() {
        int max = 0;
        for (List<String> r : rows) max = Math.max(max, r.size());
        return max;
    }

    public String cell(int row, int col) {
        if (row < 0 || row >= rows.size()) return "";
        List<String> r = rows.get(row);
        if (col < 0 || col >= r.size() || r.get(col) == null) return "";
        return r.get(col).trim();
    }

    public boolean isEmpty() { return rows.isEmpty(); }
}
