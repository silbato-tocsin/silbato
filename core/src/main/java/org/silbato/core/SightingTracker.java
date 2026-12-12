package org.silbato.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Turns per-frame matches into alerts, cutting false alarms from single bad reads.
 *
 * PRIVACY RULE (fixed, not a setting): this class only ever receives reads that already matched the
 * watchlist. Plates that do not match are discarded by the caller the moment PlateMatcher returns null.
 * Nothing here or anywhere else in the app keeps a log of non-matching plates.
 *
 * An alert fires when either:
 *   - an EXACT match is read with OCR confidence >= strongConfidence, or
 *   - the same watchlist entry is matched in >= minFrames reads within windowMillis.
 * After firing, the same entry is silenced for cooldownMillis so one vehicle does not alert repeatedly.
 */
public final class SightingTracker {

    public static final class Config {
        public int minFrames = 3;
        public long windowMillis = 3000;
        public long cooldownMillis = 10 * 60 * 1000;
        public float strongConfidence = 0.95f;
    }

    private final Config cfg;
    private final Map<String, Deque<Long>> recent = new HashMap<>();
    private final Map<String, Long> lastAlert = new HashMap<>();

    public SightingTracker(Config cfg) { this.cfg = cfg; }

    /** @return true if this matched read should raise an alert now. */
    public boolean offer(PlateMatcher.Match m, float ocrConfidence, long nowMillis) {
        String key = m.entry.plate;
        Long last = lastAlert.get(key);
        if (last != null && nowMillis - last < cfg.cooldownMillis) return false;

        Deque<Long> times = recent.computeIfAbsent(key, k -> new ArrayDeque<>());
        times.addLast(nowMillis);
        while (!times.isEmpty() && nowMillis - times.peekFirst() > cfg.windowMillis) times.removeFirst();

        boolean strong = m.strength == PlateMatcher.Strength.EXACT && ocrConfidence >= cfg.strongConfidence;
        int needed = m.strength == PlateMatcher.Strength.NEAR ? cfg.minFrames + 1 : cfg.minFrames;
        if (strong || times.size() >= needed) {
            lastAlert.put(key, nowMillis);
            recent.remove(key);
            return true;
        }
        prune(nowMillis);
        return false;
    }

    private void prune(long now) {
        Iterator<Map.Entry<String, Deque<Long>>> it = recent.entrySet().iterator();
        while (it.hasNext()) {
            Deque<Long> d = it.next().getValue();
            if (d.isEmpty() || now - d.peekLast() > cfg.windowMillis) it.remove();
        }
    }

    public void reset() { recent.clear(); lastAlert.clear(); }
}
