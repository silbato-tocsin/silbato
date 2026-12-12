package org.silbato.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compares a plate read off the camera against the watchlist.
 *
 * Three strengths of match:
 *   EXACT       the cleaned text is identical
 *   CONFUSABLE  identical once commonly confused characters are folded (8/B, 0/O, 5/S...)
 *   NEAR        one character off after folding (dropped, extra, or wrong character); only for plates of 5+ characters
 *
 * Lookups are hash-based (including a one-deletion index for NEAR), so lists of tens of thousands stay fast.
 */
public final class PlateMatcher {

    public enum Strength { EXACT, CONFUSABLE, NEAR }

    public static final class Match {
        public final Watchlist.Entry entry;
        public final Strength strength;
        public final String readText;
        Match(Watchlist.Entry entry, Strength strength, String readText) {
            this.entry = entry; this.strength = strength; this.readText = readText;
        }
    }

    private final Map<String, Watchlist.Entry> exact = new HashMap<>();
    private final Map<String, List<Watchlist.Entry>> canonical = new HashMap<>();
    private final Map<String, List<Watchlist.Entry>> deletions = new HashMap<>();
    private final boolean allowNear;

    public PlateMatcher(Watchlist list, boolean allowNear) {
        this.allowNear = allowNear;
        for (Watchlist.Entry e : list.entries) {
            exact.put(e.plate, e);
            String c = PlateNormalizer.canonical(e.plate);
            canonical.computeIfAbsent(c, k -> new ArrayList<>()).add(e);
            if (c.length() >= 5) {
                for (String d : oneDeletions(c)) deletions.computeIfAbsent(d, k -> new ArrayList<>()).add(e);
                deletions.computeIfAbsent(c, k -> new ArrayList<>()).add(e);
            }
        }
    }

    /** Returns the best match, or null. A null result must be dropped by the caller, never stored. */
    public Match match(String readText) {
        String n = PlateNormalizer.normalize(readText);
        if (n.length() < 2) return null;
        Watchlist.Entry e = exact.get(n);
        if (e != null) return new Match(e, Strength.EXACT, n);

        String c = PlateNormalizer.canonical(n);
        List<Watchlist.Entry> cs = canonical.get(c);
        if (cs != null && !cs.isEmpty()) return new Match(cs.get(0), Strength.CONFUSABLE, n);

        if (!allowNear || c.length() < 4) return null;
        Set<Watchlist.Entry> candidates = new HashSet<>();
        List<String> keys = oneDeletions(c);
        keys.add(c);
        for (String k : keys) {
            List<Watchlist.Entry> hit = deletions.get(k);
            if (hit != null) candidates.addAll(hit);
        }
        Watchlist.Entry best = null;
        for (Watchlist.Entry cand : candidates) {
            String cc = PlateNormalizer.canonical(cand.plate);
            if (cc.length() >= 5 && editDistanceAtMostOne(c, cc)) {
                if (best == null || cand.plate.compareTo(best.plate) < 0) best = cand;
            }
        }
        return best == null ? null : new Match(best, Strength.NEAR, n);
    }

    static List<String> oneDeletions(String s) {
        List<String> out = new ArrayList<>(s.length());
        for (int i = 0; i < s.length(); i++) out.add(s.substring(0, i) + s.substring(i + 1));
        return out;
    }

    static boolean editDistanceAtMostOne(String a, String b) {
        int la = a.length(), lb = b.length();
        if (Math.abs(la - lb) > 1) return false;
        if (la > lb) { String t = a; a = b; b = t; int x = la; la = lb; lb = x; }
        int i = 0, j = 0, edits = 0;
        while (i < la && j < lb) {
            if (a.charAt(i) == b.charAt(j)) { i++; j++; continue; }
            if (++edits > 1) return false;
            if (la == lb) { i++; j++; } else { j++; }
        }
        return edits + (lb - j) + (la - i) <= 1;
    }
}
