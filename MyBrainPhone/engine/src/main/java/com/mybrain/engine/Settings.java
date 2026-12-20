package com.mybrain.engine;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Saved settings (settings.json), with their allowed ranges. */
public final class Settings {
    public static final String[][] SPEC = {
            // name, default, min, max, help
            {"temperature", "0.8", "0", "2", "How random answers are (0 = always the most likely word)."},
            {"top_p", "0.95", "0.05", "1", "Only pick from the most likely words that together make up this share."},
            {"repetition_penalty", "1.1", "1", "2", "Makes repeating the same words less likely."},
            {"max_tokens", "200", "1", "2000", "Longest answer, in tokens."},
            {"autosave_minutes", "5", "1", "120", "Save a checkpoint this often while training."},
            {"max_passes", "3", "1", "20", "Most passes over the text."},
            {"patience", "5", "1", "50", "Stop early after this many checks without a better result."},
            {"bits", "8", "4", "8", "Compression of the brain file: 8 or 4 bit."},
            {"threads", "0", "0", "64", "Processor cores to use (0 = all)."},
            {"seed", "1234", "0", "2147483647", "Fixed random seed."},
    };

    private final File file;
    private final Map<String, Object> values = new LinkedHashMap<>();

    public Settings(File file) {
        this.file = file;
        for (String[] s : SPEC) values.put(s[0], Double.parseDouble(s[1]));
        try {
            Map<String, Object> m = Files2.readJson(file);
            if (m != null) for (String[] s : SPEC) if (m.get(s[0]) instanceof Number) values.put(s[0], ((Number) m.get(s[0])).doubleValue());
            if (m != null && m.get("state") instanceof Map) values.put("state", m.get("state"));
        } catch (IOException ignored) {
            // A damaged settings file: use the defaults.
        }
    }

    public double get(String name) { return ((Number) values.get(name)).doubleValue(); }

    public int getInt(String name) { return (int) Math.round(get(name)); }

    /** Changes one setting; throws UserError with a clear sentence if the value is not allowed. */
    public void set(String name, double v) throws IOException {
        for (String[] s : SPEC) {
            if (!s[0].equals(name)) continue;
            double lo = Double.parseDouble(s[2]), hi = Double.parseDouble(s[3]);
            if (Double.isNaN(v) || v < lo || v > hi) throw new UserError(String.format(Locale.US, "%s must be between %s and %s.", name, s[2], s[3]));
            if (name.equals("bits") && v != 4 && v != 8) throw new UserError("bits must be 8 or 4.");
            values.put(name, v);
            save();
            return;
        }
        throw new UserError("There is no setting called " + name + ".");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> state() {
        Object s = values.get("state");
        if (!(s instanceof Map)) { s = new LinkedHashMap<String, Object>(); values.put("state", s); }
        return (Map<String, Object>) s;
    }

    public void save() throws IOException {
        file.getParentFile().mkdirs();
        Files2.writeJson(file, values);
    }
}
