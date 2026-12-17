package com.questionbubble.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Plays Block Blast, or shows hints, from outside the game: it takes a screenshot, reads the board
 * and tray (BlastVision), asks our engine for the best plan (BlastEngine), and drags the first
 * piece into place with an accessibility gesture, like a finger would. Then it looks again.
 *
 * Dragging: when you pick up a piece, the game draws it above your finger. Each move presses on the
 * tray piece, slides the finger to a set number of rows below the target (2.7, 2.5 or 3, see
 * BlastDrag) and lets go; the game snaps the piece to the nearest cells. (A mode that watches the
 * held piece and lines it up is still here, off: WATCH_DRAG.) It only drags while Block Blast is on
 * screen.
 */
final class BlastPlayer {

    enum Mode { OFF, AUTO, HINT }

    /** For the bubble menu: is auto-play or hinting running? */
    static volatile Mode current = Mode.OFF;

    /** Package names Block Blast is known by; any app whose name contains "Block Blast" also counts. */
    private static final String[] KNOWN_PACKAGES = {"com.block.juggle"};
    private static final String GAME_LABEL = "block blast";

    private final AccessibilityService svc;
    private final WindowManager wm;
    private final Runnable onStopped;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final BlastEngine engine = new BlastEngine();
    private final BlastHud hud;
    private BlastHintView hint;
    private BlastSetupView setup;
    private Bitmap setupShot;

    private Mode mode = Mode.OFF;
    private int generation;
    private String foreground;
    private boolean inGame = true;
    private long lastShot;
    private int[] pixels, trackPixels;
    private int shotW, shotH;
    private BlastVision.Reading last, hinted;
    // the one-piece-at-a-time guide
    private BlastEngine.Plan guidePlan;
    private int guideStep, guideOdd;
    private long guideBefore;
    private boolean windowShots = true; // screenshot only the game's window, so our highlight isn't in it
    private boolean lastWasWindowShot;
    private int windowMisses;
    private int fails, notPlaced, moves, lines;
    private float trayScale;
    private boolean scaleSure;          // trayScale was measured from a real placement
    private BlastVision.Reading prevStable;
    /** The board found last time (left, top, right, bottom), so the next read skips the whole-screen search. */
    private volatile int[] gridBox;
    private volatile int gridW, gridH;
    /** 0: drag straight there by calculation. -1: the last set went wrong, so check the next first drag. */
    private int trusted;
    private BlastRecorder recorder;     // bug-report recording, when turned on in Settings
    private BlastDragModel drag = new BlastDragModel(); // how the game moves a held piece (measured)
    private Pending pending;
    private BlastRecorder lastRec;      // the recorder of the move whose result we're waiting for
    private boolean singleStroke;
    private long waitingSince;

    private static final class Pending {
        long board;
        BlastEngine.Move move;
        boolean trusted;    // dragged straight there by calculation, without checking the held piece
        int count = 1;      // pieces placed one after another before the board is looked at again
        int cleared;        // lines those pieces should clear
        int slots;          // tray slots they came from (bit per slot)
        long placed;        // the cells the pieces were put on
        boolean firstLook;  // checked, and it was already right at the first look
    }


    BlastPlayer(AccessibilityService svc, WindowManager wm, Runnable onStopped) {
        this.svc = svc;
        this.wm = wm;
        this.onStopped = onStopped;
        this.hud = new BlastHud(svc, wm);
    }

    Mode mode() {
        return mode;
    }

    // ------------------------------------------------------------------ start / stop

    void start(Mode m) {
        if (m == Mode.OFF) {
            stop(null);
            return;
        }
        boolean wasOff = mode == Mode.OFF;
        mode = m;
        current = m;
        if (m == Mode.AUTO) {
            // fast screen reading: Android asks you once each time auto-play starts
            if (wasOff) ScreenFeed.declined = false;
            ScreenFeed.request(svc);
        }
        generation++;
        forget();
        hinted = null;
        guidePlan = null;
        pending = null;
        fails = 0;
        notPlaced = 0;
        if (wasOff) {
            moves = 0;
            lines = 0;
        }
        // only trust a tray size that was measured from a real placement (old guesses could be wrong)
        scaleSure = Prefs.blastTraySure(svc);
        trayScale = scaleSure ? Prefs.blastTrayScale(svc) : 0;
        prevStable = null;
        gridBox = null;
        trusted = 0;
        drag = BlastDragModel.load(Prefs.blastDrag(svc));
        recorder = Prefs.blastRecord(svc) && m == Mode.AUTO ? new BlastRecorder(svc) : null;
        if (recorder != null) {
            android.graphics.Rect scr = wm.getMaximumWindowMetrics().getBounds();
            String ver = "?";
            try {
                ver = svc.getPackageManager().getPackageInfo(svc.getPackageName(), 0).versionName;
            } catch (Exception ignored) {
            }
            recorder.line("Blast Bot " + ver + " recording · screen " + scr.width() + "x" + scr.height()
                    + " · Android " + android.os.Build.VERSION.SDK_INT + " · " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                    + " · speed " + Prefs.blastSpeed(svc) + " · drag: " + drag);
        }
        hud.showPlaying(m == Mode.AUTO, hudActions);
        hud.status(null, "Looking at the board");
        BubbleService bs = BubbleService.instance;
        if (bs != null) bs.setBubbleHidden(true);
        removeHint();
        if (m == Mode.HINT) addHint();
        // not in the game? open it first
        if (foreground != null && !inGame) {
            if (launchGame()) hud.status(null, "Opening Block Blast");
            else hud.status(null, "Open Block Blast to start");
        }
        again(generation, 400);
    }

    void stop(String why) {
        if (mode == Mode.OFF) return;
        mode = Mode.OFF;
        current = Mode.OFF;
        generation++;
        if (recorder != null) {
            BlastRecorder rec = recorder;
            recorder = null;
            rec.line("stopped" + (why != null ? ": " + why : ""));
            try {
                work.execute(rec::flush);
            } catch (Exception ignored) {
            }
        }
        pending = null;
        chain = null;
        ScreenFeed.stopAll(svc);
        removeHint();
        hud.hide();

        onStopped.run();
    }

    void destroy() {
        stop(null);
        removeSetup(null);
        hud.hideNow();
        work.shutdownNow();
    }

    private final BlastHud.Actions hudActions = new BlastHud.Actions() {
        @Override
        public void stop() {
            BlastPlayer.this.stop(null);
        }

        @Override
        public void switchMode() {
            Mode next = mode == Mode.AUTO ? Mode.HINT : Mode.AUTO;
            mode = next;
            current = next;
            generation++;
            pending = null;
            forget();
            hinted = null;
            guidePlan = null;
            hud.setMode(next == Mode.AUTO);
            hud.status(next == Mode.AUTO ? "Auto-play" : "Hints", "Looking at the board");
            removeHint();
            if (next == Mode.HINT) addHint();
            again(generation, 200);
        }

        @Override
        public void setup() {
            openSetup();
        }
    };

    // ------------------------------------------------------------------ which app is on screen

    /** Called by the service whenever another window comes to the front. */
    void onForeground(String pkg) {
        if (pkg == null || pkg.equals(svc.getPackageName()) || pkg.equals("com.android.systemui")) return;
        boolean wasIn = foreground != null && inGame;
        foreground = pkg;
        inGame = isGame(pkg);
        if (mode != Mode.OFF) {
            if (!inGame) {
                hud.setState(1);
                hud.status(null, "Paused · go back to Block Blast to continue");
                if (hint != null) hint.setVisibility(View.INVISIBLE);
            }
            return;
        }
        if (inGame && !wasIn) {
            // the game just opened
            if (Prefs.blastAutoStart(svc)) main.postDelayed(() -> {
                if (mode == Mode.OFF && inGame) start(Mode.AUTO);
            }, 1500);
            else {
                hud.showPrompt(new BlastHud.PromptActions() {
                    @Override
                    public void auto() {
                        start(Mode.AUTO);
                    }

                    @Override
                    public void hints() {
                        start(Mode.HINT);
                    }

                    @Override
                    public void dismiss() {
                        hud.hide();
                    }
                });
                main.postDelayed(() -> {
                    if (mode == Mode.OFF) hud.hide();
                }, 8000);
            }
        } else if (!inGame && mode == Mode.OFF) {
            hud.hide();
        }
    }

    private final Map<String, Boolean> gameCache = new HashMap<>();

    private boolean isGame(String pkg) {
        if (pkg.equals(Prefs.blastPackage(svc))) return true;
        Boolean b = gameCache.get(pkg);
        if (b != null) return b;
        boolean yes = false;
        for (String k : KNOWN_PACKAGES) if (k.equals(pkg)) yes = true;
        if (!yes) {
            try {
                PackageManager pm = svc.getPackageManager();
                CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                yes = label != null && label.toString().toLowerCase(Locale.ROOT).contains(GAME_LABEL);
            } catch (Exception ignored) {
            }
        }
        gameCache.put(pkg, yes);
        return yes;
    }

    /** Open Block Blast. False if it isn't installed. */
    boolean launchGame() {
        PackageManager pm = svc.getPackageManager();
        String saved = Prefs.blastPackage(svc);
        String pkg = null;
        if (!saved.isEmpty() && pm.getLaunchIntentForPackage(saved) != null) pkg = saved;
        if (pkg == null) {
            for (String k : KNOWN_PACKAGES) if (pm.getLaunchIntentForPackage(k) != null) pkg = k;
        }
        if (pkg == null) {
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(q, 0);
            for (ResolveInfo ri : apps) {
                CharSequence l = ri.loadLabel(pm);
                if (l != null && l.toString().toLowerCase(Locale.ROOT).contains(GAME_LABEL)) {
                    pkg = ri.activityInfo.packageName;
                    break;
                }
            }
        }
        if (pkg == null) return false;
        Intent i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            svc.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean gameInstalled(Context c) {
        PackageManager pm = c.getPackageManager();
        String saved = Prefs.blastPackage(c);
        if (!saved.isEmpty() && pm.getLaunchIntentForPackage(saved) != null) return true;
        for (String k : KNOWN_PACKAGES) if (pm.getLaunchIntentForPackage(k) != null) return true;
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
            CharSequence l = ri.loadLabel(pm);
            if (l != null && l.toString().toLowerCase(Locale.ROOT).contains(GAME_LABEL)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ the loop

    private void tick() {
        if (mode == Mode.OFF || setup != null) return;
        int gen = generation;
        String app = activeApp();
        if (app != null && !app.equals(svc.getPackageName())) {
            boolean was = inGame;
            foreground = app;
            inGame = isGame(app);
            if (inGame && !was) {
                hud.setState(0);
                hud.status(null, "Looking at the board");
            } else if (!inGame) {
                hud.setState(1);
                hud.status(null, "Paused · go back to Block Blast to continue");
                if (hint != null) hint.setVisibility(View.INVISIBLE);
            }
        }
        if (foreground != null && !inGame) {
            main.postDelayed(() -> {
                if (gen == generation) tick();
            }, 1000);
            return;
        }
        boolean hideHint = hint != null && hint.getVisibility() == View.VISIBLE && !useWindowShots();
        if (hideHint) hint.setVisibility(View.INVISIBLE);
        long wait = Math.max(0, lastShot + gap() - SystemClock.uptimeMillis());
        main.postDelayed(() -> capture(gen), Math.max(wait, hideHint ? 70 : 0));
    }

    /** The app whose window is active right now (more reliable than window events). */
    private String activeApp() {
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !(w.isActive() || w.isFocused())) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                CharSequence p = root.getPackageName();
                return p == null ? null : p.toString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void again(int gen, long delay) {
        main.postDelayed(() -> {
            if (gen == generation) tick();
        }, delay);
    }

    private boolean useWindowShots() {
        return windowShots && mode == Mode.HINT && android.os.Build.VERSION.SDK_INT >= 34;
    }

    /** The game's window: the active app window. */
    private AccessibilityWindowInfo gameWindow() {
        try {
            for (AccessibilityWindowInfo w : svc.getWindows())
                if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && (w.isActive() || w.isFocused())) return w;
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Screenshot of only the game's window (Android 14+), laid onto a screen-sized picture, so the
     * highlight we draw on top never gets in the way of reading the board.
     */
    @android.annotation.TargetApi(34)
    private boolean captureWindow(int gen) {
        AccessibilityWindowInfo win = gameWindow();
        if (win == null) return false;
        android.graphics.Rect at = new android.graphics.Rect();
        win.getBoundsInScreen(at);
        android.graphics.Rect screen = wm.getMaximumWindowMetrics().getBounds();
        int sw = screen.width(), sh = screen.height();
        lastShot = SystemClock.uptimeMillis();
        try {
            svc.takeScreenshotOfWindow(win.getId(), work, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    int[] size = new int[2];
                    int[] own = toPixels(result, trackPixels, size, at.width(), at.height());
                    BlastVision.Reading r = null;
                    if (own != null) {
                        trackPixels = own;
                        int ww = size[0], wh = size[1];
                        if (pixels == null || pixels.length != sw * sh) pixels = new int[sw * sh];
                        java.util.Arrays.fill(pixels, 0xFF000000);
                        for (int y = 0; y < wh; y++) {
                            int sy = y + at.top;
                            if (sy < 0 || sy >= sh) continue;
                            int x0 = Math.max(0, -at.left), x1 = Math.min(ww, sw - at.left);
                            if (x1 > x0) System.arraycopy(own, y * ww + x0, pixels, sy * sw + at.left + x0, x1 - x0);
                        }
                        shotW = sw;
                        shotH = sh;
                        try {
                            r = readScreen(pixels, sw, sh);
                        } catch (Exception ignored) {
                        }
                    }
                    BlastVision.Reading rr = r;
                    main.post(() -> {
                        lastWasWindowShot = true;
                        onReading(gen, rr);
                    });
                }

                @Override
                public void onFailure(int errorCode) {
                    // not allowed for this window: go back to hiding the highlight for full screenshots
                    main.post(() -> {
                        windowShots = false;
                        if (gen == generation) again(gen, 200);
                    });
                }
            });
            return true;
        } catch (Exception e) {
            windowShots = false;
            return false;
        }
    }

    private void capture(int gen) {
        if (gen != generation || mode == Mode.OFF) return;
        ScreenFeed f = feed();
        if (f != null) {
            lastShot = SystemClock.uptimeMillis();
            work.execute(() -> {
                int[] size = new int[2];
                int[] px = f.frame(pixels, size);
                BlastVision.Reading r = null;
                if (px != null) {
                    pixels = px;
                    shotW = size[0];
                    shotH = size[1];
                    try {
                        r = readScreen(px, size[0], size[1]);
                    } catch (Exception ignored) {
                    }
                }
                BlastVision.Reading rr = r;
                boolean none = px == null;
                main.post(() -> {
                    if (none) again(gen, 60); // no frame yet: the feed is just starting
                    else onReading(gen, rr);
                });
            });
            return;
        }
        if (useWindowShots() && captureWindow(gen)) return;
        if (hint != null && hint.getVisibility() == View.VISIBLE) {
            // full screenshots would include the highlight: hide it for a moment
            hint.setVisibility(View.INVISIBLE);
            main.postDelayed(() -> capture(gen), 70);
            return;
        }
        lastShot = SystemClock.uptimeMillis();
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, work, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    BlastVision.Reading r = null;
                    int[] size = new int[2];
                    android.graphics.Rect scr = wm.getMaximumWindowMetrics().getBounds();
                    int[] px = toPixels(result, pixels, size, scr.width(), scr.height());
                    if (px != null) {
                        pixels = px;
                        shotW = size[0];
                        shotH = size[1];
                        try {
                            r = readScreen(px, size[0], size[1]);
                        } catch (Exception ignored) {
                        }
                    }
                    BlastVision.Reading rr = r;
                    main.post(() -> onReading(gen, rr));
                }

                @Override
                public void onFailure(int errorCode) {
                    main.post(() -> {
                        if (gen != generation) return;
                        if (hint != null) hint.setVisibility(View.VISIBLE);
                        again(gen, 500);
                    });
                }
            });
        } catch (Exception e) {
            again(gen, 800);
        }
    }

    /**
     * Copies a screenshot into an ARGB pixel array (reusing buf when it fits); size gets {w, h}.
     * If the picture isn't tw x th (some phones shoot games at a lower resolution), it's stretched
     * to that size first, so every position in it is a real screen position.
     */
    private static int[] toPixels(AccessibilityService.ScreenshotResult result, int[] buf, int[] size, int tw, int th) {
        HardwareBuffer hb = result.getHardwareBuffer();
        try {
            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
            Bitmap soft = hw == null ? null : hw.copy(Bitmap.Config.ARGB_8888, false);
            if (hw != null) hw.recycle();
            if (soft == null) return null;
            if (tw > 0 && th > 0 && (soft.getWidth() != tw || soft.getHeight() != th)) {
                Bitmap scaled = Bitmap.createScaledBitmap(soft, tw, th, true);
                if (scaled != soft) soft.recycle();
                soft = scaled;
            }
            int w = soft.getWidth(), h = soft.getHeight();
            if (buf == null || buf.length != w * h) buf = new int[w * h];
            soft.getPixels(buf, 0, w, 0, 0, w, h);
            soft.recycle();
            size[0] = w;
            size[1] = h;
            return buf;
        } catch (Exception e) {
            return null;
        } finally {
            hb.close();
        }
    }

    /** The last few readings while waiting for the screen to settle. */
    private final ArrayDeque<BlastVision.Reading> recent = new ArrayDeque<>();
    private int unsettled;

    /** Two matching readings must be at least this far apart (with the live feed they can be a frame apart). */
    private static final long SETTLED_MS = 150;

    private void forget() {
        last = null;
        recent.clear();
        unsettled = 0;
    }

    /**
     * The reading to play from, or null to look again. Animations and little effects at the sides
     * can change a reading from one screenshot to the next, so instead of waiting for two in a row
     * to agree exactly, it takes:
     * - this one, if it shows exactly the board the last move should have made
     * - this one, if it matches any of the last few
     * - after 4 screenshots that never agreed: what most of them say, cell by cell and piece by piece
     */
    private BlastVision.Reading settle(BlastVision.Reading r) {
        BlastVision.Reading pick = null;
        r.at = SystemClock.uptimeMillis();
        if (asPlanned(r)) pick = r;
        else for (BlastVision.Reading o : recent) if (r.sameAs(o) && r.at - o.at >= settledMs()) pick = r;
        if (pick == null) {
            recent.addLast(r);
            while (recent.size() > 6) recent.removeFirst();
            if (++unsettled >= 6) pick = BlastVision.consensus(new ArrayList<>(recent));
        }
        if (pick == null) return null;
        recent.clear();
        unsettled = 0;
        last = pick;
        return pick;
    }

    private long settledMs() {
        return feed() != null ? 40 : SETTLED_MS;
    }

    /**
     * Right after a set: the board is already known (it's what the moves make), so don't wait for
     * it. If the screen shows that board, or that board with the cleared lines still fading out,
     * take it as that board straight away. Then it only takes the tray being readable: the pieces
     * that weren't used still there, or the new pieces read the same in two frames in a row
     * (same shapes, same spots, so they've stopped sliding in).
     */
    private boolean asPlanned(BlastVision.Reading r) {
        Pending p = pending;
        BlastVision.Reading before = prevStable;
        if (p == null || before == null) return false;
        long after = p.move.after;
        long cleared = (p.board | p.placed) & ~after;   // cells of the lines the set cleared
        long extra = r.board & ~after, missing = after & ~r.board;
        if (missing != 0 || (extra & ~cleared) != 0) return false;
        boolean refill = true;
        for (int i = 0; i < 3; i++) if ((p.slots >> i & 1) == 0 && before.slots[i] != null) refill = false;
        if (!refill) {
            for (int i = 0; i < 3; i++) {
                if ((p.slots >> i & 1) != 0) {
                    if (r.slots[i] != null) return false;
                    continue;
                }
                BlastVision.Slot a = before.slots[i], b = r.slots[i];
                if ((a == null) != (b == null)) return false;
                if (a != null && !a.piece.sameShape(b.piece)) return false;
            }
        } else {
            if (r.pieceCount() < 3) return false; // new pieces still coming in
            boolean still = false;
            for (BlastVision.Reading o : recent) if (sameTray(r, o) && r.at - o.at >= 15) still = true;
            if (!still) return false;
        }
        r.board = after;
        return true;
    }

    /** Same pieces in the same spots (within a few pixels). */
    private static boolean sameTray(BlastVision.Reading a, BlastVision.Reading b) {
        for (int i = 0; i < 3; i++) {
            BlastVision.Slot x = a.slots[i], y = b.slots[i];
            if ((x == null) != (y == null)) return false;
            if (x == null) continue;
            if (!x.piece.sameShape(y.piece)) return false;
            if (Math.abs(x.left - y.left) > 3 || Math.abs(x.top - y.top) > 3 || Math.abs(x.right - y.right) > 3
                    || Math.abs(x.bottom - y.bottom) > 3) return false;
        }
        return true;
    }

    /**
     * Read the screen. Where the board is: where it was found last time (checked: it must still
     * fit there), else a search of the whole screen, and only if that finds nothing, the box you
     * lined up. Any board that's too small or off the screen is thrown out.
     */
    private BlastVision.Reading readScreen(int[] px, int w, int h) {
        BlastVision v = new BlastVision(px, w, h);
        BlastVision.Reading r = null;
        int[] cached = gridBox;
        if (cached != null && gridW == w && gridH == h) {
            r = v.read(cached, trayScale, scaleSure);
            BlastVision.Grid g = r.grid;
            if (!sane(g, w, h) || Math.abs(g.x0 - cached[0]) > g.cell * 0.15f || Math.abs(g.y0 - cached[1]) > g.cell * 0.15f
                    || Math.abs(8 * g.cell - (cached[2] - cached[0])) > g.cell * 0.3f) r = null;
        }
        if (r == null) {
            r = v.read(null, trayScale, scaleSure);
            if (!sane(r.grid, w, h)) r = null;
        }
        if (r == null) {
            int[] set = Prefs.blastBox(svc, w, h);
            if (set != null) {
                r = v.read(set, trayScale, scaleSure);
                if (!sane(r.grid, w, h)) r = null;
            }
        }
        if (r == null) {
            r = new BlastVision.Reading();
            r.problem = "Can't find the board's grid";
        }
        remember(r, w, h);
        return r;
    }

    private void remember(BlastVision.Reading r, int w, int h) {
        if (r != null && r.ok() && r.grid != null) {
            BlastVision.Grid g = r.grid;
            gridW = w;
            gridH = h;
            gridBox = new int[]{Math.round(g.x0), Math.round(g.y0), Math.round(g.x0 + 8 * g.cell), Math.round(g.y0 + 8 * g.cell)};
        } else if (r == null || r.grid == null) {
            gridBox = null; // look over the whole screen again next time
        }
    }

    /** A real board: on the screen and at least nearly half its width. */
    private static boolean sane(BlastVision.Grid g, int w, int h) {
        if (g == null) return false;
        float side = 8 * g.cell;
        return side >= 0.45f * Math.min(w, h) && g.x0 > -g.cell * 0.3f && g.x0 + side < w + g.cell * 0.3f
                && g.y0 > 0 && g.y0 + side < h;
    }

    private void onReading(int gen, BlastVision.Reading r) {
        if (gen != generation || mode == Mode.OFF) return;
        // window-only screenshots that keep failing to show the board: use full screenshots instead
        boolean fromWindow = lastWasWindowShot;
        lastWasWindowShot = false;
        if (fromWindow) {
            if (r == null || r.grid == null) {
                if (++windowMisses >= 4) windowShots = false;
            } else {
                windowMisses = 0;
            }
        }
        if (hint != null && inGame) hint.setVisibility(View.VISIBLE);
        if (r == null || !r.ok()) {
            fails++;
            if (r != null && r.grid != null) {
                // the board is there but the tray is empty: the last piece of the set went in.
                // Note it as soon as the board shows it, then keep looking for the new pieces
                if (pending != null && r.board == pending.move.after) {
                    learn(pending, r);
                    pending = null;
                    if (mode == Mode.OFF || gen != generation) return;
                }
                if (waitingSince == 0) waitingSince = SystemClock.uptimeMillis();
                long waited = SystemClock.uptimeMillis() - waitingSince;
                if (pending == null && waited > 1500) {
                    hud.setState(1);
                    hud.status(null, waited > 4000 ? "Waiting · press Play / Play again in the game" : "Waiting for pieces");
                }
                if (hint != null && (guidePlan == null || fails > 4)) hint.show(null, null);
                again(gen, waited > 4000 ? 600 : 0); // new pieces come quickly: look again right away
                return;
            }
            hud.setState(1);
            hud.status(null, fails > 6 ? "Can't find the board · tap the frame button to line it up" : "Looking for the board");
            // keep the highlight through a short hiccup (like your finger dragging the piece)
            if (hint != null && (guidePlan == null || fails > 4)) hint.show(null, null);
            again(gen, fails > 10 ? 1200 : 600);
            return;
        }
        fails = 0;
        waitingSince = 0;
        if (!scaleSure && r.trayScale > 0 && r.pieceCount() >= 2) trayScale = r.trayScale;
        // remember which app the board is in
        if (foreground != null && Prefs.blastPackage(svc).isEmpty()) {
            Prefs.setBlastPackage(svc, foreground);
            gameCache.put(foreground, true);
            inGame = true;
        }
        // wait until two screenshots in a row agree (animations finished), unless this one already
        // shows exactly the board the last move should have made, with the other pieces untouched
        BlastVision.Reading settled = settle(r);
        if (settled == null) {
            if (unsettled >= 3) hud.status(null, "Reading the pieces");
            again(gen, 0);
            return;
        }
        r = settled;
        // a piece was placed: measure the real tray block size from it
        if (prevStable != null && prevStable.board != r.board) {
            float sc = BlastVision.learnTrayScale(prevStable, r);
            if (sc > 0) {
                boolean changed = !scaleSure || Math.abs(sc - trayScale) > sc * 0.03f;
                trayScale = sc;
                scaleSure = true;
                Prefs.setBlastTrayScale(svc, sc);
                if (changed) {
                    // read the tray again with the measured size
                    prevStable = null;
                    forget();
                    again(gen, 0);
                    return;
                }
            }
        }
        prevStable = r;
        if (pending != null) {
            learn(pending, r);
            pending = null;
            if (mode == Mode.OFF || gen != generation) return;
        }
        if (mode == Mode.HINT && guide(gen, r)) return;
        BlastVision.Reading now = r;
        work.execute(() -> {
            BlastEngine.Plan plan = engine.solve(now.board, now.pieces());
            main.post(() -> onPlan(gen, now, plan));
        });
    }

    private void onPlan(int gen, BlastVision.Reading r, BlastEngine.Plan plan) {
        if (gen != generation || mode == Mode.OFF) return;
        if (plan.moves.isEmpty()) {
            hud.setState(2);
            hud.status(null, "No moves left · start a new game and I'll keep going");
            if (hint != null) hint.show(null, null);
            hinted = null;
            guidePlan = null;
            again(gen, 1500);
            return;
        }
        hud.setState(0);
        if (mode == Mode.HINT) {
            guidePlan = plan;
            guideStep = 0;
            showGuide(r);
            again(gen, 600);
            return;
        }
        if (!inGame && foreground != null) {
            again(gen, 1000);
            return;
        }
        // once the drag is measured, the plan's other pieces go straight after the first one,
        // without looking at the board in between
        chain = drag.measured && plan.moves.size() > 1 ? new ArrayList<>(plan.moves.subList(1, plan.moves.size())) : null;
        chainFrom = r;
        chainDone = 0;
        play(gen, r, plan.moves.get(0), false, plan.complete);
    }

    /** The plan's pieces still to place right after this one, all read from chainFrom. */
    private List<BlastEngine.Move> chain;
    private BlastVision.Reading chainFrom;
    private int chainDone;

    /** A drop finished: place the next piece of the plan straight away, or look at the board. */
    private void afterDrop(int gen, boolean ok, long delay) {
        if (gen != generation || mode == Mode.OFF) return;
        if (ok && chain != null && !chain.isEmpty() && mode == Mode.AUTO && pending != null) {
            BlastEngine.Move next = chain.remove(0);
            chainDone++;
            main.postDelayed(() -> {
                if (gen == generation && mode == Mode.AUTO) play(gen, chainFrom, next, true, true);
            }, feed() != null ? 70 : Math.max(90, delay));
            return;
        }
        chain = null;
        // the board is already known: start reading the new pieces right away
        again(gen, feed() != null ? 0 : delay);
    }

    private void play(int gen, BlastVision.Reading r, BlastEngine.Move m, boolean chained, boolean complete) {
        BlastVision.Slot s = r.slots[m.slot];
        if (s == null) {
            chain = null;
            again(gen, 400);
            return;
        }
        float[] to = aim(r.grid, m, s);
        Pending p;
        long boardBefore = chained && pending != null ? pending.move.after : r.board;
        if (chained && pending != null) {
            // one result check for the whole set: from the board before the first piece to the board after this one
            p = pending;
            p.trusted = p.trusted || p.firstLook;
            p.firstLook = false;
            p.count++;
            p.cleared += m.cleared;
            p.move = m;
            p.slots |= 1 << m.slot;
            p.placed |= m.piece.mask << (m.row * 8 + m.col);
        } else {
            p = new Pending();
            p.board = r.board;
            p.move = m;
            p.cleared = m.cleared;
            p.slots = 1 << m.slot;
            p.placed = m.piece.mask << (m.row * 8 + m.col);
            // with the live feed a check costs a frame or two, so every piece is checked by its ghost
            p.trusted = drag.measured && trusted >= 0 && feed() == null;
            pending = p;
        }
        int[] sp = speed();
        if (WATCH_DRAG && (!chained || feed() != null) && !p.trusted && !singleStroke && pixels != null && pixels.length == shotW * shotH) {
            // watch the piece while holding it and line it up before letting go
            track(gen, r, m, s, to, boardBefore);
            return;
        }
        hud.status(null, "Move " + (moves + 1 + chainDone) + (lines > 0 ? " · " + lines + (lines == 1 ? " line" : " lines") + " cleared" : "")
                + (complete ? "" : " · last pieces that fit"));
        float[] grab = grabPoint(s, m.piece);
        if (recorder != null && recorder.wanted()) {
            BlastRecorder rec = recorder;
            rec.startMove(m.piece.name + " (" + m.piece.w + "x" + m.piece.h + ") from tray slot " + m.slot
                    + " to row " + m.row + " col " + m.col
                    + String.format(Locale.US, " | grid x0=%.1f y0=%.1f cell=%.1f | press %.0f,%.0f | let go at %.0f,%.0f (%.1f rows below)",
                    r.grid.x0, r.grid.y0, r.grid.cell, grab[0], grab[1], to[0], to[1], BlastDrag.liftRows(m)));
            lastRec = rec;
            if (pixels != null && pixels.length == shotW * shotH) {
                int[] ref = pixels.clone();
                int w = shotW, h = shotH, n = rec.move();
                BlastVision.Grid g = r.grid;
                work.execute(() -> rec.frame(String.format(Locale.US, "m%02d_0_before.jpg", n), ref, w, h, g, m,
                        Float.NaN, Float.NaN, Float.NaN, Float.NaN, to[0], to[1]));
            }
        }
        drag(grab[0], grab[1], to[0], to[1], sp[0], sp[1], ok -> {
            if (gen != generation) return;
            if (!ok && !chained) pending = null;
            afterDrop(gen, ok, sp[2]);
        });
    }

    // ------------------------------------------------------------------ lining the piece up

    /** A drag where the finger stays down while we look at where the game draws the piece. */
    private final class Track {
        int gen;
        BlastVision.Grid g;
        BlastEngine.Move move;
        BlastVision.Slot slot;
        int[] ref;
        int w, h, skipAbove;
        long board;
        float targetRow, targetCol; // the piece's centre of mass when it's right, in board cells
        float massRow, massCol;     // centre of mass inside the piece's own box
        float f0x, f0y, p0x, p0y;   // where the finger pressed, and the piece's centre of mass in the tray (pixels)
        boolean measuring;          // visiting test spots to measure the game's drag
        int spot;                   // which test spot
        List<BlastDragModel.Sample> samples = new ArrayList<>();
        BlastDragModel.Sample lastAim;
        float x, y;                 // where the finger is
        GestureDescription.StrokeDescription stroke;
        boolean shotWaiting, shotReady, shotFailed;
        float[] seen;
        int steps, missing, holds, wiggle = 1;
        int color;                  // the held piece's own colour, to follow it and not its shadow
        int empty;                  // the colour of an empty cell
        int[] ghost;                // where the game's see-through landing ghost is: {row, col}, or null
        BlastRecorder rec;          // set while this move is being recorded
        int frames;
    }

    /** Most corrections before giving up on lining up a piece. */
    private static final int MAX_STEPS = 5;
    /**
     * Close enough to let go: the held piece within a fifth of a cell of its spot. The game rounds
     * the held piece's position to the nearest cell (seen on real screenshots), so this lands right.
     */
    private static final float ALIGNED = 0.4f;

    /** Test spots for measuring the drag, relative to the press: up, then up-left and up-right. */
    private static final float[][] TEST_SPOTS = {{0, -3f}, {-1.5f, -4.5f}, {1.5f, -4.5f}};

    private void track(int gen, BlastVision.Reading r, BlastEngine.Move m, BlastVision.Slot s, float[] start, long boardBefore) {
        Track t = new Track();
        t.gen = gen;
        t.g = r.grid;
        t.move = m;
        t.slot = s;
        t.ref = pixels.clone();
        t.w = shotW;
        t.h = shotH;
        ScreenFeed f = feed();
        if (f != null) {
            // the screen as it is now (earlier pieces of the set are on the board already)
            int[] size = new int[2];
            int[] now = f.frame(null, size);
            if (now != null && size[0] == t.w && size[1] == t.h) t.ref = now;
        }
        t.board = boardBefore;
        t.empty = r.emptyColor;
        t.skipAbove = hud.bottomOnScreen();
        t.color = BlastVision.pieceColor(t.ref, t.w, t.h, s);
        // the finder measures the piece's centre of mass, so compare with the same point of the target
        float sr = 0, sc = 0;
        int n = 0;
        for (int b = 0; b < 64; b++)
            if ((m.piece.mask >>> b & 1L) != 0) {
                sr += b / 8 + 0.5f;
                sc += b % 8 + 0.5f;
                n++;
            }
        t.massRow = n > 0 ? sr / n : m.piece.h / 2f;
        t.massCol = n > 0 ? sc / n : m.piece.w / 2f;
        t.targetRow = m.row + t.massRow;
        t.targetCol = m.col + t.massCol;
        int[] sp = speed();
        float[] grab = grabPoint(s, m.piece);
        float[] rest = restPoint(s, m.piece);
        t.f0x = grab[0];
        t.f0y = grab[1];
        t.p0x = rest[0];
        t.p0y = rest[1];
        t.measuring = !drag.measured;
        if (!t.measuring) start = drag.fingerFor(t.g.cx(t.targetCol), t.g.cy(t.targetRow), t.f0x, t.f0y, t.p0x, t.p0y, t.g.cell);
        else start = testSpot(t, 0);
        hud.status(null, "Move " + (moves + 1) + (t.measuring ? " · measuring how the game drags (1/" + TEST_SPOTS.length + ")" : " · placing"));
        if (recorder != null && recorder.wanted()) {
            BlastRecorder rec = t.rec = recorder;
            rec.startMove(m.piece.name + " (" + m.piece.w + "x" + m.piece.h + ") from tray slot " + m.slot
                    + " to row " + m.row + " col " + m.col
                    + String.format(Locale.US, " | grid x0=%.1f y0=%.1f cell=%.1f | slot box %d,%d-%d,%d | press %.0f,%.0f | first finger spot %.0f,%.0f (lift %.1f rows)",
                    t.g.x0, t.g.y0, t.g.cell, s.left, s.top, s.right, s.bottom, grab[0], grab[1], start[0], start[1],
                    BlastDrag.liftRows(m))
                    + String.format(Locale.US, " | piece colour %06X | piece in tray at %.0f,%.0f", t.color & 0xFFFFFF, t.p0x, t.p0y)
                    + (t.measuring ? " | MEASURING the drag first" : " | drag model: " + drag));
            int[] ref = t.ref;
            String name = String.format(Locale.US, "m%02d_0_before.jpg", rec.move());
            work.execute(() -> rec.frame(name, ref, t.w, t.h, t.g, m, Float.NaN, Float.NaN, Float.NaN, Float.NaN, grab[0], grab[1]));
        }
        final float[] first = start;
        Path a = new Path();
        a.moveTo(grab[0], grab[1]);
        a.lineTo(grab[0], grab[1] + 2);
        t.x = grab[0];
        t.y = grab[1] + 2;
        t.stroke = new GestureDescription.StrokeDescription(a, 0, sp[0], true);
        dispatch(t.stroke, ok -> {
            if (t.rec != null) t.rec.line("press: " + (ok ? "ok" : "REFUSED by the phone -> switching to plain drags"));
            if (!ok) {
                // this phone can't keep a finger down between gestures: use plain drags
                singleStroke = true;
                pending = null;
                if (gen == generation) again(gen, sp[2]);
                return;
            }
            moveTo(t, first[0], first[1], sp[1], true, ok2 -> {
                if (ok2) hold(t);
                else cancelled(t);
            });
        });
    }

    /** Finger position for test spot i (pixels), kept on screen. */
    private float[] testSpot(Track t, int i) {
        float c = t.g.cell;
        android.graphics.Rect screen = wm.getMaximumWindowMetrics().getBounds();
        float x = t.f0x + TEST_SPOTS[i][0] * c, y = t.f0y + TEST_SPOTS[i][1] * c;
        x = Math.max(c, Math.min(screen.width() - c, x));
        return new float[]{x, y};
    }

    /** A tray piece's centre of mass while it sits in the tray (pixels). */
    static float[] restPoint(BlastVision.Slot s, BlastEngine.Piece p) {
        float bw = (s.right - s.left) / (float) p.w, bh = (s.bottom - s.top) / (float) p.h;
        float sr = 0, sc = 0;
        int n = 0;
        for (int r = 0; r < p.h; r++)
            for (int c = 0; c < p.w; c++)
                if (p.filled(r, c)) {
                    sr += r + 0.5f;
                    sc += c + 0.5f;
                    n++;
                }
        if (n == 0) return new float[]{s.centerX(), s.centerY()};
        return new float[]{s.left + sc / n * bw, s.top + sr / n * bh};
    }

    /**
     * Where to press on a tray piece: the middle of the block nearest the middle of its box (the
     * middle of an L's box is empty space).
     */
    static float[] grabPoint(BlastVision.Slot s, BlastEngine.Piece p) {
        float bw = (s.right - s.left) / (float) p.w, bh = (s.bottom - s.top) / (float) p.h;
        float cx = s.centerX(), cy = s.centerY(), bx = cx, by = cy, best = Float.MAX_VALUE;
        for (int r = 0; r < p.h; r++)
            for (int c = 0; c < p.w; c++) {
                if (!p.filled(r, c)) continue;
                float x = s.left + (c + 0.5f) * bw, y = s.top + (r + 0.5f) * bh;
                float d = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                if (d < best) {
                    best = d;
                    bx = x;
                    by = y;
                }
            }
        return new float[]{bx, by};
    }

    /** Slide the held finger to (nx, ny). */
    private void moveTo(Track t, float nx, float ny, int ms, boolean keepDown, Done done) {
        android.graphics.Rect screen = wm.getMaximumWindowMetrics().getBounds();
        nx = Math.max(2, Math.min(screen.width() - 3, nx));
        ny = Math.max(2, Math.min(screen.height() - 3, ny));
        if (Math.abs(nx - t.x) < 1 && Math.abs(ny - t.y) < 1) nx = t.x + (t.wiggle = -t.wiggle);
        Path p = new Path();
        p.moveTo(t.x, t.y);
        p.lineTo(nx, ny);
        t.x = nx;
        t.y = ny;
        try {
            t.stroke = t.stroke.continueStroke(p, 0, ms, keepDown);
        } catch (Exception e) {
            done.run(false);
            return;
        }
        dispatch(t.stroke, done);
    }

    /** Keep the finger still for a moment while a screenshot is taken. */
    private void hold(Track t) {
        if (t.gen != generation || mode == Mode.OFF) {
            letGo(t, false);
            return;
        }
        if (++t.holds > 120) {
            letGo(t, false);
            return;
        }
        if (!t.shotWaiting && !t.shotReady) shoot(t);
        moveTo(t, t.x, t.y, feed() != null ? 50 : 100, true, ok -> {
            if (!ok) cancelled(t);
            else if (t.shotReady) decide(t);
            else hold(t);
        });
    }

    private void shoot(Track t) {
        t.shotWaiting = true;
        ScreenFeed f = feed();
        if (f != null) {
            // a frame or two for the game to draw the piece where the finger is now
            main.postDelayed(() -> work.execute(() -> {
                int[] size = new int[2];
                lookAtHeld(t, f.frame(trackPixels, size), size);
            }), 60);
            return;
        }
        long wait = Math.max(60, lastShot + SHOT_GAP - SystemClock.uptimeMillis());
        main.postDelayed(() -> {
            lastShot = SystemClock.uptimeMillis();
            try {
                svc.takeScreenshot(Display.DEFAULT_DISPLAY, work, new AccessibilityService.TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(AccessibilityService.ScreenshotResult result) {
                        int[] size = new int[2];
                        lookAtHeld(t, toPixels(result, trackPixels, size, t.w, t.h), size);
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        if (t.rec != null) t.rec.line("  screenshot failed, code " + errorCode);
                        main.post(() -> shot(t, null, true));
                    }
                });
            } catch (Exception e) {
                shot(t, null, true);
            }
        }, wait);
    }

    /** Find the held piece in a fresh look at the screen (on the worker thread). */
    private void lookAtHeld(Track t, int[] cur, int[] size) {
        float[] seen = null;
        boolean failed = cur == null || size[0] != t.w || size[1] != t.h;
        if (!failed) {
            trackPixels = cur;
            float[] exp = expected(t);
            seen = BlastVision.findHeld(t.ref, cur, t.w, t.h, t.g, t.board, t.slot, t.skipAbove,
                    t.move.piece.mask, exp[0], exp[1], t.color,
                    drag.measured || t.samples.size() >= 2 ? BlastVision.HELD_RADIUS : 6f);
            if (t.rec != null) {
                t.frames++;
                float fx = t.x, fy = t.y;
                t.rec.line(String.format(Locale.US, "  shot %d: finger %.0f,%.0f | expected piece centre row %.2f col %.2f | seen %s",
                        t.frames, fx, fy, exp[0], exp[1],
                        seen == null ? "NOTHING" : String.format(Locale.US, "row %.2f col %.2f (patch %.1f cells)", seen[0], seen[1], seen[2])));
                t.rec.frame(String.format(Locale.US, "m%02d_%d.jpg", t.rec.move(), t.frames), cur, t.w, t.h, t.g, t.move,
                        exp[0], exp[1], seen == null ? Float.NaN : seen[0], seen == null ? Float.NaN : seen[1], fx, fy);
            }
        }
        int[] ghost = null;
        if (!failed && !t.measuring) {
            try {
                ghost = new BlastVision(cur, t.w, t.h).findGhost(t.g, t.board, t.move.piece.mask, t.color, t.empty);
            } catch (Exception ignored) {
            }
            if (t.rec != null)
                t.rec.line("  ghost: " + (ghost == null ? "none" : "row " + ghost[0] + " col " + ghost[1]) + " (target row " + t.move.row + " col " + t.move.col + ")");
        }
        float[] s2 = seen;
        int[] g2 = ghost;
        main.post(() -> {
            t.ghost = g2;
            shot(t, s2, failed);
        });
    }

    /**
     * Where the held piece's centre of mass should be on screen right now, in board cells: from the
     * measured drag, or while measuring, from the looks so far (or the usual lift, moving 1:1).
     */
    private float[] expected(Track t) {
        BlastVision.Grid g = t.g;
        BlastDragModel m = drag;
        if (!m.measured && t.samples.size() >= 2) {
            BlastDragModel trial = new BlastDragModel();
            // two looks: k from how far the piece moved for how far the finger moved, where it moved
            BlastDragModel.Sample a = t.samples.get(0), b = t.samples.get(t.samples.size() - 1);
            if (Math.abs(b.fy - a.fy) > 40) trial.ky = Math.max(BlastDragModel.K_MIN, Math.min(BlastDragModel.K_MAX, (b.py - a.py) / (b.fy - a.fy)));
            if (Math.abs(b.fx - a.fx) > 40) trial.kx = Math.max(BlastDragModel.K_MIN, Math.min(BlastDragModel.K_MAX, (b.px - a.px) / (b.fx - a.fx)));
            trial.liftX = (a.px - t.p0x - trial.kx * (a.fx - t.f0x)) / g.cell;
            trial.liftY = (a.py - t.p0y - trial.ky * (a.fy - t.f0y)) / g.cell;
            m = trial;
        } else if (!m.measured && t.samples.size() == 1) {
            BlastDragModel.Sample a = t.samples.get(0);
            BlastDragModel trial = new BlastDragModel();
            trial.liftX = (a.px - t.p0x - (a.fx - t.f0x)) / g.cell;
            trial.liftY = (a.py - t.p0y - (a.fy - t.f0y)) / g.cell;
            m = trial;
        } else if (!m.measured) {
            // nothing seen yet: the usual lift above the finger
            BlastEngine.Piece p = t.move.piece;
            float fingerRow = (t.y - g.y0) / g.cell, fingerCol = (t.x - g.x0) / g.cell;
            return new float[]{fingerRow - BlastDrag.liftRows(t.move) - p.h / 2f + t.massRow, fingerCol - p.w / 2f + t.massCol};
        }
        float[] px = m.pieceFor(t.x, t.y, t.f0x, t.f0y, t.p0x, t.p0y, g.cell);
        return new float[]{(px[1] - g.y0) / g.cell, (px[0] - g.x0) / g.cell};
    }

    private void shot(Track t, float[] seen, boolean failed) {
        t.shotWaiting = false;
        t.shotReady = true;
        t.shotFailed = failed;
        t.seen = seen;
    }

    /** Look at where the piece is and move it closer, or let go. */
    private void decide(Track t) {
        t.shotReady = false;
        if (t.gen != generation || mode == Mode.OFF) {
            letGo(t, false);
            return;
        }
        if (t.shotFailed) {
            hold(t);
            return;
        }
        float cell = t.g.cell;
        if (!t.measuring && t.ghost != null) {
            ghostStep(t, cell);
            return;
        }
        if (t.seen == null) {
            // can't see it (not picked up yet, or the screen was mid-animation): look again
            if (++t.missing >= 3) {
                letGo(t, false);
                return;
            }
            hold(t);
            return;
        }
        t.missing = 0;
        BlastDragModel.Sample look = new BlastDragModel.Sample(t.x, t.y, t.g.cx(t.seen[1]), t.g.cy(t.seen[0]));
        if (t.measuring) {
            // measuring: note where the piece was for this test spot, then the next one
            t.samples.add(look);
            if (t.rec != null)
                t.rec.line(String.format(Locale.US, "  test spot %d: finger %.0f,%.0f -> piece %.0f,%.0f", t.spot + 1, look.fx, look.fy, look.px, look.py));
            if (++t.spot < TEST_SPOTS.length) {
                hud.status(null, "Move " + (moves + 1) + " · measuring how the game drags (" + (t.spot + 1) + "/" + TEST_SPOTS.length + ")");
                float[] f = testSpot(t, t.spot);
                moveTo(t, f[0], f[1], 120, true, ok -> {
                    if (ok) hold(t);
                    else cancelled(t);
                });
                return;
            }
            boolean ok = drag.fit(t.samples, t.f0x, t.f0y, t.p0x, t.p0y, cell);
            if (t.rec != null) t.rec.line("  measured: " + (ok ? drag.toString() : "NOT believable, trying again next move"));
            if (!ok) {
                letGo(t, false);
                return;
            }
            Prefs.setBlastDrag(svc, drag.save());
            t.measuring = false;
            float[] f = drag.fingerFor(t.g.cx(t.targetCol), t.g.cy(t.targetRow), t.f0x, t.f0y, t.p0x, t.p0y, cell);
            hud.status(null, "Move " + (moves + 1) + " · placing");
            moveTo(t, f[0], f[1], 120, true, done -> {
                if (done) hold(t);
                else cancelled(t);
            });
            return;
        }
        // placing: how far is the held piece from its spot?
        float er = t.seen[0] - t.targetRow, ec = t.seen[1] - t.targetCol;
        if (t.lastAim != null) drag.refineK(t.lastAim, look);
        drag.refine(look.fx, look.fy, look.px, look.py, t.f0x, t.f0y, t.p0x, t.p0y, cell);
        t.lastAim = look;
        t.steps++;
        if (t.rec != null)
            t.rec.line(String.format(Locale.US, "  -> off by %.2f rows, %.2f cols | drag now: %s", er, ec, drag));
        // no ghost seen: with the live feed, look a couple more times for it before going by the held piece alone
        boolean waitForGhost = feed() != null && t.steps < 3;
        if (Math.abs(er) < ALIGNED && Math.abs(ec) < ALIGNED && !waitForGhost) {
            Prefs.setBlastDrag(svc, drag.save());
            // only a clearly-right first look counts towards trusting drags without checking
            if (t.steps == 1 && pending != null && Math.abs(er) < 0.3f && Math.abs(ec) < 0.3f) pending.firstLook = true;
            letGo(t, true);
            return;
        }
        if (t.steps >= MAX_STEPS) {
            letGo(t, Math.abs(er) < 0.5f && Math.abs(ec) < 0.5f);
            return;
        }
        hud.status(null, "Move " + (moves + 1) + " · lining it up (" + t.steps + ")");
        // move the finger by what moves the piece that far (the game moves it k times the finger)
        float[] d = drag.fingerMove(-ec * cell, -er * cell);
        moveTo(t, t.x + d[0], t.y + d[1], 80, true, ok -> {
            if (ok) hold(t);
            else cancelled(t);
        });
    }

    /**
     * The game's ghost shows exactly which cells the piece lands on if you let go now: on the
     * target, let go; otherwise slide by exactly the cells it's off (the game moves the piece k
     * times the finger) and look again.
     */
    private void ghostStep(Track t, float cell) {
        t.missing = 0;
        int dr = t.move.row - t.ghost[0], dc = t.move.col - t.ghost[1];
        if (t.seen != null) {
            // keep the drag model in step from where the held piece really is
            drag.refine(t.x, t.y, t.g.cx(t.seen[1]), t.g.cy(t.seen[0]), t.f0x, t.f0y, t.p0x, t.p0y, cell);
        }
        if (dr == 0 && dc == 0) {
            if (t.rec != null) t.rec.line("  ghost on target -> let go");
            Prefs.setBlastDrag(svc, drag.save());
            if (t.steps == 0 && pending != null) pending.firstLook = true;
            letGo(t, true);
            return;
        }
        if (++t.steps >= MAX_STEPS) {
            letGo(t, false);
            return;
        }
        hud.status(null, "Move " + (moves + 1 + chainDone) + " · lining it up");
        float[] d = drag.fingerMove(dc * cell, dr * cell);
        t.ghost = null;
        moveTo(t, t.x + d[0], t.y + d[1], 60, true, ok -> {
            if (ok) hold(t);
            else cancelled(t);
        });
    }

    /**
     * Lift the finger. On target: let go right there. Otherwise: slide down to the bottom of the screen first, so the piece goes back to the
     * tray instead of landing somewhere wrong.
     */
    private void letGo(Track t, boolean onTarget) {
        int gen = t.gen;
        int settle = speed()[2];
        if (t.rec != null) {
            t.rec.line(onTarget ? String.format(Locale.US, "  LET GO on target at finger %.0f,%.0f", t.x, t.y)
                    : "  PUT BACK (" + (t.missing >= 3 ? "couldn't see the piece" : t.gen != generation ? "stopped" : "couldn't line it up") + ")");
            lastRec = t.rec;
        }
        if (onTarget) {
            moveTo(t, t.x, t.y, 60, false, ok -> {
                if (gen == generation) afterDrop(gen, ok, settle);
            });
            return;
        }
        chain = null;
        android.graphics.Rect screen = wm.getMaximumWindowMetrics().getBounds();
        moveTo(t, t.slot.centerX(), screen.height() - 3, 220, false, ok -> {
            if (gen == generation) again(gen, settle);
        });
    }

    /** The phone cancelled the gesture (you touched the screen, a popup, ...): just look again. */
    private void cancelled(Track t) {
        if (t.rec != null) {
            t.rec.line("  gesture CANCELLED by the phone");
            t.rec.flush();
        }
        if (t.gen != generation) return;
        pending = null;
        chain = null;
        again(t.gen, speed()[2]);
    }

    // ------------------------------------------------------------------ the guide

    /**
     * Follow along while you place the pieces of the current plan one by one.
     *
     * @return true if this reading was handled (no new plan needed)
     */
    private boolean guide(int gen, BlastVision.Reading r) {
        if (guidePlan == null) return false;
        if (guideStep >= guidePlan.moves.size()) {
            // all placed: wait for the new pieces, then plan again
            if (r.board == guideBefore && r.pieceCount() == 0) {
                if (hint != null) hint.show(null, null);
                again(gen, 500);
                return true;
            }
            return false;
        }
        BlastEngine.Move m = guidePlan.moves.get(guideStep);
        boolean inTray = r.slots[m.slot] != null && r.slots[m.slot].piece.sameShape(m.piece);
        if (r.board == m.after && !inTray) {
            // placed where we said: on to the next one
            guideStep++;
            guideOdd = 0;
            showGuide(r);
            again(gen, 500);
            return true;
        }
        if (r.board == guideBefore && inTray) {
            // not placed yet: keep showing it (pieces may have moved a little)
            guideOdd = 0;
            showGuide(r);
            again(gen, 600);
            return true;
        }
        if (!inTray && ++guideOdd < 3) {
            // probably still in your finger: give it a moment
            again(gen, 600);
            return true;
        }
        // something else happened (placed elsewhere, new game, ...): plan again
        guideOdd = 0;
        return false;
    }

    /** Highlight the current step, or clear the highlight when this plan is done. */
    private void showGuide(BlastVision.Reading r) {
        guideBefore = r.board;
        hinted = r;
        int n = guidePlan.moves.size();
        if (guideStep >= n) {
            if (hint != null) hint.show(null, null);
            hud.status(null, guidePlan.complete ? "All placed · waiting for new pieces"
                    : "No room for the last piece · start a new game and I'll keep going");
            return;
        }
        BlastEngine.Move m = guidePlan.moves.get(guideStep);
        if (hint != null) hint.show(r, m);
        hud.status(null, "Piece " + (guideStep + 1) + " of " + n + " · drag the glowing piece to the green spot"
                + (m.cleared > 0 ? " · clears " + m.cleared + (m.cleared == 1 ? " line" : " lines") : ""));
    }

    /** Android allows one screenshot about every 333 ms. */
    private static final long SHOT_GAP = 340;

    /** The live screen feed, when it's running and useful (auto-play only: the guide's highlight would be in it). */
    private ScreenFeed feed() {
        return mode == Mode.AUTO ? ScreenFeed.get() : null;
    }

    /** Time to leave between looks at the screen. */
    private long gap() {
        return feed() != null ? 8 : SHOT_GAP; // the feed: about one 120 Hz frame
    }

    /** {hold before moving, move time, wait after dropping} in ms. */
    private int[] speed() {
        switch (Prefs.blastSpeed(svc)) {
            case 0:
                return new int[]{140, 450, 500};
            case 2:
                return new int[]{45, 120, 60};
            default:
                return new int[]{70, 180, 160};
        }
    }

    // ------------------------------------------------------------------ aiming

    /** Measure the game's drag, then place by it and check the held piece before letting go. */
    private static final boolean WATCH_DRAG = true;

    /**
     * Where to let go for a plain drag (phones that can't hold a finger down between steps): from the
     * measured drag if there is one, else the set number of rows below the middle of the target.
     */
    private float[] aim(BlastVision.Grid g, BlastEngine.Move m, BlastVision.Slot s) {
        float x = g.cx(m.col + m.piece.w / 2f);
        float y = g.cy(m.row + m.piece.h / 2f) + BlastDrag.liftRows(m) * g.cell;
        if (drag.measured && s != null) {
            float[] grab = grabPoint(s, m.piece), rest = restPoint(s, m.piece);
            float mr = 0, mc = 0;
            int n = 0;
            for (int r = 0; r < m.piece.h; r++)
                for (int c = 0; c < m.piece.w; c++)
                    if (m.piece.filled(r, c)) {
                        mr += r + 0.5f;
                        mc += c + 0.5f;
                        n++;
                    }
            float[] f = drag.fingerFor(g.cx(m.col + mc / n), g.cy(m.row + mr / n), grab[0], grab[1], rest[0], rest[1], g.cell);
            x = f[0];
            y = f[1];
        }
        android.graphics.Rect screen = wm.getMaximumWindowMetrics().getBounds();
        x = Math.max(2, Math.min(screen.width() - 3, x));
        y = Math.max(2, Math.min(screen.height() - 3, y));
        return new float[]{x, y};
    }

    /** After a drop: count the move if the board changed; stop if pieces keep not going in. */
    private void learn(Pending p, BlastVision.Reading r) {
        if (lastRec != null) {
            BlastRecorder rec = lastRec;
            lastRec = null;
            BlastEngine.Move m = p.move;
            long expected = BlastEngine.place(p.board, m.piece.mask << (m.row * 8 + m.col), null);
            rec.line("  result: " + (r.board == expected ? "LANDED RIGHT" : r.board == p.board ? "NOT PLACED" : "LANDED SOMEWHERE ELSE")
                    + "\n" + BlastEngine.boardString(r.board));
            if (pixels != null && pixels.length == shotW * shotH) {
                int[] px = pixels.clone();
                int w = shotW, h = shotH, n = rec.move();
                work.execute(() -> {
                    rec.frame(String.format(Locale.US, "m%02d_after.jpg", n), px, w, h, r.grid, m, Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN, Float.NaN);
                    rec.flush();
                });
            } else {
                work.execute(rec::flush);
            }
        }
        if (r.board != p.board) {
            if (r.board == p.move.after) {
                trusted = 0;
            } else {
                trusted = -1; // landed somewhere else: check the next first drag again
                gridBox = null; // and look for the board over the whole screen again
            }
            hit(p);
            return;
        }
        trusted = -1; // nothing changed: check the next first drag again
        // nothing changed: the piece went back to the tray
        if (++notPlaced >= 6) {
            stop(null);
            notifyStuck();
        } else {
            hud.status(null, "That one didn't go in · trying again");
        }
    }

    private void hit(Pending p) {
        moves += p.count;
        lines += p.cleared;
        notPlaced = 0;
    }

    private void notifyStuck() {
        BubbleService s = BubbleService.instance;
        if (s != null) s.blastMessage("Couldn't place the pieces", "Tap Block Blast → line up the board, then try again");
    }

    // ------------------------------------------------------------------ the finger

    interface Done {
        void run(boolean ok);
    }

    /**
     * Press on (x1, y1), hold a moment so the game picks the piece up, slide to (x2, y2), hold, let go.
     * Uses one continued stroke in three parts; falls back to a single stroke if the phone refuses.
     */
    private void drag(float x1, float y1, float x2, float y2, int holdMs, int moveMs, Done done) {
        if (singleStroke) {
            Path p = new Path();
            p.moveTo(x1, y1);
            p.lineTo(x1, y1 + 2);
            p.lineTo(x2, y2);
            dispatch(new GestureDescription.StrokeDescription(p, 0, holdMs + moveMs + 80), done);
            return;
        }
        Path a = new Path();
        a.moveTo(x1, y1);
        a.lineTo(x1, y1 + 2);
        GestureDescription.StrokeDescription s1 = new GestureDescription.StrokeDescription(a, 0, holdMs, true);
        dispatch(s1, ok1 -> {
            if (!ok1) {
                singleStroke = true;
                done.run(false);
                return;
            }
            Path b = new Path();
            b.moveTo(x1, y1 + 2);
            b.lineTo(x2, y2);
            GestureDescription.StrokeDescription s2 = s1.continueStroke(b, 0, moveMs, true);
            dispatch(s2, ok2 -> {
                if (!ok2) {
                    singleStroke = true;
                    done.run(false);
                    return;
                }
                Path c = new Path();
                c.moveTo(x2, y2);
                c.lineTo(x2 + 1, y2);
                dispatch(s2.continueStroke(c, 0, 90, false), done);
            });
        });
    }

    private void dispatch(GestureDescription.StrokeDescription s, Done done) {
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        boolean sent = svc.dispatchGesture(g, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gd) {
                done.run(true);
            }

            @Override
            public void onCancelled(GestureDescription gd) {
                done.run(false);
            }
        }, main);
        if (!sent) done.run(false);
    }

    // ------------------------------------------------------------------ hint layer

    private void addHint() {
        if (hint != null) return;
        hint = new BlastHintView(svc);
        WindowManager.LayoutParams p = fullScreen(false);
        try {
            wm.addView(hint, p);
        } catch (Exception e) {
            hint = null;
        }
    }

    private void removeHint() {
        if (hint == null) return;
        try {
            wm.removeView(hint);
        } catch (Exception ignored) {
        }
        hint = null;
    }

    private static WindowManager.LayoutParams fullScreen(boolean touchable) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        if (!touchable) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        p.setFitInsetsTypes(0);
        return p;
    }

    // ------------------------------------------------------------------ line up the board

    /** Freeze the screen and let the user line the frame up with the board. */
    void openSetup() {
        if (setup != null) return;
        generation++; // pause the loop while the setup is open
        hud.hideNow();
        if (hint != null) hint.setVisibility(View.INVISIBLE);
        BubbleService s = BubbleService.instance;
        if (s != null) s.setBubbleHidden(true);
        main.postDelayed(() -> svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.getMainExecutor(),
                new AccessibilityService.TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(AccessibilityService.ScreenshotResult result) {
                        HardwareBuffer hb = result.getHardwareBuffer();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        Bitmap soft = hw == null ? null : hw.copy(Bitmap.Config.ARGB_8888, false);
                        hb.close();
                        if (soft == null) {
                            setupFinished();
                            return;
                        }
                        showSetup(soft);
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        setupFinished();
                    }
                }), 250);
    }

    private void showSetup(Bitmap shot) {
        int w = shot.getWidth(), h = shot.getHeight();
        int[] start = Prefs.blastBox(svc, w, h);
        if (start == null) {
            int[] px = new int[w * h];
            shot.getPixels(px, 0, w, 0, 0, w, h);
            BlastVision.Grid g = new BlastVision(px, w, h).findBoard();
            if (g != null) start = new int[]{Math.round(g.x0), Math.round(g.y0), Math.round(g.right()), Math.round(g.bottom())};
        }
        setupShot = shot;
        setup = new BlastSetupView(svc, shot, start, new BlastSetupView.Listener() {
            @Override
            public void done(int[] box) {
                if (box != null) {
                    Prefs.setBlastBox(svc, w, h, box);
                }
                removeSetup(box);
            }

            @Override
            public void reset() {
                Prefs.resetBlast(svc);
                trayScale = 0;
                scaleSure = false;
                removeSetup(null);
            }
        });
        try {
            wm.addView(setup, fullScreen(true));
        } catch (Exception e) {
            setup = null;
            setupFinished();
        }
    }

    private void removeSetup(int[] box) {
        if (setup != null) {
            try {
                wm.removeView(setup);
            } catch (Exception ignored) {
            }
            setup = null;
        }
        if (setupShot != null) {
            setupShot.recycle();
            setupShot = null;
        }
        setupFinished();
    }

    private void setupFinished() {
        if (mode != Mode.OFF) {
            generation++;
            forget();
            hinted = null;
            pending = null;
            hud.showPlaying(mode == Mode.AUTO, hudActions);
            hud.status(null, "Looking at the board");
            if (hint != null) hint.setVisibility(View.VISIBLE);
            again(generation, 300);
        } else {
            BubbleService s = BubbleService.instance;
            if (s != null) s.setBubbleHidden(false);
        }
    }
}
