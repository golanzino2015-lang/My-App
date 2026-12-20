package com.mybrain.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.mybrain.engine.Settings;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** All settings with a short explanation, the speed test, and the error log. */
public class SettingsActivity extends Activity {
    private final Map<String, EditText> fields = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = Ui.page(this, "Settings");
        Settings s = App.get().lib().settings;
        LinearLayout c = Ui.card(this);
        for (String[] spec : Settings.SPEC) {
            c.addView(Ui.text(this, spec[0], 15, Ui.TEXT));
            c.addView(Ui.dim(this, spec[4] + " (" + spec[2] + " to " + spec[3] + ", default " + spec[1] + ")"));
            double v = s.get(spec[0]);
            EditText e = Ui.input(this, spec[1], v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.US, "%s", v), true);
            fields.put(spec[0], e);
            c.addView(e);
        }
        c.addView(Ui.button(this, "Save settings", true, v -> save()));
        col.addView(c);

        LinearLayout t = Ui.card(this);
        t.addView(Ui.heading(this, "Speed test"));
        t.addView(Ui.dim(this, "Trains each size for about 25 seconds with random text and measures real speed on this phone, "
                + "then estimates how long 5 million words take."));
        t.addView(Ui.button(this, "Run the speed test", false, v -> {
            if (!TrainService.start(this, new Intent().putExtra("kind", TrainService.KIND_BENCH))) { Ui.toast(this, "Something is already running."); return; }
            startActivity(new Intent(this, TrainActivity.class));
        }));
        col.addView(t);

        LinearLayout l = Ui.card(this);
        l.addView(Ui.heading(this, "Error log"));
        l.addView(Ui.dim(this, "Full details of errors are written here. Send it along if you report a problem."));
        l.addView(Ui.button(this, "Show the error log", false, v -> showLog()));
        col.addView(l);
    }

    private void save() {
        Settings s = App.get().lib().settings;
        StringBuilder bad = new StringBuilder();
        for (Map.Entry<String, EditText> e : fields.entrySet()) {
            String txt = e.getValue().getText().toString().trim();
            try {
                double v = Double.parseDouble(txt);
                if (v != s.get(e.getKey())) s.set(e.getKey(), v);
            } catch (NumberFormatException ex) {
                bad.append(e.getKey()).append(": \"").append(txt).append("\" is not a number.\n");
            } catch (RuntimeException | java.io.IOException ex) {
                bad.append(e.getKey()).append(": ").append(ex.getMessage()).append('\n');
            }
        }
        if (App.loaded != null) App.loaded.apply(s);
        if (bad.length() > 0) Ui.message(this, "Some settings were not changed", bad.toString().trim());
        else Ui.toast(this, "Saved.");
    }

    private void showLog() {
        File f = new File(new File(getFilesDir(), "logs"), "error.log");
        String text;
        try {
            byte[] raw = TrainService.Files.readAll(f);
            text = new String(raw, "UTF-8");
            if (text.length() > 20000) text = "..." + text.substring(text.length() - 20000);
        } catch (Exception e) {
            text = "No errors were logged.";
        }
        Ui.message(this, "logs/error.log", text);
    }
}
