package com.questionbubble.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Small menu that grows out of the bubble: Auto-play, Hint, line up the board, settings. */
final class MenuPopover {

    interface Actions {
        void auto();
        void hint();
        void board();
        void settings();
    }

    private final Context c;
    private final WindowManager wm;
    private FrameLayout root;
    private LinearLayout panel;

    MenuPopover(Context c, WindowManager wm) {
        this.c = c;
        this.wm = wm;
    }

    boolean isShowing() {
        return root != null;
    }

    private int dp(float v) {
        return Theme.dp(c, v);
    }

    @SuppressLint("ClickableViewAccessibility")
    void show(Rect orb, Rect safe, boolean orbOnLeft, BlastPlayer.Mode mode, Actions actions, Runnable onOutside) {
        if (root != null) return;
        int shadowPad = dp(28);
        int panelW = Math.min(dp(300), safe.width() - dp(24) - orb.width() - dp(12));

        panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(12), dp(10), dp(10));
        panel.setBackground(Theme.panelFill(dp(28), Math.max(1, dp(0.8f)), 0xF5));
        Theme.elevate(panel, 24, 28);
        List<View> stagger = new ArrayList<>();

        TextView label = Theme.text(c, "BLOCK BLAST", Theme.Type.OVERLINE);
        label.setPadding(dp(6), 0, 0, 0);
        panel.addView(label);
        stagger.add(label);

        boolean autoOn = mode == BlastPlayer.Mode.AUTO;
        boolean hintOn = mode == BlastPlayer.Mode.HINT;
        View hero = heroAction(autoOn ? R.drawable.ic_x : R.drawable.ic_bot,
                autoOn ? "Stop auto-play" : "Auto-play",
                autoOn ? "It's playing for you" : "I'll play the game for you", actions::auto);
        panel.addView(hero, Theme.lp(Theme.MATCH, Theme.WRAP, dp(8)));
        stagger.add(hero);

        LinearLayout tiles = new LinearLayout(c);
        tiles.setOrientation(LinearLayout.HORIZONTAL);
        View t1 = tile(hintOn ? R.drawable.ic_x : R.drawable.ic_bulb, hintOn ? "Stop" : "Guide", actions::hint);
        View t2 = tile(R.drawable.ic_maximize, "Board", actions::board);
        View t3 = tile(R.drawable.ic_sliders, "Settings", actions::settings);
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, dp(48), 1);
        LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(0, dp(48), 1);
        LinearLayout.LayoutParams d = new LinearLayout.LayoutParams(0, dp(48), 1);
        b.leftMargin = dp(6);
        d.leftMargin = dp(6);
        tiles.addView(t1, a);
        tiles.addView(t2, b);
        tiles.addView(t3, d);
        panel.addView(tiles, Theme.lp(Theme.MATCH, Theme.WRAP, dp(6)));
        stagger.add(t1);
        stagger.add(t2);
        stagger.add(t3);

        root = new FrameLayout(c) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    onOutside.run();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setPadding(shadowPad, shadowPad, shadowPad, shadowPad);
        root.addView(panel, new FrameLayout.LayoutParams(panelW, Theme.WRAP));
        root.measure(View.MeasureSpec.makeMeasureSpec(panelW + shadowPad * 2, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int panelH = panel.getMeasuredHeight();

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                panelW + shadowPad * 2, ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        int gap = dp(12);
        int panelX = orbOnLeft ? orb.right + gap : orb.left - gap - panelW;
        int panelY = orb.centerY() - panelH / 2;
        panelY = Math.max(safe.top + dp(8), Math.min(safe.bottom - panelH - dp(8), panelY));
        params.x = panelX - shadowPad;
        params.y = panelY - shadowPad;

        root.setOnTouchListener((v, e) -> {
            int act = e.getActionMasked();
            boolean outsidePanel = act == MotionEvent.ACTION_DOWN && panel != null
                    && (e.getX() < panel.getLeft() || e.getX() > panel.getRight()
                    || e.getY() < panel.getTop() || e.getY() > panel.getBottom());
            if (act == MotionEvent.ACTION_OUTSIDE || outsidePanel) {
                onOutside.run();
                return true;
            }
            return false;
        });
        wm.addView(root, params);

        panel.setPivotX(orbOnLeft ? 0 : panelW);
        panel.setPivotY(Math.max(0, Math.min(panelH, orb.centerY() - panelY)));
        panel.setAlpha(0f);
        panel.setScaleX(0.6f);
        panel.setScaleY(0.6f);
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(460)
                .setInterpolator(new android.view.animation.OvershootInterpolator(0.9f)).start();
        for (int i = 0; i < stagger.size(); i++) {
            View s = stagger.get(i);
            s.setAlpha(0f);
            s.setTranslationY(dp(10));
            s.animate().alpha(1f).translationY(0).setStartDelay(60 + 35L * i).setDuration(420)
                    .setInterpolator(Theme.DECELERATE).start();
        }
    }

    private View heroAction(int icon, String title, String sub, Runnable action) {
        LinearLayout hero = new LinearLayout(c);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(10), dp(8), dp(12), dp(8));
        hero.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x1F000000),
                Theme.accentFill(dp(20)), Theme.rounded(Theme.ACCENT, dp(20))));
        FrameLayout disc = new FrameLayout(c);
        disc.setBackground(Theme.rounded(Theme.BLACK, dp(18)));
        disc.addView(Theme.icon(c, icon, Theme.ACCENT, 18));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(36), dp(36));
        dlp.rightMargin = dp(10);
        hero.addView(disc, dlp);
        LinearLayout heroText = new LinearLayout(c);
        heroText.setOrientation(LinearLayout.VERTICAL);
        TextView ht = Theme.text(c, title, Theme.Type.TITLE_S);
        ht.setTextSize(15f);
        ht.setTextColor(Theme.BLACK);
        TextView hs = Theme.oneLine(Theme.text(c, sub, Theme.Type.LABEL));
        hs.setTextSize(12f);
        hs.setTextColor(0x8C000000);
        heroText.addView(ht);
        heroText.addView(hs, Theme.lp(Theme.WRAP, Theme.WRAP, dp(2)));
        hero.addView(heroText, new LinearLayout.LayoutParams(0, Theme.WRAP, 1));
        hero.addView(Theme.icon(c, R.drawable.ic_chevron_right, 0x66000000, 18));
        hero.setClickable(true);
        hero.setOnClickListener(v -> {
            Theme.tap(v);
            action.run();
        });
        Theme.pressable(hero, 0.97f);
        return hero;
    }

    private View tile(int icon, String label, Runnable action) {
        LinearLayout t = new LinearLayout(c);
        t.setOrientation(LinearLayout.HORIZONTAL);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(6), 0, dp(6), 0);
        t.setBackground(Theme.ripple(Theme.rounded(Theme.FILL, dp(16), Theme.HAIRLINE, Math.max(1, dp(0.8f))), dp(16)));
        t.addView(Theme.icon(c, icon, Theme.TEXT, 17), new LinearLayout.LayoutParams(dp(17), dp(17)));
        TextView l = Theme.oneLine(Theme.text(c, label, Theme.Type.LABEL));
        l.setTextColor(Theme.TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Theme.WRAP, Theme.WRAP);
        lp.leftMargin = dp(6);
        t.addView(l, lp);
        t.setClickable(true);
        t.setOnClickListener(v -> {
            Theme.tap(v);
            action.run();
        });
        Theme.pressable(t, 0.94f);
        return t;
    }

    void dismiss() {
        if (root == null) return;
        View r = root;
        View pnl = panel;
        root = null;
        panel = null;
        pnl.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setStartDelay(0).setDuration(170)
                .setInterpolator(Theme.ACCELERATE).withEndAction(() -> {
                    try {
                        wm.removeView(r);
                    } catch (Exception ignored) {
                    }
                }).start();
    }

    void dismissNow() {
        if (root == null) return;
        try {
            wm.removeView(root);
        } catch (Exception ignored) {
        }
        root = null;
        panel = null;
    }
}
