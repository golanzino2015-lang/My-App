package com.mybrain.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.mybrain.engine.BrainZip;
import com.mybrain.engine.Exporter;
import com.mybrain.engine.Fmt;
import com.mybrain.engine.Json;
import com.mybrain.engine.Library;
import com.mybrain.engine.Talk;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The saved brains: load, info, save a copy, import, export again, delete, clean up. */
public class BrainsActivity extends Activity {
    private static final int SAVE_AS = 11, IMPORT = 12;
    private LinearLayout list;
    private String saving;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = Ui.page(this, "My brains");
        list = Ui.column(this);
        col.addView(list);
        col.addView(Ui.buttonRow(this,
                Ui.button(this, "Import a brain file", false, v -> importZip()),
                Ui.button(this, "Clean up space", false, v -> clean())));
        col.addView(Ui.dim(this, "Brain files are .brain.zip files. Ones made by this app can also be opened by MyBrain on a PC."));
        show();
    }

    private void show() {
        list.removeAllViews();
        Library lib = App.get().lib();
        List<Library.BrainEntry> all = lib.brainList();
        if (all.isEmpty()) list.addView(Ui.body(this, "No brains yet. Train one from the menu."));
        int i = 1;
        for (Library.BrainEntry e : all) {
            LinearLayout c = Ui.card(this);
            boolean loaded = App.loaded != null && App.loaded.name.equals(e.name);
            TextView t = Ui.text(this, i++ + ". " + e.name + (loaded ? "   (loaded)" : ""), 17, loaded ? Ui.GREEN : Ui.TEXT);
            c.addView(t);
            c.addView(Ui.dim(this, "damaged".equals(e.size) ? "This file is damaged or not a brain file."
                    : String.format(Locale.US, "%s, %s parameters, %s words learned%s%nfile %s (%d bit), %s, validation loss %s",
                    e.size, Fmt.count(e.params), Fmt.count(e.words), e.taught ? ", taught" : "",
                    Fmt.bytes(e.zipBytes), e.bits, e.date, Double.isNaN(e.valLoss) ? "-" : String.format(Locale.US, "%.3f", e.valLoss))));
            final String n = e.name;
            c.setOnClickListener(v -> actions(n));
            list.addView(c);
        }
    }

    private void actions(String n) {
        String[] items = {"Load (for Chat and Write)", "Info", "Save a copy to the phone", "Export again with 8 bit", "Export again with 4 bit", "Delete"};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle(n).setItems(items, (d, which) -> {
            if (which == 0) load(n);
            else if (which == 1) info(n);
            else if (which == 2) saveAs(n);
            else if (which == 3) reexport(n, 8);
            else if (which == 4) reexport(n, 4);
            else delete(n);
        }).show();
    }

    private AlertDialog working(String title) {
        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle(title)
                .setMessage("Please wait...").setCancelable(false).create();
        d.show();
        return d;
    }

    private void load(String n) {
        AlertDialog d = working("Loading " + n);
        new Thread(() -> {
            String err = null;
            try {
                App.loaded = new Talk(n, BrainZip.read(App.get().lib().zipFile(n)));
                MainActivity.remember(n);
            } catch (Throwable e) {
                err = Ui.explain(e);
            }
            final String e2 = err;
            main.post(() -> {
                d.dismiss();
                if (e2 != null) Ui.message(this, "Could not load " + n, e2);
                else Ui.toast(this, "Loaded " + n + ".");
                show();
            });
        }).start();
    }

    private void info(String n) {
        Library lib = App.get().lib();
        Map<String, Object> s = BrainZip.peekStats(lib.zipFile(n));
        StringBuilder b = new StringBuilder();
        b.append("File: brains/").append(n).append(".brain.zip, ").append(Fmt.bytes(lib.zipFile(n).length())).append("\n");
        File run = lib.runDir(n);
        b.append("Checkpoints: ").append(run.exists() ? Fmt.bytes(com.mybrain.engine.Files2.treeSize(run)) : "none (cannot train further)").append("\n\n");
        b.append(s == null ? "The stats could not be read." : Json.pretty(s));
        TextView t = Ui.mono(this, b.toString());
        int p = Ui.dp(this, 16);
        t.setPadding(p, p, p, p);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(t);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle(n).setView(sv).setPositiveButton("OK", null).show();
    }

    private void saveAs(String n) {
        saving = n;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, n + ".brain.zip");
        startActivityForResult(i, SAVE_AS);
    }

    private void importZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, IMPORT);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        if (req == SAVE_AS && saving != null) {
            try (InputStream in = new FileInputStream(App.get().lib().zipFile(saving)); OutputStream o = getContentResolver().openOutputStream(u)) {
                if (o == null) throw new java.io.IOException("no target");
                copy(in, o);
                Ui.toast(this, "Saved a copy of " + saving + ".");
            } catch (Exception e) {
                Ui.message(this, "Save", "The copy could not be written: " + e.getMessage());
            }
        } else if (req == IMPORT) {
            doImport(u);
        }
    }

    private void doImport(Uri u) {
        String shown = TrainActivity.displayName(this, u);
        if (!shown.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            Ui.message(this, "Import", shown + " is not a .brain.zip file.");
            return;
        }
        String n = shown.replaceAll("(?i)\\.brain\\.zip$", "").replaceAll("(?i)\\.zip$", "").replaceAll("[^A-Za-z0-9_-]", "-");
        if (n.isEmpty()) n = "imported";
        Library lib = App.get().lib();
        String base = n;
        for (int k = 2; lib.nameTaken(n); k++) n = base + "-" + k;
        final String name = n;
        AlertDialog d = working("Importing " + shown);
        new Thread(() -> {
            String err = null;
            File tmp = new File(lib.brains, name + ".import.tmp");
            try {
                try (InputStream in = getContentResolver().openInputStream(u); OutputStream o = new FileOutputStream(tmp)) {
                    if (in == null) throw new java.io.IOException("no data");
                    copy(in, o);
                }
                BrainZip.read(tmp);                                  // checks names, sizes and checksums
                if (!tmp.renameTo(lib.zipFile(name))) throw new java.io.IOException("could not move the file");
            } catch (Throwable e) {
                err = Ui.explain(e);
            } finally {
                tmp.delete();
            }
            final String e2 = err;
            main.post(() -> {
                d.dismiss();
                if (e2 != null) Ui.message(this, "Import failed", e2);
                else Ui.toast(this, "Imported as " + name + ".");
                show();
            });
        }).start();
    }

    private void reexport(String n, int bits) {
        Library lib = App.get().lib();
        if (!new File(lib.runDir(n), "checkpoints").exists()) {
            Ui.message(this, "Export", n + " has no checkpoints left (imported or cleaned up), so it cannot be exported again.");
            return;
        }
        if (TrainService.busy()) { Ui.message(this, "Export", "Wait until the training ends."); return; }
        AlertDialog d = working("Exporting " + n + " with " + bits + " bit");
        StringBuilder said = new StringBuilder();
        new Thread(() -> {
            String err = null;
            try {
                Map<String, Object> r = lib.runInfo(n);
                Exporter.export(lib, n, r != null && "finished".equals(r.get("status")), bits, t -> said.append(t).append('\n'));
                if (App.loaded != null && App.loaded.name.equals(n)) App.loaded = new Talk(n, BrainZip.read(lib.zipFile(n)));
            } catch (Throwable e) {
                err = Ui.explain(e);
            }
            final String e2 = err;
            main.post(() -> {
                d.dismiss();
                Ui.message(this, e2 == null ? "Exported" : "Export failed", e2 == null ? said.toString().trim() : e2);
                show();
            });
        }).start();
    }

    private void delete(String n) {
        if (TrainService.busy()) { Ui.message(this, "Delete", "Wait until the training ends."); return; }
        EditText e = Ui.input(this, n, "", false);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle("Delete " + n + "?")
                .setMessage("This deletes the brain file and its checkpoints. Type the name to confirm.")
                .setView(e).setNegativeButton("Cancel", null).setPositiveButton("Delete", (d, w) -> {
                    if (!e.getText().toString().trim().equals(n)) { Ui.toast(this, "The name did not match; nothing was deleted."); return; }
                    if (App.loaded != null && App.loaded.name.equals(n)) App.loaded = null;
                    App.get().lib().delete(n);
                    Ui.toast(this, "Deleted " + n + ".");
                    show();
                }).show();
    }

    private void clean() {
        Library lib = App.get().lib();
        long work = lib.workBytes();
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle("Clean up space")
                .setMessage(String.format(Locale.US, "Checkpoints and training data use %s. Cleaning deletes them for finished brains only "
                        + "(their brain files stay, but they cannot be trained further). Unfinished trainings are kept.", Fmt.bytes(work)))
                .setNegativeButton("Cancel", null).setPositiveButton("Clean", (d, w) -> {
                    if (TrainService.busy()) { Ui.toast(this, "Wait until the training ends."); return; }
                    Ui.toast(this, "Freed " + Fmt.bytes(lib.cleanFinished()) + ".");
                }).show();
    }

    private static void copy(InputStream in, OutputStream o) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
    }
}
