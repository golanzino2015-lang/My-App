package com.mybrain.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.mybrain.engine.Bench;
import com.mybrain.engine.Controls;
import com.mybrain.engine.Exporter;
import com.mybrain.engine.Fmt;
import com.mybrain.engine.Library;
import com.mybrain.engine.Listener;
import com.mybrain.engine.Teach;
import com.mybrain.engine.TextStage;
import com.mybrain.engine.TrainJob;
import com.mybrain.engine.TrainStatus;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Runs training, teaching and the speed test in the background with a notification, so the
 * work goes on when the screen is off or you switch apps. The screens only read the Job and set
 * flags in its Controls; nothing else touches the brain while it trains.
 */
public class TrainService extends Service {
    public static final String KIND_TRAIN = "train", KIND_TEACH = "teach", KIND_BENCH = "bench";
    static final String ACTION_STOP = "com.mybrain.app.STOP", ACTION_PAUSE = "com.mybrain.app.PAUSE", ACTION_SAVE = "com.mybrain.app.SAVE";
    private static final String CHANNEL = "training";
    private static final int NOTE_ID = 1;

    /** The one job that can run at a time, shared with the screens. */
    public static final class Job {
        public final String kind, title;
        public final Controls controls = new Controls();
        public final List<String> lines = new ArrayList<>();
        public volatile TrainStatus status;
        public volatile boolean running = true;
        public volatile String resultName, error;
        Job(String kind, String title) { this.kind = kind; this.title = title; }

        public synchronized List<String> linesCopy() { return new ArrayList<>(lines); }

        synchronized void add(String s) {
            lines.add(s);
            if (lines.size() > 400) lines.subList(0, lines.size() - 400).clear();
        }
    }

    public static volatile Job job;
    private static final List<Runnable> observers = new CopyOnWriteArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static long lastPost;
    private static boolean postQueued;

    public static void observe(Runnable r) { observers.add(r); }

    public static void unobserve(Runnable r) { observers.remove(r); }

    /** Tells the screens to refresh, at most 4 times per second. */
    static synchronized void changed(boolean now) {
        if (postQueued) return;
        long wait = Math.max(0, 250 - (System.currentTimeMillis() - lastPost));
        if (now) wait = 0;
        postQueued = true;
        main.postDelayed(() -> {
            synchronized (TrainService.class) { postQueued = false; lastPost = System.currentTimeMillis(); }
            for (Runnable r : observers) r.run();
        }, wait);
    }

    public static boolean busy() { Job j = job; return j != null && j.running; }

    /** Starts a job. Returns false if one is already running. */
    public static boolean start(Context c, Intent extras) {
        if (busy()) return false;
        Intent i = new Intent(c, TrainService.class);
        i.putExtras(extras);
        String kind = extras.getStringExtra("kind");
        job = new Job(kind, KIND_TEACH.equals(kind) ? "Teaching" : KIND_BENCH.equals(kind) ? "Speed test" : "Training");
        c.startForegroundService(i);
        changed(true);
        return true;
    }

    private PowerManager.WakeLock wake;
    private Thread worker;
    private long lastNote;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Job j = job;
        String action = intent == null ? null : intent.getAction();
        if (action != null) {
            if (j != null && j.running) {
                if (ACTION_STOP.equals(action)) j.controls.requestStop();
                if (ACTION_PAUSE.equals(action)) j.controls.pause = !j.controls.pause;
                if (ACTION_SAVE.equals(action)) j.controls.saveNow = true;
                changed(true);
            }
            return START_NOT_STICKY;
        }
        if (intent == null || j == null || worker != null) {
            // Restarted by the system with nothing to do.
            if (worker == null) stopSelf();
            return START_NOT_STICKY;
        }
        createChannel();
        Notification n = note(j, j.title + " is starting");
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTE_ID, n);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyBrain:training");
        wake.acquire(48L * 3600 * 1000);
        final Intent in = new Intent(intent);
        worker = new Thread(() -> work(j, in), "mybrain-train");
        worker.setPriority(Thread.NORM_PRIORITY);
        worker.start();
        return START_NOT_STICKY;
    }

    private void work(Job j, Intent in) {
        Library lib = App.get().lib();
        Listener say = new Listener() {
            @Override public void line(String text) { j.add(text); changed(false); }
            @Override public void status(TrainStatus s) {
                j.status = s;
                changed(false);
                long now = System.currentTimeMillis();
                if (now - lastNote > 5000) {
                    lastNote = now;
                    String t = s.totalSteps > 0
                            ? String.format(Locale.US, "%s: %d%%  step %,d / %,d%s", s.name, s.step * 100 / Math.max(1, s.totalSteps), s.step, s.totalSteps,
                            s.paused ? "  (paused)" : s.secondsLeft >= 0 ? "  about " + Fmt.clock(s.secondsLeft) + " left" : "")
                            : s.phase;
                    notifyText(j, t);
                }
            }
        };
        try {
            if (KIND_TRAIN.equals(j.kind)) {
                TrainJob.Options o = new TrainJob.Options();
                o.size = in.getStringExtra("size") == null ? "auto" : in.getStringExtra("size");
                o.words = in.getLongExtra("words", o.words);
                o.hours = in.getDoubleExtra("hours", 0);
                o.name = in.getStringExtra("name");
                o.startNew = in.getBooleanExtra("new", false);
                TrainJob t = new TrainJob(lib, j.controls, say);
                t.ownFiles = ownFiles();
                j.resultName = t.run(o);
            } else if (KIND_TEACH.equals(j.kind)) {
                String fileName = in.getStringExtra("file_name");
                byte[] raw = Files.readAll(new File(in.getStringExtra("file_path")));
                j.resultName = Teach.run(lib, in.getStringExtra("base"), fileName, raw, j.controls, say);
            } else {
                bench(lib, j, say);
            }
        } catch (Throwable e) {
            if (e instanceof com.mybrain.engine.Tokenizer.StopRequested) {
                say.line("Stopped.");
            } else {
                j.error = Ui.explain(e);
                say.line(j.error);
            }
        } finally {
            j.running = false;
            changed(true);
            main.post(() -> {
                if (wake != null && wake.isHeld()) wake.release();
                stopForeground(true);
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                nm.notify(2, doneNote(j));
                stopSelf();
            });
        }
    }

    private void bench(Library lib, Job j, Listener say) {
        com.mybrain.engine.Par.setThreads(lib.settings.getInt("threads") > 0 ? lib.settings.getInt("threads") : Runtime.getRuntime().availableProcessors());
        say.line("Measuring real training speed on this phone (about 30 seconds per size).");
        for (String size : TrainJob.TRAIN_SIZES) {
            j.controls.checkStop();
            say.line("Measuring " + size + " ...");
            Bench.Result r = Bench.measure(size, 25, j.controls);
            say.line(Bench.line(r, 5_000_000L, 1.3));
        }
        say.line("Times are for 5M words (the phone's default) with about 1.3 tokens per word: an estimate.");
    }

    /** Your own text files, copied into the app's data folder. */
    private static List<TextStage.OwnFile> ownFiles() {
        List<TextStage.OwnFile> out = new ArrayList<>();
        File[] kids = App.get().dataDir().listFiles();
        if (kids == null) return out;
        java.util.Arrays.sort(kids);
        for (final File f : kids) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!(n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".jsonl"))) continue;
            out.add(new TextStage.OwnFile() {
                @Override public String name() { return f.getName(); }
                @Override public byte[] read() throws IOException { return Files.readAll(f); }
            });
        }
        return out;
    }

    private void createChannel() {
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Training", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shows training progress");
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
    }

    private PendingIntent action(String a, int code) {
        Intent i = new Intent(this, TrainService.class).setAction(a);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent openScreen() {
        Intent i = new Intent(this, TrainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification.Builder builder() {
        return new Notification.Builder(this, CHANNEL);
    }

    private Notification note(Job j, String text) {
        Notification.Builder b = builder().setSmallIcon(R.drawable.ic_notify).setContentTitle("MyBrain: " + j.title)
                .setContentText(text).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openScreen());
        b.addAction(new Notification.Action.Builder(null, "Stop and save", action(ACTION_STOP, 1)).build());
        if (!KIND_BENCH.equals(j.kind)) {
            b.addAction(new Notification.Action.Builder(null, j.controls.pause ? "Continue" : "Pause", action(ACTION_PAUSE, 2)).build());
            b.addAction(new Notification.Action.Builder(null, "Save now", action(ACTION_SAVE, 3)).build());
        }
        return b.build();
    }

    private void notifyText(Job j, String text) {
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTE_ID, note(j, text));
    }

    private Notification doneNote(Job j) {
        String text = j.error != null ? j.error : j.resultName != null ? "Finished: " + j.resultName : j.title + " ended.";
        return builder().setSmallIcon(R.drawable.ic_notify).setContentTitle("MyBrain: " + j.title + " ended")
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true).setContentIntent(openScreen()).build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiping the app away keeps training in the notification.
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        Job j = job;
        if (j != null && j.running) j.controls.requestStop();   // the system is closing us: stop and save
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    /** Small file helper without java.nio.file (not on old Android). */
    static final class Files {
        static byte[] readAll(File f) throws IOException {
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) Math.min(f.length(), Integer.MAX_VALUE - 8));
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toByteArray();
            }
        }
    }
}
