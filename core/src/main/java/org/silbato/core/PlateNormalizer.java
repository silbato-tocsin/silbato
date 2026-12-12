package org.silbato.core;

import java.util.Locale;

/**
 * Turns plate text into comparable forms.
 *
 * normalize(): uppercase letters and digits only. "7abc 123" and "7ABC-123" both become "7ABC123".
 * canonical(): also folds characters that plate readers routinely confuse into one class,
 * so a misread "8" for "B" or "0" for "O" still lines up with the watchlist entry.
 */
public final class PlateNormalizer {

    private PlateNormalizer() {}

    public static String normalize(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        String up = raw.toUpperCase(Locale.ROOT);
        for (int i = 0; i < up.length(); i++) {
            char c = up.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.toString();
    }

    /** Fold commonly confused characters. Applied after normalize(). */
    public static String canonical(String normalized) {
        StringBuilder sb = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            sb.append(fold(normalized.charAt(i)));
        }
        return sb.toString();
    }

    static char fold(char c) {
        switch (c) {
            case 'O': case 'Q': case 'D': return '0';
            case 'I': case 'L': return '1';
            case 'B': return '8';
            case 'S': return '5';
            case 'Z': return '2';
            case 'G': return '6';
            default: return c;
        }
    }

    /**
     * Rough test for whether a cell value looks like a plate: 2 to 8 letters/digits once cleaned,
     * at least one digit, and not obviously a sentence.
     */
    public static boolean looksLikePlate(String raw) {
        if (raw == null) return false;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 12) return false;
        if (trimmed.split("\\s+").length > 3) return false;
        String n = normalize(trimmed);
        if (n.length() < 2 || n.length() > 8) return false;
        boolean digit = false;
        for (int i = 0; i < n.length(); i++) if (Character.isDigit(n.charAt(i))) digit = true;
        return digit;
    }
}
