package org.silbato.core;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Builds the plain-text message sent to a verifier for one confirmed alert. Needs human confirmation. */
public final class MatchReport {

    private MatchReport() {}

    public static String text(PlateMatcher.Match m, long timeMillis, LocationPolicy policy,
                              Double lat, Double lon) {
        StringBuilder sb = new StringBuilder();
        sb.append("Silbato: possible match, NEEDS VERIFICATION\n");
        sb.append("Plate on list: ").append(m.entry.rawPlate);
        if (!m.entry.state.isEmpty()) sb.append(" (").append(m.entry.state).append(")");
        sb.append("\n");
        if (m.strength != PlateMatcher.Strength.EXACT) {
            sb.append("Camera read: ").append(m.readText).append(" (")
              .append(m.strength == PlateMatcher.Strength.CONFUSABLE ? "similar characters" : "one character off")
              .append(")\n");
        }
        if (!m.entry.listName.isEmpty()) sb.append("List: ").append(m.entry.listName).append("\n");
        String desc = m.entry.describe();
        if (!desc.isEmpty()) sb.append("Listed vehicle: ").append(desc).append("\n");
        if (!m.entry.notes.isEmpty()) sb.append("List notes: ").append(m.entry.notes).append("\n");
        sb.append("Time: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(timeMillis))).append("\n");
        if (lat != null && lon != null && policy != LocationPolicy.NONE) {
            sb.append("Area: ").append(policy.format(lat, lon)).append("\n");
        }
        return sb.toString();
    }
}
