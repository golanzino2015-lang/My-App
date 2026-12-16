package com.questionbubble.app;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Small control pill at the top of the screen while Block Blast auto-play or hints are on:
 * status text, switch between auto-play and hints, line up the board, and stop.
 * Also used for the "Want me to play?" prompt when the game opens.
 */
final class BlastHud {

    interface Actions {
        void stop();
        void switchMode();
        void setup();
    }

    interface PromptActions {
        void auto();
        void hints();
        void dismiss();
    }

    private final Context c;
    private final WindowManager wm;
    private FrameLayout root;
    private TextView title, sub;
    private View dot;
    private FrameLayout modeBtn;

    BlastHud(Context c, WindowManager wm) {
        this.c = c;
        this.wm = wm;
    }

    boolean isShowing() {
        return root != null;
    }

    private int dp(float v) {
        return Theme.dp(c, v);
    }

    /** The playing pill. auto = auto-play (else hints). */
    void showPlaying(boolean auto, Actions a) {
        hideNow();
        LinearLayout pill = basePill();
        dot = new View(c);
        dot.setBackground(Theme.rounded(Theme.ACCENT, dp(5)));
        LinearLayout.LayoutParams dp0 = new LinearLayout.LayoutParams(dp(10), dp(10));
        dp0.leftMargin = dp(6);
        dp0.rightMargin = dp(10);
        pill.addView(dot, dp0);
        String version = "";
        try {
            version = " · v" + c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        pill.addView(texts(auto ? "Auto-play" : "Hints", "Starting" + version), new LinearLayout.LayoutParams(0, Theme.WRAP, 1));
        modeBtn = iconButton(auto ? R.drawable.ic_bulb : R.drawable.ic_bot, a::switchMode);
        pill.addView(modeBtn);
        pill.addView(iconButton(R.drawable.ic_maximize, a::setup));
        pill.addView(iconButton(R.drawable.ic_x, a::stop));
        add(pill);
        pulse();
    }

    /** "Block Blast is open: want me to play?" */
    void showPrompt(PromptActions a) {
        hideNow();
        LinearLayout pill = basePill();
        pill.addView(texts("Block Blast", "Want me to play?"), new LinearLayout.LayoutParams(0, Theme.WRAP, 1));
        pill.addView(textButton("Auto-play", true, a::auto));
        pill.addView(textButton("Hints", false, a::hints));
        pill.addView(iconButton(R.drawable.ic_x, a::dismiss));
        add(pill);
    }

    void status(String t, String s) {
        if (root == null) return;
        if (t != null) title.setText(t);
        sub.setText(s == null ? "" : s);
        sub.setVisibility(s == null || s.isEmpty() ? View.GONE : View.VISIBLE);
    }

    void setMode(boolean auto) {
        if (modeBtn == null) return;
        modeBtn.removeAllViews();
        modeBtn.addView(Theme.icon(c, auto ? R.drawable.ic_bulb : R.drawable.ic_bot, Theme.TEXT, 17));
    }

    /** Dot colour: accent while working, amber when paused / waiting, red on trouble. */
    void setState(int kind) {
        if (dot == null) return;
        int col = kind == 0 ? Theme.ACCENT : kind == 1 ? 0xFFFFB020 : 0xFFFF5A5A;
        dot.setBackground(Theme.rounded(col, dp(5)));
    }

    private void pulse() {
        if (dot == null || root == null) return;
        View d = dot;
        d.animate().alpha(0.35f).setDuration(700).withEndAction(() ->
                d.animate().alpha(1f).setDuration(700).withEndAction(() -> {
                    if (dot == d) pulse();
                }).start()).start();
    }

    void hide() {
        if (root == null) return;
        View r = root;
        root = null;
        dot = null;
        modeBtn = null;
        r.animate().alpha(0f).translationY(-dp(12)).setDuration(180).withEndAction(() -> safeRemove(r)).start();
    }

    void hideNow() {
        if (root == null) return;
        View r = root;
        root = null;
        dot = null;
        modeBtn = null;
        safeRemove(r);
    }

    // ------------------------------------------------------------------ building

    private LinearLayout basePill() {
        LinearLayout pill = new LinearLayout(c);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(8), dp(6), dp(6), dp(6));
        pill.setBackground(Theme.panelFill(dp(26), Math.max(1, dp(0.8f)), 0xF5));
        Theme.elevate(pill, 14, 26);
        return pill;
    }

    private LinearLayout texts(String t, String s) {
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        title = Theme.oneLine(Theme.text(c, t, Theme.Type.CALLOUT));
        title.setTypeface(Fonts.weight(c, 600));
        sub = Theme.oneLine(Theme.text(c, s, Theme.Type.LABEL));
        col.addView(title);
        col.addView(sub);
        col.setPadding(0, 0, dp(8), 0);
        return col;
    }

    private FrameLayout iconButton(int icon, Runnable action) {
        FrameLayout b = new FrameLayout(c);
        b.setBackground(Theme.ripple(Theme.rounded(Theme.FILL, dp(18)), dp(18)));
        b.addView(Theme.icon(c, icon, Theme.TEXT, 17));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
        lp.leftMargin = dp(4);
        b.setLayoutParams(lp);
        b.setClickable(true);
        b.setOnClickListener(v -> {
            Theme.tap(v);
            action.run();
        });
        return b;
    }

    private TextView textButton(String label, boolean primary, Runnable action) {
        TextView t = Theme.text(c, label, Theme.Type.CALLOUT);
        t.setTypeface(Fonts.weight(c, 600));
        t.setTextColor(primary ? Theme.BLACK : Theme.TEXT);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), 0, dp(14), 0);
        t.setBackground(primary ? Theme.accentFill(dp(18)) : Theme.rounded(Theme.FILL, dp(18)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Theme.WRAP, dp(36));
        lp.leftMargin = dp(4);
        t.setLayoutParams(lp);
        t.setClickable(true);
        t.setOnClickListener(v -> {
            Theme.tap(v);
            action.run();
        });
        Theme.pressable(t, 0.95f);
        return t;
    }

    private void add(LinearLayout pill) {
        int shadow = dp(16);
        root = new FrameLayout(c);
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setPadding(shadow, shadow / 2, shadow, shadow);
        int maxW = c.getResources().getDisplayMetrics().widthPixels - dp(24);
        root.addView(pill, new FrameLayout.LayoutParams(Math.min(maxW, dp(360)), Theme.WRAP, Gravity.CENTER_HORIZONTAL));

        WindowInsets wi = wm.getCurrentWindowMetrics().getWindowInsets();
        int top = wi.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        p.y = Math.max(0, top - shadow / 2);
        try {
            wm.addView(root, p);
        } catch (Exception e) {
            root = null;
            return;
        }
        root.setAlpha(0f);
        root.setTranslationY(-dp(12));
        root.animate().alpha(1f).translationY(0).setDuration(320).setInterpolator(Theme.DECELERATE).start();
    }

    /** Bottom edge of the pill on screen, in pixels (0 when it isn't showing). */
    int bottomOnScreen() {
        if (root == null || !root.isAttachedToWindow()) return 0;
        int[] at = new int[2];
        root.getLocationOnScreen(at);
        return at[1] + root.getHeight();
    }

    private void safeRemove(View v) {
        try {
            wm.removeView(v);
        } catch (Exception ignored) {
        }
    }
}
