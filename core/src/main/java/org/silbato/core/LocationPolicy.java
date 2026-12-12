package org.silbato.core;

import java.util.Locale;

/**
 * How precisely a confirmed match records where it happened. Adjustable per network.
 *
 *   NONE   no location attached
 *   AREA   rounded to 0.01 degrees (roughly 1 km); enough to dispatch, not a street address. Default.
 *   EXACT  full GPS precision
 *
 * Applies to confirmed matches only. Non-matching plates never get a location because they are never kept.
 */
public enum LocationPolicy {
    NONE, AREA, EXACT;

    /** Returns {lat, lon} after applying the policy, or null when no location should be attached. */
    public double[] apply(double lat, double lon) {
        switch (this) {
            case NONE: return null;
            case AREA: return new double[]{Math.round(lat * 100.0) / 100.0, Math.round(lon * 100.0) / 100.0};
            default: return new double[]{lat, lon};
        }
    }

    public String format(double lat, double lon) {
        double[] p = apply(lat, lon);
        if (p == null) return "";
        return this == AREA
                ? String.format(Locale.ROOT, "%.2f, %.2f (approx. 1 km)", p[0], p[1])
                : String.format(Locale.ROOT, "%.5f, %.5f", p[0], p[1]);
    }
}
