package com.mybrain.app;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import com.mybrain.engine.Fmt;
import com.mybrain.engine.Library;
import com.mybrain.engine.TrainStatus;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

/** Start a training, and the live screen of whatever job runs (training, teaching, speed test). */
public class TrainActivity extends Activity {
    private static final int PICK_TEXT = 7;
    private LinearLayout form, live;
    private TextView panel, log, filesText, sample;
    private Button stopB, pauseB, saveB, sampleB, doneB;
    private Spinner size;
    private EditText words, hours, name;
    private CheckBox fresh;
    private final Runnable refresh = this::show;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = Ui.page(this, "Train");
        form = Ui.column(this);
        live = Ui.column(this);
        col.addView(form);
        col.addView(live);
        buildForm();
        buildLive();
    }

    private void buildForm() {
        Library lib = App.get().lib();
        List<String> un = lib.unfinished();
        String unTrain = null;
        for (String n : un) {
            Object k = lib.runInfo(n).get("kind");
            if (!"teach".equals(k)) { unTrain = n; break; }
        }
        if (unTrain != null) {
            LinearLayout c = Ui.card(this);
            c.addView(Ui.body(this, "Unfinished training: " + unTrain + ", " + lib.percentDone(unTrain) + "%"));
            c.addView(Ui.dim(this, "Continue goes on exactly where it stopped."));
            final String n = unTrain;
            c.addView(Ui.button(this, "Continue " + n, true, v -> startTrain(false, n)));
            form.addView(c);
        }
        LinearLayout c = Ui.card(this);
        c.addView(Ui.heading(this, unTrain != null ? "Or start a new brain" : "New brain"));
        c.addView(Ui.dim(this, "Size (auto picks what fits this phone and your amount of text)"));
        size = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"auto", "tiny (about 1.4M parameters)", "small (about 11M parameters)"});
        size.setAdapter(ad);
        size.setPopupBackgroundDrawable(Ui.rounded(Ui.CARD, Ui.dp(this, 8)));
        c.addView(size);
        c.addView(Ui.dim(this, "Words of text to learn from (like 2m, 5m, 500k)"));
        words = Ui.input(this, "5m", "5m", false);
        c.addView(words);
        c.addView(Ui.dim(this, "Stop after this many hours (empty = no limit)"));
        hours = Ui.input(this, "no limit", "", true);
        c.addView(hours);
        c.addView(Ui.dim(this, "Name (empty = automatic)"));
        name = Ui.input(this, "for example bob", "", false);
        c.addView(name);
        fresh = new CheckBox(this);
        fresh.setText("Start new even if a training is unfinished");
        fresh.setTextColor(Ui.TEXT);
        fresh.setChecked(unTrain != null);
        fresh.setVisibility(unTrain != null ? View.VISIBLE : View.GONE);
        c.addView(fresh);
        c.addView(Ui.button(this, "Start training", true, v -> startTrain(true, null)));
        form.addView(c);

        LinearLayout f = Ui.card(this);
        f.addView(Ui.heading(this, "Your own text (optional)"));
        f.addView(Ui.dim(this, "Add .txt, .md or .jsonl files. They are used first; the rest is downloaded "
                + "(TinyStories, simple stories, about 1 GB of text read only as far as needed)."));
        filesText = Ui.body(this, "");
        f.addView(filesText);
        f.addView(Ui.buttonRow(this,
                Ui.button(this, "Add files", false, v -> pick()),
                Ui.button(this, "Remove all", false, v -> { clearFiles(); showFiles(); })));
        form.addView(f);
        showFiles();
    }

    private void buildLive() {
        LinearLayout c = Ui.card(this);
        panel = Ui.mono(this, "");
        c.addView(panel);
        sample = Ui.text(this, "", 14, Ui.DIM);
        sample.setPadding(0, Ui.dp(this, 6), 0, 0);
        c.addView(sample);
        live.addView(c);
        stopB = Ui.button(this, "Stop and save", true, v -> stop());
        pauseB = Ui.button(this, "Pause", false, v -> { TrainService.Job j = TrainService.job; if (j != null) j.controls.pause = !j.controls.pause; show(); });
        saveB = Ui.button(this, "Save now", false, v -> { TrainService.Job j = TrainService.job; if (j != null) j.controls.saveNow = true; });
        sampleB = Ui.button(this, "Sample", false, v -> { TrainService.Job j = TrainService.job; if (j != null) j.controls.sampleNow = true; });
        live.addView(stopB);
        live.addView(Ui.buttonRow(this, pauseB, saveB, sampleB));
        doneB = Ui.button(this, "Back to the menu", true, v -> finish());
        live.addView(doneB);
        live.addView(Ui.dim(this, "Tap Stop twice within 2 seconds for a fast stop: it only saves, and the brain file is made at the next start."));
        log = Ui.mono(this, "");
        log.setTextColor(Ui.DIM);
        log.setPadding(0, Ui.dp(this, 10), 0, 0);
        live.addView(log);
    }

    private void stop() {
        TrainService.Job j = TrainService.job;
        if (j == null || !j.running) return;
        j.controls.requestStop();
        j.add(j.controls.fastStop ? "Fast stop: saving only; the brain file is made at the next start." : "Stopping after this step...");
        TrainService.changed(true);
    }

    private void startTrain(boolean isNew, String cont) {
        Intent i = new Intent().putExtra("kind", TrainService.KIND_TRAIN);
        if (isNew) {
            long w;
            try {
                w = parseCount(words.getText().toString());
            } catch (RuntimeException e) {
                Ui.message(this, "Words", e.getMessage());
                return;
            }
            double h = 0;
            String hs = hours.getText().toString().trim();
            if (!hs.isEmpty()) {
                try { h = Double.parseDouble(hs); } catch (NumberFormatException e) { h = -1; }
                if (h <= 0) { Ui.message(this, "Hours", "Hours must be a number above 0, like 2 or 0.5."); return; }
            }
            String n = name.getText().toString().trim();
            if (!n.isEmpty()) {
                try { Library.checkName(n); } catch (RuntimeException e) { Ui.message(this, "Name", e.getMessage()); return; }
            }
            String s = (String) size.getSelectedItem();
            i.putExtra("size", s.split(" ")[0]).putExtra("words", w).putExtra("hours", h)
                    .putExtra("new", fresh.getVisibility() != View.VISIBLE || fresh.isChecked());
            if (!n.isEmpty()) i.putExtra("name", n);
        } else {
            i.putExtra("name", cont).putExtra("new", false);
        }
        if (!TrainService.start(this, i)) Ui.toast(this, "Something is already running.");
        show();
    }

    /** 50m, 50M, 50000000, 1.5b, 500k, within what makes sense on a phone. */
    static long parseCount(String s) {
        long n = com.mybrain.engine.Fmt.parseCount(s);
        if (n < 100_000) throw new IllegalArgumentException("Use at least 100k words; fewer is not enough to learn from.");
        if (n > 2_000_000_000L) throw new IllegalArgumentException("That is too many words for a phone; use at most 2b.");
        return n;
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK_TEXT);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_TEXT || res != RESULT_OK || data == null) return;
        int added = 0;
        StringBuilder bad = new StringBuilder();
        if (data.getClipData() != null) {
            for (int k = 0; k < data.getClipData().getItemCount(); k++)
                added += copyIn(data.getClipData().getItemAt(k).getUri(), bad);
        } else if (data.getData() != null) {
            added += copyIn(data.getData(), bad);
        }
        showFiles();
        if (bad.length() > 0) Ui.message(this, "Some files were not added", bad.toString().trim());
        else Ui.toast(this, "Added " + added + " file(s).");
    }

    static String displayName(Activity a, Uri u) {
        try (Cursor c = a.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (RuntimeException ignored) {
            // fall back below
        }
        String p = u.getLastPathSegment();
        return p == null ? "file.txt" : p.substring(p.lastIndexOf('/') + 1);
    }

    /** Copies a picked file into the app's data folder. Returns 1 if added. */
    private int copyIn(Uri u, StringBuilder bad) {
        String n = displayName(this, u).replaceAll("[\\\\/:*?\"<>|]", "_");
        String low = n.toLowerCase(Locale.ROOT);
        if (!(low.endsWith(".txt") || low.endsWith(".md") || low.endsWith(".jsonl"))) {
            bad.append(n).append(": only .txt, .md and .jsonl files can be used.\n");
            return 0;
        }
        File out = new File(App.get().dataDir(), n);
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream o = new FileOutputStream(out)) {
            if (in == null) throw new java.io.IOException("no data");
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
            return 1;
        } catch (Exception e) {
            out.delete();
            bad.append(n).append(": could not be read (").append(e.getMessage()).append(").\n");
            return 0;
        }
    }

    private void clearFiles() {
        File[] k = App.get().dataDir().listFiles();
        if (k != null) for (File f : k) f.delete();
    }

    private void showFiles() {
        File[] k = App.get().dataDir().listFiles();
        if (k == null || k.length == 0) { filesText.setText("No files added."); return; }
        StringBuilder s = new StringBuilder();
        long total = 0;
        for (File f : k) { s.append("• ").append(f.getName()).append("  ").append(Fmt.bytes(f.length())).append('\n'); total += f.length(); }
        s.append(k.length).append(" file(s), ").append(Fmt.bytes(total));
        filesText.setText(s.toString());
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

    private boolean scrolledOnce;

    private void show() {
        TrainService.Job j = TrainService.job;
        boolean showLive = j != null && (j.running || !j.lines.isEmpty());
        if (j != null && !j.running && getIntent().getBooleanExtra("form", false) && !scrolledOnce) showLive = false;
        form.setVisibility(showLive ? View.GONE : View.VISIBLE);
        live.setVisibility(showLive ? View.VISIBLE : View.GONE);
        if (!showLive) return;
        setTitle(j.title);
        boolean on = j.running;
        stopB.setVisibility(on ? View.VISIBLE : View.GONE);
        boolean trainLike = !TrainService.KIND_BENCH.equals(j.kind);
        pauseB.setVisibility(on && trainLike ? View.VISIBLE : View.GONE);
        saveB.setVisibility(on && trainLike ? View.VISIBLE : View.GONE);
        sampleB.setVisibility(on && trainLike ? View.VISIBLE : View.GONE);
        pauseB.setText(j.controls.pause ? "Continue" : "Pause");
        doneB.setVisibility(on ? View.GONE : View.VISIBLE);
        TrainStatus s = j.status;
        panel.setText(s == null ? (on ? j.title + " is starting..." : j.title + " ended.") : panelText(s, on));
        sample.setText(s != null && s.sample != null && !s.sample.isEmpty() ? "Sample: \"" + s.sample + "\"" : "");
        List<String> lines = j.linesCopy();
        StringBuilder b = new StringBuilder();
        for (int k = Math.max(0, lines.size() - 60); k < lines.size(); k++) b.append(lines.get(k)).append('\n');
        if (!on) {
            // An error is already the last line of the log (the service writes it there).
            if (j.error == null && j.resultName != null && !TrainService.KIND_BENCH.equals(j.kind))
                b.append("\nTap \"Train a brain\" to continue it later, or go to Chat to talk to it.");
        }
        log.setText(b.toString());
        if (!on && j.resultName != null && !TrainService.KIND_BENCH.equals(j.kind) && loadedFor != j) {
            loadedFor = j;
            loadInBackground(j.resultName);                              // ready for Chat right away
        }
    }

    private static TrainService.Job loadedFor;

    private void loadInBackground(String n) {
        File z = App.get().lib().zipFile(n);
        if (!z.exists()) return;
        new Thread(() -> {
            try {
                App.loaded = new com.mybrain.engine.Talk(n, com.mybrain.engine.BrainZip.read(z));
                MainActivity.remember(n);
            } catch (Throwable ignored) {
                // it can still be loaded from My brains
            }
        }).start();
    }

    static String panelText(TrainStatus s, boolean running) {
        StringBuilder b = new StringBuilder();
        String state = !running ? "ended" : s.paused ? "paused" : "running";
        b.append(String.format(Locale.US, "%s (%s, %s)  %s %s%n", s.name, s.size, Fmt.count(s.params), state, Fmt.clock(s.runSeconds)));
        if (s.totalSteps > 0) {
            int pct = (int) Math.min(100, s.step * 100 / Math.max(1, s.totalSteps));
            int w = 22, fill = pct * w / 100;
            StringBuilder bar = new StringBuilder("[");
            for (int k = 0; k < w; k++) bar.append(k < fill ? '#' : '-');
            bar.append("] ").append(pct).append('%');
            if (s.secondsLeft >= 0) bar.append("  left about ").append(Fmt.clock(s.secondsLeft));
            b.append(bar).append('\n');
            b.append(String.format(Locale.US, "Step       %,d / %,d%n", s.step, s.totalSteps));
            b.append(String.format(Locale.US, "Words      %s / %s  pass %d of %d%n", Fmt.count(s.wordsLearned), Fmt.count(s.wordsPlanned), s.pass, s.maxPasses));
            b.append(String.format(Locale.US, "Speed      %,.0f tokens/s  %,.0f words/s%n", s.tokensPerSecond, s.wordsPerSecond));
            b.append(String.format(Locale.US, "Train loss %s  %s%n", Double.isNaN(s.trainLoss) ? "-" : String.format(Locale.US, "%.2f", s.trainLoss), s.trend));
            b.append(String.format(Locale.US, "Val loss   %s  best %s%n", Double.isNaN(s.valLoss) ? "-" : String.format(Locale.US, "%.2f", s.valLoss),
                    Double.isNaN(s.bestVal) ? "-" : String.format(Locale.US, "%.2f at step %,d", s.bestVal, s.bestStep)));
            b.append(String.format(Locale.US, "Memory     %s / %s%n", Fmt.bytes(s.memoryUsed), Fmt.bytes(s.memoryMax)));
            b.append("Last save  ").append(s.lastSaveMillis > 0 ? Fmt.ago(s.lastSaveMillis) : "not yet");
        } else if (s.phase != null) {
            b.append(s.phase);
        }
        return b.toString();
    }
}
