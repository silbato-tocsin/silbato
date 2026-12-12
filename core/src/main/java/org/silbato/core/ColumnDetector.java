package org.silbato.core;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Guesses which column holds plates (and, optionally, make, model, color, state, notes) in a
 * spreadsheet with no required format. The guess is always shown to the user to confirm or change.
 *
 * Scoring uses two signals: header words (English and Spanish) and what the values look like.
 */
public final class ColumnDetector {

    private ColumnDetector() {}

    private static final List<String> PLATE_WORDS = Arrays.asList(
            "plate", "plates", "license", "licence", "lic", "tag", "tags", "lp", "registration", "reg",
            "placa", "placas", "matricula", "patente", "numero de placa", "no placa", "plate number");
    private static final List<String> MAKE_WORDS = Arrays.asList("make", "marca", "manufacturer", "brand", "fabricante");
    private static final List<String> MODEL_WORDS = Arrays.asList("model", "modelo");
    private static final List<String> COLOR_WORDS = Arrays.asList("color", "colour", "colores");
    private static final List<String> STATE_WORDS = Arrays.asList("state", "estado", "st", "jurisdiction", "province");
    private static final List<String> NOTES_WORDS = Arrays.asList(
            "notes", "note", "notas", "nota", "description", "descripcion", "comments", "comentarios", "details", "detalles", "vehicle", "vehiculo");
    private static final List<String> CONFIRMED_WORDS = Arrays.asList(
            "confirmed", "last seen", "date", "fecha", "verified", "verificado", "updated", "visto");

    private static final Set<String> COLORS = new HashSet<>(Arrays.asList(
            "white", "black", "silver", "gray", "grey", "blue", "red", "green", "tan", "gold", "brown", "beige", "maroon",
            "blanco", "blanca", "negro", "negra", "plata", "gris", "azul", "rojo", "roja", "verde", "cafe", "dorado"));
    private static final Set<String> MAKES = new HashSet<>(Arrays.asList(
            "ford", "chevrolet", "chevy", "dodge", "ram", "gmc", "toyota", "honda", "nissan", "jeep", "chrysler",
            "hyundai", "kia", "tesla", "subaru", "mazda", "volkswagen", "vw", "bmw", "mercedes", "lexus", "acura",
            "cadillac", "lincoln", "buick", "infiniti", "mitsubishi", "audi", "volvo"));

    public static ColumnMapping detect(Table t) {
        int cols = t.columnCount();
        if (t.isEmpty() || cols == 0) return new ColumnMapping(-1, -1, -1, -1, -1, -1, -1, false, 0);

        boolean header = looksLikeHeader(t);
        int start = header ? 1 : 0;

        double bestPlate = 0; int plateCol = -1;
        double[] plateScores = new double[cols];
        for (int c = 0; c < cols; c++) {
            double s = header ? headerScore(t.cell(0, c), PLATE_WORDS) * 2.0 : 0;
            s += valueShare(t, c, start, ValueKind.PLATE) * 3.0;
            plateScores[c] = s;
            if (s > bestPlate) { bestPlate = s; plateCol = c; }
        }
        // A plate column needs real evidence in its values, not just a header word.
        if (plateCol >= 0 && valueShare(t, plateCol, start, ValueKind.PLATE) < 0.5) {
            plateCol = -1;
            bestPlate = 0;
        }

        int make = pick(t, header, start, MAKE_WORDS, ValueKind.MAKE, plateCol);
        int color = pick(t, header, start, COLOR_WORDS, ValueKind.COLOR, plateCol, make);
        int model = header ? pickByHeader(t, MODEL_WORDS, plateCol, make, color) : -1;
        int state = header ? pickByHeader(t, STATE_WORDS, plateCol, make, color, model) : -1;
        int notes = header ? pickByHeader(t, NOTES_WORDS, plateCol, make, color, model, state) : -1;
        int confirmed = header ? pickByHeader(t, CONFIRMED_WORDS, plateCol, make, color, model, state, notes) : -1;

        double confidence = Math.min(1.0, bestPlate / 5.0);
        return new ColumnMapping(plateCol, make, model, color, state, notes, confirmed, header, confidence);
    }

    enum ValueKind { PLATE, MAKE, COLOR }

    static boolean looksLikeHeader(Table t) {
        if (t.rows.size() < 2) return false;
        int cols = t.columnCount();
        int headerHits = 0, plateLikeInFirst = 0;
        for (int c = 0; c < cols; c++) {
            String h = t.cell(0, c);
            for (List<String> words : Arrays.asList(PLATE_WORDS, MAKE_WORDS, MODEL_WORDS, COLOR_WORDS, STATE_WORDS, NOTES_WORDS, CONFIRMED_WORDS)) {
                if (headerScore(h, words) > 0) { headerHits++; break; }
            }
            if (PlateNormalizer.looksLikePlate(h)) plateLikeInFirst++;
        }
        if (headerHits > 0) return true;
        // No recognised words: treat row 0 as a header only if it has no plate-like values but row 1 does.
        int plateLikeInSecond = 0;
        for (int c = 0; c < cols; c++) if (PlateNormalizer.looksLikePlate(t.cell(1, c))) plateLikeInSecond++;
        return plateLikeInFirst == 0 && plateLikeInSecond > 0;
    }

    static double headerScore(String header, List<String> words) {
        String h = fold(header);
        if (h.isEmpty()) return 0;
        double best = 0;
        for (String w : words) {
            if (h.equals(w)) return 1.0;
            for (String token : h.split("[^a-z0-9]+")) if (token.equals(w)) best = Math.max(best, 0.8);
            if (w.contains(" ") && h.contains(w)) best = Math.max(best, 0.8);
        }
        return best;
    }

    static double valueShare(Table t, int col, int start, ValueKind kind) {
        int total = 0, hits = 0;
        int limit = Math.min(t.rows.size(), start + 200);
        for (int r = start; r < limit; r++) {
            String v = t.cell(r, col);
            if (v.isEmpty()) continue;
            total++;
            String f = fold(v);
            switch (kind) {
                case PLATE: if (PlateNormalizer.looksLikePlate(v) && !isDateLike(v)) hits++; break;
                case MAKE: if (MAKES.contains(f.split("\\s+")[0])) hits++; break;
                case COLOR: if (COLORS.contains(f.split("[\\s/]+")[0])) hits++; break;
            }
        }
        return total == 0 ? 0 : (double) hits / total;
    }

    private static boolean isDateLike(String v) {
        return v.matches("\\d{1,4}[-/.]\\d{1,2}[-/.]\\d{1,4}") || v.matches("\\d{5}(\\.\\d+)?");
    }

    private static int pick(Table t, boolean header, int start, List<String> words, ValueKind kind, int... exclude) {
        int best = -1; double bestScore = 0;
        for (int c = 0; c < t.columnCount(); c++) {
            if (contains(exclude, c)) continue;
            double s = (header ? headerScore(t.cell(0, c), words) * 2.0 : 0) + valueShare(t, c, start, kind) * 2.0;
            if (s > bestScore) { bestScore = s; best = c; }
        }
        return bestScore >= 1.0 ? best : -1;
    }

    private static int pickByHeader(Table t, List<String> words, int... exclude) {
        int best = -1; double bestScore = 0;
        for (int c = 0; c < t.columnCount(); c++) {
            if (contains(exclude, c)) continue;
            double s = headerScore(t.cell(0, c), words);
            if (s > bestScore) { bestScore = s; best = c; }
        }
        return best;
    }

    private static boolean contains(int[] a, int v) {
        for (int x : a) if (x == v) return true;
        return false;
    }

    /** Lowercase, strip accents, collapse whitespace. "Matrícula" -> "matricula". */
    static String fold(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return n.toLowerCase(Locale.ROOT).replace('_', ' ').replace('#', ' ').trim().replaceAll("\\s+", " ");
    }
}
