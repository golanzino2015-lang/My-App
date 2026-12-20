package com.mybrain.engine;

import java.util.Locale;

/** Number and time formats for the screen. */
public final class Fmt {
    private Fmt() {}

    public static String clock(double seconds) {
        if (seconds < 0 || Double.isNaN(seconds) || Double.isInfinite(seconds)) return "--:--:--";
        long s = Math.round(seconds);
        long d = s / 86400;
        s %= 86400;
        String c = String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
        return d > 0 ? d + (d == 1 ? " day " : " days ") + c : c;
    }

    public static String seconds(double s) {
        return s < 60 ? String.format(Locale.US, "%.1f s", s) : clock(s);
    }

    public static String count(double n) {
        if (n >= 1e9) return String.format(Locale.US, "%.1fB", n / 1e9);
        if (n >= 1e6) return String.format(Locale.US, "%.1fM", n / 1e6);
        if (n >= 1e3) return String.format(Locale.US, "%.1fK", n / 1e3);
        return String.format(Locale.US, "%.0f", n);
    }

    public static String bytes(double b) {
        if (b >= 1e9) return String.format(Locale.US, "%.1f GB", b / 1e9);
        if (b >= 1e6) return String.format(Locale.US, "%.1f MB", b / 1e6);
        if (b >= 1e3) return String.format(Locale.US, "%.1f KB", b / 1e3);
        return String.format(Locale.US, "%.0f bytes", b);
    }

    public static String ago(long millis) {
        long s = Math.max(0, (System.currentTimeMillis() - millis) / 1000);
        if (s < 60) return s + " seconds ago";
        if (s < 3600) return (s / 60) + (s / 60 == 1 ? " minute ago" : " minutes ago");
        return (s / 3600) + (s / 3600 == 1 ? " hour ago" : " hours ago");
    }

    /** Reads a count like 50m, 50M, 50000000, 1.5b or 500k. */
    public static long parseCount(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT).replace(",", "").replace("_", "");
        if (t.isEmpty()) throw new UserError("Type how many words, like 5m.");
        double mult = 1;
        char last = t.charAt(t.length() - 1);
        if (last == 'k') mult = 1e3; else if (last == 'm') mult = 1e6; else if (last == 'b') mult = 1e9;
        if (mult > 1) t = t.substring(0, t.length() - 1);
        double v;
        try {
            v = Double.parseDouble(t);
        } catch (NumberFormatException e) {
            throw new UserError("\"" + s.trim() + "\" is not a number of words; write it like 5m, 500k or 2000000.");
        }
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0) throw new UserError("\"" + s.trim() + "\" is not a number of words; write it like 5m, 500k or 2000000.");
        return Math.round(v * mult);
    }
}
