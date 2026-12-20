package com.mybrain.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.mybrain.engine.BrainZip;
import com.mybrain.engine.Exporter;
import com.mybrain.engine.Fmt;
import com.mybrain.engine.Library;
import com.mybrain.engine.Talk;

import java.io.File;
import java.util.List;
import java.util.Locale;

/** The menu: what this phone has, which brain is loaded, and buttons for everything. */
public class MainActivity extends Activity {
    private static boolean recovered;
    private TextView info, notes;
    private final Runnable refresh = this::show;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = Ui.page(this, "MYBRAIN");
        LinearLayout card = Ui.card(this);
        info = Ui.mono(this, "");
        card.addView(info);
        col.addView(card);
        notes = Ui.dim(this, "");
        notes.setPadding(0, 0, 0, Ui.dp(this, 8));
        col.addView(notes);

        col.addView(Ui.button(this, "Train a brain", true, v -> open(TrainActivity.class)));
        col.addView(Ui.buttonRow(this,
                Ui.button(this, "Chat", false, v -> openChat(false)),
                Ui.button(this, "Write", false, v -> openChat(true))));
        col.addView(Ui.buttonRow(this,
                Ui.button(this, "Teach", false, v -> open(TeachActivity.class)),
                Ui.button(this, "My brains", false, v -> open(BrainsActivity.class))));
        col.addView(Ui.buttonRow(this,
                Ui.button(this, "Settings", false, v -> open(SettingsActivity.class)),
                Ui.button(this, "Help", false, v -> open(HelpActivity.class))));
        col.addView(Ui.dim(this, "Your brain starts random and learns only from text on this phone. No AI service is used."));

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        startup();
    }

    /** Loads the last brain and finishes brain files that a closed app left unfinished. */
    private void startup() {
        if (recovered) return;
        recovered = true;
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Library lib = App.get().lib();
            StringBuilder said = new StringBuilder();
            if (!TrainService.busy()) {
                try {
                    Exporter.recover(lib, t -> said.append(t).append('\n'));
                } catch (Throwable e) {
                    said.append(Ui.explain(e)).append('\n');
                }
            }
            if (App.loaded == null) {
                Object last = lib.settings.state().get("loaded");
                if (last instanceof String && lib.zipFile((String) last).exists()) {
                    try {
                        App.loaded = new Talk((String) last, BrainZip.read(lib.zipFile((String) last)));
                    } catch (Throwable e) {
                        said.append("The last brain (").append(last).append(") could not be opened: ").append(Ui.explain(e)).append('\n');
                    }
                }
            }
            h.post(() -> { notes.setText(said.toString().trim()); show(); });
        }, "mybrain-start").start();
    }

    private void open(Class<?> c) { startActivity(new Intent(this, c)); }

    private void openChat(boolean write) {
        if (App.loaded == null) {
            Ui.message(this, "No brain loaded", App.get().lib().brainList().isEmpty()
                    ? "You have no brain yet. Tap \"Train a brain\" first."
                    : "Open \"My brains\" and tap a brain to load it.");
            return;
        }
        startActivity(new Intent(this, ChatActivity.class).putExtra("write", write));
    }

    @Override
    protected void onResume() {
        super.onResume();
        TrainService.observe(refresh);
        show();
    }

    @Override
    protected void onPause() {
        TrainService.unobserve(refresh);
        super.onPause();
    }

    private void show() {
        Library lib = App.get().lib();
        StringBuilder s = new StringBuilder();
        Runtime rt = Runtime.getRuntime();
        StatFs fs = new StatFs(getFilesDir().getPath());
        s.append(String.format(Locale.US, "Phone:   %d cores, %s memory for MyBrain%n", rt.availableProcessors(), Fmt.bytes(rt.maxMemory())));
        s.append(String.format(Locale.US, "Storage: %s free%n", Fmt.bytes(fs.getAvailableBytes())));
        Talk t = App.loaded;
        s.append("Loaded brain: ").append(t == null ? "none" : String.format(Locale.US, "%s, %,d parameters", t.name, t.brain.model.cfg.parameters())).append('\n');
        List<String> un = lib.unfinished();
        s.append("Unfinished training: ").append(un.isEmpty() ? "none" : un.get(0) + ", " + lib.percentDone(un.get(0)) + "%");
        TrainService.Job j = TrainService.job;
        if (j != null && j.running) s.append("\n\n").append(j.title).append(" is running. Tap \"Train a brain\" to watch it.");
        info.setText(s.toString());
    }

    static void remember(String name) {
        Library lib = App.get().lib();
        try {
            lib.settings.state().put("loaded", name);
            lib.settings.save();
        } catch (Exception ignored) {
            // only a convenience
        }
    }

    static File zip(String name) { return App.get().lib().zipFile(name); }
}
