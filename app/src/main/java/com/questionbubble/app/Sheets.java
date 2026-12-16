package com.questionbubble.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;


/** The app's bottom sheets. */
final class Sheets {

    /** Grid of color themes. Picking one re-colors the app and the bubble. */
    static void themePicker(Activity a, Runnable onChanged) {
        Sheet s = new Sheet(a);
        s.title("Theme color", "Colors the whole app: backgrounds, cards, the bubble menu and the orb.");
        String current = Prefs.theme(a);
        LinearLayout grid = new LinearLayout(a);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = null;
        for (int i = 0; i < Palette.ALL.length; i++) {
            if (i % 4 == 0) {
                row = new LinearLayout(a);
                row.setOrientation(LinearLayout.HORIZONTAL);
                grid.addView(row, Theme.lp(Theme.MATCH, Theme.WRAP, i == 0 ? 0 : Theme.dp(a, 14)));
            }
            Palette p = Palette.ALL[i];
            row.addView(swatch(a, p, p.id.equals(current), () -> {
                if (!p.id.equals(Prefs.theme(a))) {
                    Prefs.setTheme(a, p.id);
                    Theme.apply(a);
                }
                s.close();
                if (onChanged != null) onChanged.run();
            }), new LinearLayout.LayoutParams(0, Theme.WRAP, 1));
        }
        s.add(grid, 20);
        s.show();
    }

    private static View swatch(Activity a, Palette p, boolean selected, Runnable onPick) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout ring = new FrameLayout(a);
        int size = Theme.dp(a, 56);
        if (selected) ring.setBackground(Theme.rounded(0x00000000, size / 2f, Theme.TEXT, Theme.dp(a, 2)));
        View disc = new View(a);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR, new int[]{p.light, p.base, p.dark});
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setStroke(Math.max(1, Theme.dp(a, 1)), 0x33FFFFFF);
        disc.setBackground(g);
        FrameLayout.LayoutParams dp = new FrameLayout.LayoutParams(Theme.dp(a, 44), Theme.dp(a, 44), Gravity.CENTER);
        ring.addView(disc, dp);
        if (selected) ring.addView(Theme.icon(a, R.drawable.ic_check, Theme.BLACK, 20));
        col.addView(ring, new LinearLayout.LayoutParams(size, size));
        TextView name = Theme.oneLine(Theme.text(a, p.name, Theme.Type.LABEL));
        name.setGravity(Gravity.CENTER);
        name.setTextColor(selected ? Theme.TEXT : Theme.TEXT_2);
        col.addView(name, Theme.lp(Theme.MATCH, Theme.WRAP, Theme.dp(a, 6)));
        col.setClickable(true);
        col.setOnClickListener(v -> {
            Theme.tick(v);
            onPick.run();
        });
        Theme.pressable(col, 0.92f);
        return col;
    }

    static void openUrl(Activity a, String url) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
        }
    }

    /** Yes / no confirmation. */
    static void confirm(Activity a, String title, String body, String action, Runnable onConfirm) {
        Sheet s = new Sheet(a);
        s.title(title, body);
        PillButton yes = new PillButton(a, action, PillButton.Kind.PRIMARY);
        yes.setOnClickListener(v -> {
            s.close();
            onConfirm.run();
        });
        s.add(yes, 24);
        PillButton no = new PillButton(a, "Cancel", PillButton.Kind.GHOST);
        no.setOnClickListener(v -> s.close());
        s.add(no, 6);
        s.show();
    }

    /** Android 13+ "restricted setting" walkthrough. */
    static void restricted(Activity a) {
        Sheet s = new Sheet(a);
        s.title("Switch greyed out?", "Android blocks Accessibility for apps installed from a file until you allow it.");
        LinearLayout steps = new LinearLayout(a);
        steps.setOrientation(LinearLayout.VERTICAL);
        step(a, steps, "1", "Open App info below");
        step(a, steps, "2", "Tap the ⋮ menu in the top-right corner");
        step(a, steps, "3", "Choose Allow restricted settings");
        step(a, steps, "4", "Come back and turn " + MainActivity.APP_NAME + " on");
        s.add(steps, 18);
        TextView note = Theme.text(a, "Don't see the option? Try switching access on once so Android shows its warning, then check again.", Theme.Type.CAPTION);
        s.add(note, 14);
        PillButton open = new PillButton(a, "Open App info", PillButton.Kind.PRIMARY, R.drawable.ic_external, false);
        open.setOnClickListener(v -> {
            s.close();
            a.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + a.getPackageName())));
        });
        s.add(open, 22);
        s.show();
    }

    private static void step(Activity a, LinearLayout parent, String n, String text) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView num = Theme.text(a, n, Theme.Type.LABEL);
        num.setGravity(Gravity.CENTER);
        num.setTextColor(Theme.BLACK);
        num.setTypeface(Fonts.weight(a, 700));
        num.setBackground(Theme.rounded(Theme.ACCENT, Theme.dp(a, 12)));
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(Theme.dp(a, 24), Theme.dp(a, 24));
        np.rightMargin = Theme.dp(a, 14);
        row.addView(num, np);
        row.addView(Theme.text(a, text, Theme.Type.BODY_M));
        parent.addView(row, Theme.lp(Theme.MATCH, Theme.WRAP, parent.getChildCount() == 0 ? 0 : Theme.dp(a, 14)));
    }

    private Sheets() {}
}
