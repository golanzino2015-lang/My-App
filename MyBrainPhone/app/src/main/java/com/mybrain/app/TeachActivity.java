package com.mybrain.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import com.mybrain.engine.Library;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Teach a brain question and answer pairs. The result is saved as a new brain, <name>-chat. */
public class TeachActivity extends Activity {
    private static final int PICK = 9;
    private Spinner base;
    private TextView fileText;
    private File chosen;
    private String chosenName;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = Ui.page(this, "Teach");
        List<String> names = new ArrayList<>();
        for (Library.BrainEntry e : App.get().lib().brainList()) if (!"damaged".equals(e.size)) names.add(e.name);
        if (names.isEmpty()) {
            col.addView(Ui.body(this, "You have no brain yet. Train one first, then teach it here."));
            col.addView(Ui.button(this, "Back", true, v -> finish()));
            return;
        }
        LinearLayout c = Ui.card(this);
        c.addView(Ui.body(this, "Teaching trains a brain on question and answer pairs, so it learns to answer "
                + "instead of only continuing text. Only the answers count in the loss. The result is a new brain called <name>-chat; "
                + "the original stays as it is."));
        c.addView(Ui.heading(this, "Brain to teach"));
        base = new Spinner(this);
        base.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        base.setPopupBackgroundDrawable(Ui.rounded(Ui.CARD, Ui.dp(this, 8)));
        if (App.loaded != null && names.contains(App.loaded.name)) base.setSelection(names.indexOf(App.loaded.name));
        c.addView(base);
        c.addView(Ui.heading(this, "Question and answer file"));
        c.addView(Ui.dim(this, ".jsonl with {\"user\": \"...\", \"brain\": \"...\"} on each line, or .txt with lines starting User: and Brain:"));
        fileText = Ui.body(this, "");
        c.addView(fileText);
        c.addView(Ui.buttonRow(this,
                Ui.button(this, "Use the example (50 pairs)", false, v -> useExample()),
                Ui.button(this, "Pick a file", false, v -> pick())));
        c.addView(Ui.button(this, "Start teaching", true, v -> start()));
        col.addView(c);
        col.addView(Ui.dim(this, "50 pairs only teach the question and answer format. Useful answers need thousands of pairs and a bigger brain."));
        useExample();
    }

    private void useExample() {
        try {
            File dir = new File(getFilesDir(), "teach");
            dir.mkdirs();
            File f = new File(dir, "teach_example.jsonl");
            try (InputStream in = getAssets().open("examples/teach_example.jsonl"); OutputStream o = new FileOutputStream(f)) {
                copy(in, o);
            }
            chosen = f;
            chosenName = f.getName();
            fileText.setText("Chosen: " + chosenName + " (the built-in example)");
        } catch (Exception e) {
            Ui.message(this, "Example", Ui.explain(e));
        }
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        String n = TrainActivity.displayName(this, u).replaceAll("[\\\\/:*?\"<>|]", "_");
        String low = n.toLowerCase(Locale.ROOT);
        if (!low.endsWith(".jsonl") && !low.endsWith(".txt")) {
            Ui.message(this, "Wrong file type", n + " is not a .jsonl or .txt file; pick one of those.");
            return;
        }
        File dir = new File(getFilesDir(), "teach");
        dir.mkdirs();
        File f = new File(dir, n);
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream o = new FileOutputStream(f)) {
            if (in == null) throw new java.io.IOException("no data");
            copy(in, o);
            chosen = f;
            chosenName = n;
            fileText.setText("Chosen: " + n);
        } catch (Exception e) {
            Ui.message(this, "File", n + " could not be read: " + e.getMessage());
        }
    }

    private static void copy(InputStream in, OutputStream o) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
    }

    private void start() {
        if (chosen == null) { Ui.message(this, "File", "Choose a question and answer file first."); return; }
        Intent i = new Intent().putExtra("kind", TrainService.KIND_TEACH).putExtra("base", (String) base.getSelectedItem())
                .putExtra("file_path", chosen.getPath()).putExtra("file_name", chosenName);
        if (!TrainService.start(this, i)) { Ui.toast(this, "Something is already running."); return; }
        startActivity(new Intent(this, TrainActivity.class));
        finish();
    }
}
