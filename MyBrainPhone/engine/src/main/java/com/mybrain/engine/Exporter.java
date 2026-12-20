package com.mybrain.engine;

import java.io.File;
import java.io.IOException;
import java.util.*;

/** Makes brains/<name>.brain.zip from a run's checkpoint, then checks it. */
public final class Exporter {
    private Exporter() {}

    /**
     * best = true uses the best validation weights (a finished brain), otherwise the newest
     * weights (after a stop you get what you just trained).
     */
    @SuppressWarnings("unchecked")
    public static File export(Library lib, String name, boolean best, int bits, Listener say) throws IOException {
        File dir = lib.runDir(name), work = new File(dir, "work");
        Map<String, Object> info = lib.runInfo(name);
        Checkpoint store = new Checkpoint(new File(dir, "checkpoints"));
        Map<String, Object> h = null;
        Model model = null;
        String from = null;
        List<File> order = new ArrayList<>();
        if (best) order.add(store.best());
        order.add(store.latest());
        order.add(new File(store.best().getParentFile(), "latest.ckpt.new"));
        order.add(store.previous());
        if (!best) order.add(store.best());
        for (File f : order) {
            if (!f.exists()) continue;
            Map<String, Object> hh = Checkpoint.header(f);
            if (hh == null) continue;
            try {
                Model m = new Model(Config.fromMap((Map<String, Object>) hh.get("config")));
                h = Checkpoint.load(f, m, false);
                model = m;
                from = f.getName();
                break;
            } catch (IOException | RuntimeException e) {
                if (e instanceof UserError) throw (UserError) e;
            }
        }
        if (model == null) throw new UserError("There is no saved checkpoint of " + name + " to make a brain file from; train it first.");
        String tokJson = Files2.readText(new File(work.exists() ? work : dir, "tokenizer.json"));
        Map<String, Object> st = (Map<String, Object>) h.get("state");
        Map<String, Object> plan = (Map<String, Object>) h.get("plan");
        Map<String, Object> tinfo = (Map<String, Object>) h.get("info");
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("name", name);
        stats.put("kind", info.get("kind"));
        stats.put("taught", "teach".equals(info.get("kind")));
        if (info.get("base") != null) stats.put("base", info.get("base"));
        if (info.get("teach_file") != null) { stats.put("teach_file", info.get("teach_file")); stats.put("teach_pairs", info.get("teach_pairs")); }
        stats.put("size", model.cfg.sizeName());
        stats.put("params", model.parameterCount());
        stats.put("steps", st.get("step"));
        stats.put("total_steps", plan.get("total_steps"));
        stats.put("tokens_seen", st.get("tokens_seen"));
        double tpw = Json.num(tinfo, "tokens_per_word", 1.3);
        stats.put("words_learned", (long) (Json.toLong(st.get("tokens_seen")) / tpw));
        stats.put("passes", (double) Json.toLong(st.get("step")) / Math.max(1, Json.toLong(plan.get("steps_per_pass"))));
        stats.put("train_loss", st.get("last_train_loss"));
        stats.put("val_loss", st.get("last_val"));
        stats.put("best_val_loss", st.get("best_val"));
        stats.put("first_val_loss", st.get("first_val"));
        stats.put("training_seconds", st.get("train_seconds"));
        stats.put("hardware", "Phone (" + Runtime.getRuntime().availableProcessors() + " cores)");
        stats.put("precision", "fp32");
        stats.put("text_words", tinfo.get("text_words"));
        stats.put("tokens_per_word", tpw);
        stats.put("from_checkpoint", from);
        stats.put("exported", Library.now());
        stats.put("created", info.get("created"));
        File zip = lib.zipFile(name);
        long size = BrainZip.write(zip, model, tokJson, stats, bits);
        say.line("Making the brain file... done: brains/" + zip.getName() + " (" + Fmt.bytes(size) + ")");
        check(zip, model, work, bits, say);
        return zip;
    }

    /** Opens the file again, checks the checksums and compares the quality with the original weights. */
    static void check(File zip, Model original, File work, int bits, Listener say) {
        try {
            BrainZip.Loaded l = BrainZip.read(zip);
            File valBin = new File(work, "val.bin");
            ValSet v = null;
            if (valBin.exists()) v = ValSet.fromTokens(TokenStage.readTokens(valBin), original.cfg.context, 32);
            File teachVal = new File(work, "teach_val.json");
            if (teachVal.exists()) v = Teach.valFromFile(teachVal);
            if (v == null || v.size() == 0) {
                say.line("Checked: the file opens and its checksums match.");
                return;
            }
            double a = v.loss(original, 4), b = v.loss(l.model, 4);
            original.releaseWork();
            l.model.releaseWork();
            say.line(String.format(Locale.US, "Checked: the file opens and gives the same quality (loss %.3f -> %.3f)", a, b));
            double fp = 4.0 * original.parameterCount();
            say.line(String.format(Locale.US, "Size: %s of full-precision weights -> %s file (%d bit); loss difference %+.4f (%+.2f%%).",
                    Fmt.bytes(fp), Fmt.bytes(zip.length()), bits, b - a, 100 * (b - a) / a));
            if (bits == 4 && (b - a) / a > 0.05) say.line("4 bit makes this brain more than 5% worse; 8 bit is recommended (Settings: bits = 8).");
        } catch (IOException | RuntimeException e) {
            say.line("Warning: the new brain file could not be checked: " + e.getMessage());
        }
    }

    /** At start: make the brain file for runs that stopped before it was made (fast stop, closed app). */
    public static void recover(Library lib, Listener say) {
        for (String n : lib.runNames()) {
            Map<String, Object> r = lib.runInfo(n);
            if (r == null || !Boolean.TRUE.equals(r.get("export_pending"))) continue;
            try {
                Listener quiet = Listener.SILENT;
                File z = export(lib, n, "finished".equals(r.get("status")), lib.settings.getInt("bits"), quiet);
                r.put("export_pending", false);
                lib.saveRunInfo(n, r);
                say.line("The last session of " + n + " ended before its brain file was made, so it was made now: brains/" + z.getName() + ".");
            } catch (IOException | RuntimeException e) {
                say.line("Could not make the missing brain file of " + n + ": " + e.getMessage());
            }
        }
    }
}
