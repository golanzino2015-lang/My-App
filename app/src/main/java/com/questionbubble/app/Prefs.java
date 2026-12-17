package com.questionbubble.app;

import android.content.Context;
import android.content.SharedPreferences;

/** All settings, stored privately on the device. */
final class Prefs {

    static final String FILE = "settings";
    static final String K_HAPTICS = "haptics";
    static final String K_BUBBLE_VISIBLE = "bubble_visible";
    static final String K_BUBBLE_SIZE = "bubble_size"; // 0 small, 1 medium, 2 large
    static final String K_ONBOARDED = "onboarded";

    static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** Color theme id (see Palette). */
    static String theme(Context c) {
        return sp(c).getString("theme", "classic");
    }

    static void setTheme(Context c, String id) {
        sp(c).edit().putString("theme", id).apply();
    }

    static boolean haptics(Context c) {
        return sp(c).getBoolean(K_HAPTICS, true);
    }

    static void setHaptics(Context c, boolean on) {
        sp(c).edit().putBoolean(K_HAPTICS, on).apply();
    }

    static boolean bubbleVisible(Context c) {
        return sp(c).getBoolean(K_BUBBLE_VISIBLE, true);
    }

    static void setBubbleVisible(Context c, boolean on) {
        sp(c).edit().putBoolean(K_BUBBLE_VISIBLE, on).apply();
    }

    static int bubbleSize(Context c) {
        return sp(c).getInt(K_BUBBLE_SIZE, 1);
    }

    static void setBubbleSize(Context c, int s) {
        sp(c).edit().putInt(K_BUBBLE_SIZE, s).apply();
    }

    static boolean onboarded(Context c) {
        return sp(c).getBoolean(K_ONBOARDED, false);
    }

    static void setOnboarded(Context c, boolean v) {
        sp(c).edit().putBoolean(K_ONBOARDED, v).apply();
    }

    static int[] bubblePos(Context c) {
        SharedPreferences p = sp(c);
        return new int[]{p.getInt("bubble_x", Integer.MIN_VALUE), p.getInt("bubble_y", Integer.MIN_VALUE)};
    }

    static void saveBubblePos(Context c, int x, int y) {
        sp(c).edit().putInt("bubble_x", x).putInt("bubble_y", y).apply();
    }

    // ---------------------------------------------------------------- Block Blast

    static final String K_BLAST_AUTOSTART = "blast_autostart";

    /** Start auto-play by itself when Block Blast opens (otherwise a prompt asks). */
    static boolean blastAutoStart(Context c) {
        return sp(c).getBoolean(K_BLAST_AUTOSTART, false);
    }

    static void setBlastAutoStart(Context c, boolean on) {
        sp(c).edit().putBoolean(K_BLAST_AUTOSTART, on).apply();
    }

    /** 0 careful, 1 normal, 2 fast. */
    static int blastSpeed(Context c) {
        return sp(c).getInt("blast_speed", 1);
    }

    static void setBlastSpeed(Context c, int s) {
        sp(c).edit().putInt("blast_speed", s).apply();
    }

    /** Board box the user lined up {left, top, right, bottom}, for this screen size only; or null. */
    static int[] blastBox(Context c, int w, int h) {
        String s = sp(c).getString("blast_box3", "");
        String[] p = s.split(",");
        if (p.length != 6) return null;
        try {
            if (Integer.parseInt(p[0]) != w || Integer.parseInt(p[1]) != h) return null;
            return new int[]{Integer.parseInt(p[2]), Integer.parseInt(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static void setBlastBox(Context c, int w, int h, int[] box) {
        sp(c).edit().putString("blast_box3", box == null ? ""
                : w + "," + h + "," + box[0] + "," + box[1] + "," + box[2] + "," + box[3]).apply();
    }

    static float blastTrayScale(Context c) {
        return sp(c).getFloat("blast_tray_scale3", 0f);
    }

    static void setBlastTrayScale(Context c, float s) {
        sp(c).edit().putFloat("blast_tray_scale3", s).putBoolean("blast_tray_sure3", true).apply();
    }

    /** Save screenshots and a log of each auto-play move to Downloads/BlastBot (bug reports). */
    static boolean blastRecord(Context c) {
        return sp(c).getBoolean("blast_record", false);
    }

    static void setBlastRecord(Context c, boolean on) {
        sp(c).edit().putBoolean("blast_record", on).apply();
    }

    /** How the game moves a held piece, as measured (see BlastDragModel.save), or null. */
    static String blastDrag(Context c) {
        return sp(c).getString("blast_drag3", null);
    }

    static void setBlastDrag(Context c, String m) {
        sp(c).edit().putString("blast_drag3", m).apply();
    }

    /** Was the tray scale measured from a real placement (not just guessed)? */
    static boolean blastTraySure(Context c) {
        return sp(c).getBoolean("blast_tray_sure3", false);
    }

    /** The app where a board was last read (Block Blast's package on this phone). */
    static String blastPackage(Context c) {
        return sp(c).getString("blast_pkg", "");
    }

    static void setBlastPackage(Context c, String pkg) {
        sp(c).edit().putString("blast_pkg", pkg).apply();
    }

    /** Learned aim corrections in rows: {dx, then dy for piece height 1..5}. Never null. */
    /** Forget everything learned about the game's screen. */
    static void resetBlast(Context c) {
        sp(c).edit().remove("blast_box3").remove("blast_tray_scale3").remove("blast_tray_sure3").remove("blast_drag3").remove("blast_offsets").remove("blast_aim").remove("blast_aim2").apply();
    }

    private Prefs() {}
}
