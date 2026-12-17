package com.questionbubble.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.WindowManager;

import java.nio.ByteBuffer;

/**
 * A live copy of the screen through Android's screen capture (what screen recorders use).
 * Accessibility screenshots are limited to about 3 a second; this gives a fresh frame whenever
 * something on the screen changes, so the bot can read the board and the pieces right away.
 *
 * Starting it needs your OK in Android's "start recording?" dialog ({@link Ask}), and a
 * foreground service ({@link Feed}) while it runs. If you say no, the bot uses screenshots.
 */
final class ScreenFeed {

    private static volatile ScreenFeed active;
    /** You said no this time: don't ask again until the bot is turned on again. */
    static volatile boolean declined;
    private static volatile boolean asking;

    private final MediaProjection projection;
    private final VirtualDisplay display;
    private final ImageReader reader;
    private final HandlerThread thread;
    private final Object lock = new Object();
    private final int w, h;
    private Image held;          // the newest frame, kept until a newer one comes
    private long heldAt;         // when it came (uptime ms)
    private Bitmap convert;      // reused to turn frames into pixels

    private ScreenFeed(MediaProjection mp, int w, int h, int dpi) {
        this.projection = mp;
        this.w = w;
        this.h = h;
        thread = new HandlerThread("blast-feed");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        mp.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                release();
            }
        }, handler);
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(r -> {
            Image img;
            try {
                img = r.acquireLatestImage();
            } catch (Exception e) {
                return;
            }
            if (img == null) return;
            synchronized (lock) {
                if (held != null) held.close();
                held = img;
                heldAt = SystemClock.uptimeMillis();
            }
        }, handler);
        display = mp.createVirtualDisplay("BlastBot", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);
    }

    /** The running feed, or null (not started, or Android stopped it, for example when the screen locked). */
    static ScreenFeed get() {
        return active;
    }

    /** When the newest frame came (uptime ms), or 0. */
    long frameTime() {
        synchronized (lock) {
            return held == null ? 0 : heldAt;
        }
    }

    /**
     * The newest frame as ARGB pixels (reusing buf when it fits); size gets {w, h}. Null if there
     * is no frame yet. The screen only sends frames when something changes, so a still screen
     * keeps giving its last frame, which is still what's on it.
     */
    int[] frame(int[] buf, int[] size) {
        synchronized (lock) {
            if (held == null) return null;
            try {
                Image.Plane plane = held.getPlanes()[0];
                ByteBuffer bytes = plane.getBuffer();
                int stride = plane.getRowStride() / plane.getPixelStride();
                if (convert == null || convert.getWidth() != stride || convert.getHeight() != h)
                    convert = Bitmap.createBitmap(stride, h, Bitmap.Config.ARGB_8888);
                bytes.rewind();
                convert.copyPixelsFromBuffer(bytes); // RGBA bytes: the same layout as ARGB_8888
                if (buf == null || buf.length != w * h) buf = new int[w * h];
                convert.getPixels(buf, 0, w, 0, 0, w, h);
                size[0] = w;
                size[1] = h;
                return buf;
            } catch (Exception e) {
                return null;
            }
        }
    }

    void release() {
        if (active == this) active = null;
        try {
            display.release();
        } catch (Exception ignored) {
        }
        synchronized (lock) {
            if (held != null) held.close();
            held = null;
        }
        try {
            reader.close();
        } catch (Exception ignored) {
        }
        try {
            projection.stop();
        } catch (Exception ignored) {
        }
        thread.quitSafely();
    }

    /** Ask for screen capture, unless it's running, being asked for, or you said no. */
    static void request(Context c) {
        if (active != null || asking || declined) return;
        asking = true;
        Intent i = new Intent(c, Ask.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            c.startActivity(i);
        } catch (Exception e) {
            asking = false;
        }
    }

    static void stopAll(Context c) {
        ScreenFeed f = active;
        if (f != null) f.release();
        c.stopService(new Intent(c, Feed.class));
    }

    /** Shows Android's "start recording?" dialog and hands the answer to {@link Feed}. */
    public static final class Ask extends Activity {
        @Override
        protected void onCreate(Bundle state) {
            super.onCreate(state);
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            Intent ask = Build.VERSION.SDK_INT >= 34
                    ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) // the whole screen
                    : mpm.createScreenCaptureIntent();
            try {
                startActivityForResult(ask, 1);
            } catch (Exception e) {
                asking = false;
                declined = true;
                finish();
            }
        }

        @Override
        protected void onActivityResult(int request, int result, Intent data) {
            super.onActivityResult(request, result, data);
            if (result == RESULT_OK && data != null) {
                Intent s = new Intent(this, Feed.class).putExtra("code", result).putExtra("data", data);
                try {
                    startForegroundService(s);
                } catch (Exception e) {
                    asking = false;
                    declined = true;
                }
            } else {
                asking = false;
                declined = true;
            }
            finish();
            overridePendingTransition(0, 0);
        }
    }

    /** The foreground service Android requires while the screen is being captured. */
    public static final class Feed extends Service {
        private static final String CHANNEL = "screen_feed";

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Reading the game", NotificationManager.IMPORTANCE_LOW));
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("Blast Bot is reading the screen")
                    .setContentText("Used to see the board and pieces quickly. Stops when you turn the bot off.")
                    .setOngoing(true)
                    .build();
            try {
                startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } catch (Exception e) {
                asking = false;
                declined = true;
                stopSelf();
                return START_NOT_STICKY;
            }
            int code = intent == null ? 0 : intent.getIntExtra("code", 0);
            Intent data = intent == null ? null : intent.getParcelableExtra("data");
            try {
                MediaProjection mp = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
                if (mp == null) throw new IllegalStateException("no projection");
                Rect b = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
                int dpi = getResources().getDisplayMetrics().densityDpi;
                if (active != null) active.release();
                active = new ScreenFeed(mp, b.width(), b.height(), dpi);
            } catch (Exception e) {
                declined = true;
                stopSelf();
            }
            asking = false;
            return START_NOT_STICKY;
        }

        @Override
        public void onDestroy() {
            ScreenFeed f = active;
            if (f != null) f.release();
            super.onDestroy();
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }
}
