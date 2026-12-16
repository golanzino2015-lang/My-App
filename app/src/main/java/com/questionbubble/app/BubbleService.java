package com.questionbubble.app;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Always-on part of the app. Runs as an Accessibility Service (the same permission auto-clickers
 * use) so it can float the orb over Block Blast, take screenshots of the game, and drag pieces.
 */
public class BubbleService extends AccessibilityService {

    /** The running service, or null when Accessibility access is off. */
    static BubbleService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private FloatingBubble bubble;
    private MenuPopover menu;
    private Island island;
    private BlastPlayer blast;
    private long menuClosedAt;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
        if (Prefs.K_BUBBLE_VISIBLE.equals(key)) {
            if (Prefs.bubbleVisible(this)) showBubble();
            else {
                menu.dismissNow();
                bubble.remove();
            }
        } else if ("theme".equals(key) || Prefs.K_BUBBLE_SIZE.equals(key)) {
            if ("theme".equals(key)) Theme.apply(this);
            menu.dismissNow();
            if (bubble.isShowing()) {
                bubble.removeNow();
                showBubble();
                if (blastMode() != BlastPlayer.Mode.OFF) bubble.setHidden(true);
            }
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        wm = getSystemService(WindowManager.class);
        Fonts.init(this);
        island = new Island(this, wm);
        menu = new MenuPopover(this, wm);
        bubble = new FloatingBubble(this, wm, new FloatingBubble.Callbacks() {
            @Override
            public void onTap() {
                toggleMenu();
            }

            @Override
            public void onLongPress() {
                // hold the orb: start the step-by-step guide right away
                closeMenu();
                startBlast(blastMode() == BlastPlayer.Mode.OFF ? BlastPlayer.Mode.HINT : BlastPlayer.Mode.OFF);
            }

            @Override
            public void onDragStart() {
                closeMenu();
            }

            @Override
            public void onDismissed() {
                Prefs.setBubbleVisible(BubbleService.this, false);
                island.show(Island.Kind.INFO, "Bubble hidden", "Open the app to bring it back", 3200);
            }
        });
        blast = new BlastPlayer(this, wm, () -> setBubbleHidden(false));
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefListener);
        if (Prefs.bubbleVisible(this)) showBubble();
        instance = this;
    }

    private void showBubble() {
        if (!bubble.isShowing()) bubble.show(Prefs.bubbleSize(this));
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Only used to know which app is on screen, so auto-play can start, pause and never touch
        // any other app.
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && blast != null
                && event.getPackageName() != null) {
            blast.onForeground(event.getPackageName().toString());
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (menu != null) menu.dismissNow();
        if (bubble != null) main.postDelayed(bubble::resnap, 350);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cleanup();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cleanup();
        super.onDestroy();
    }

    private void cleanup() {
        if (instance == this) instance = null;
        try {
            Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefListener);
        } catch (Exception ignored) {
        }
        if (blast != null) blast.destroy();
        if (menu != null) menu.dismissNow();
        if (island != null) island.hideNow();
        if (bubble != null) bubble.removeNow();
    }

    // ---------------------------------------------------------------- menu

    private void toggleMenu() {
        if (menu.isShowing()) {
            closeMenu();
            return;
        }
        // the tap that closed the menu via "outside touch" shouldn't immediately reopen it
        if (System.currentTimeMillis() - menuClosedAt < 600) return;
        menu.show(bubble.orbBounds(), bubble.safeArea(), bubble.onLeftSide(), blastMode(), new MenuPopover.Actions() {
            @Override
            public void auto() {
                closeMenu();
                startBlast(blastMode() == BlastPlayer.Mode.AUTO ? BlastPlayer.Mode.OFF : BlastPlayer.Mode.AUTO);
            }

            @Override
            public void hint() {
                closeMenu();
                startBlast(blastMode() == BlastPlayer.Mode.HINT ? BlastPlayer.Mode.OFF : BlastPlayer.Mode.HINT);
            }

            @Override
            public void board() {
                closeMenu();
                blastSetup();
            }

            @Override
            public void settings() {
                closeMenu();
                startActivity(new Intent(BubbleService.this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        }, () -> {
            menuClosedAt = System.currentTimeMillis();
            closeMenu();
        });
        bubble.setMenuOpen(true);
    }

    private void closeMenu() {
        if (menu.isShowing()) menu.dismiss();
        bubble.setMenuOpen(false);
    }

    // ---------------------------------------------------------------- Block Blast

    /** Hide the orb while auto-play runs (it would cover the board), show it again after. */
    void setBubbleHidden(boolean hidden) {
        if (bubble != null && bubble.isShowing()) bubble.setHidden(hidden);
    }

    void blastMessage(String title, String body) {
        if (island != null) island.show(Island.Kind.INFO, title, body, 5000);
    }

    BlastPlayer.Mode blastMode() {
        return blast == null ? BlastPlayer.Mode.OFF : blast.mode();
    }

    /** Start auto-play or hints (from the bubble or the app), or stop them with Mode.OFF. */
    void startBlast(BlastPlayer.Mode m) {
        if (blast == null) return;
        if (m == BlastPlayer.Mode.OFF) {
            blast.stop(null);
            return;
        }
        if (!BlastPlayer.gameInstalled(this)) {
            island.show(Island.Kind.INFO, "Block Blast isn't installed", "Install it from the Play Store, then try again", 4500);
            return;
        }
        blast.start(m);
    }

    void blastSetup() {
        if (blast != null) blast.openSetup();
    }
}
