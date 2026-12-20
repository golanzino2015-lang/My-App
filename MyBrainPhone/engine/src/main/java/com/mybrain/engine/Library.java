package com.mybrain.engine;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;

/** The folders: runs/ (training work and checkpoints), brains/ (finished brain zips), settings.json. */
public final class Library {
    public final File root, runs, brains, logs;
    public final Settings settings;

    public Library(File root) {
        this.root = root;
        runs = new File(root, "runs");
        brains = new File(root, "brains");
        logs = new File(root, "logs");
        runs.mkdirs();
        brains.mkdirs();
        logs.mkdirs();
        settings = new Settings(new File(root, "settings.json"));
    }

    public static String now() { return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()); }

    /** Brain names: letters, digits, - and _, at most 40 characters. */
    public static void checkName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,39}"))
            throw new UserError("Brain names can use letters, digits, - and _ (up to 40 characters), like bob or my-brain.");
    }

    public File zipFile(String name) { return new File(brains, name + ".brain.zip"); }

    public File runDir(String name) { return new File(runs, name); }

    public boolean nameTaken(String name) { return runDir(name).exists() || zipFile(name).exists(); }

    public String autoName(String prefix) {
        for (int i = 1; ; i++) {
            String n = prefix + "-" + i;
            if (!nameTaken(n)) return n;
        }
    }

    /** run.json of a run, or null. */
    public Map<String, Object> runInfo(String name) {
        try { return Files2.readJson(new File(runDir(name), "run.json")); } catch (IOException e) { return null; }
    }

    public void saveRunInfo(String name, Map<String, Object> info) throws IOException {
        info.put("updated", now());
        runDir(name).mkdirs();
        Files2.writeJson(new File(runDir(name), "run.json"), info);
    }

    public List<String> runNames() {
        List<String> out = new ArrayList<>();
        File[] kids = runs.listFiles();
        if (kids != null) for (File k : kids) if (new File(k, "run.json").exists()) out.add(k.getName());
        Collections.sort(out);
        return out;
    }

    /** Unfinished trainings, newest first. */
    public List<String> unfinished() {
        List<String[]> items = new ArrayList<>();
        for (String n : runNames()) {
            Map<String, Object> r = runInfo(n);
            if (r != null && !"finished".equals(r.get("status"))) items.add(new String[]{String.valueOf(r.get("updated")), n});
        }
        items.sort((a, b) -> b[0].compareTo(a[0]));
        List<String> out = new ArrayList<>();
        for (String[] i : items) out.add(i[1]);
        return out;
    }

    /** Percent done of a run from its newest checkpoint, or 0. */
    @SuppressWarnings("unchecked")
    public int percentDone(String name) {
        Checkpoint c = new Checkpoint(new File(runDir(name), "checkpoints"));
        for (File f : new File[]{c.latest(), c.previous()}) {
            Map<String, Object> h = Checkpoint.header(f);
            if (h == null) continue;
            try {
                long step = Json.toLong(((Map<String, Object>) h.get("state")).get("step"));
                long total = Json.toLong(((Map<String, Object>) h.get("plan")).get("total_steps"));
                return (int) Math.min(100, step * 100 / Math.max(1, total));
            } catch (RuntimeException ignored) {
                // try the next one
            }
        }
        return 0;
    }

    /** One finished brain in the list. */
    public static final class BrainEntry {
        public String name, size, date;
        public long params, words, zipBytes;
        public double valLoss = Double.NaN;
        public int bits;
        public boolean taught;
    }

    public List<BrainEntry> brainList() {
        List<BrainEntry> out = new ArrayList<>();
        File[] kids = brains.listFiles();
        if (kids == null) return out;
        Arrays.sort(kids);
        for (File f : kids) {
            if (!f.getName().endsWith(".brain.zip")) continue;
            BrainEntry e = new BrainEntry();
            e.name = f.getName().substring(0, f.getName().length() - ".brain.zip".length());
            e.zipBytes = f.length();
            e.date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(f.lastModified()));
            Map<String, Object> s = BrainZip.peekStats(f);
            if (s != null) {
                e.size = Json.str(s, "size", "?");
                e.params = (long) Json.num(s, "params", 0);
                e.words = (long) Json.num(s, "words_learned", 0);
                e.valLoss = Json.num(s, "best_val_loss", Json.num(s, "val_loss", Double.NaN));
                e.bits = (int) Json.num(s, "bits", 8);
                e.taught = Boolean.TRUE.equals(s.get("taught"));
            } else {
                e.size = "damaged";
            }
            out.add(e);
        }
        return out;
    }

    /** Deletes a brain zip and its run folder (checkpoints). */
    public void delete(String name) {
        Files2.deleteTree(zipFile(name));
        Files2.deleteTree(runDir(name));
    }

    /** Bytes used by checkpoints and training work (the zips are not counted). */
    public long workBytes() { return Files2.treeSize(runs); }

    /** Deletes checkpoints and work of finished runs (their zips stay). Returns bytes freed. */
    public long cleanFinished() {
        long freed = 0;
        for (String n : runNames()) {
            Map<String, Object> r = runInfo(n);
            if (r != null && "finished".equals(r.get("status")) && zipFile(n).exists()) {
                File work = new File(runDir(n), "work"), ck = new File(runDir(n), "checkpoints");
                freed += Files2.treeSize(work) + Files2.treeSize(ck);
                Files2.deleteTree(work);
                Files2.deleteTree(ck);
            }
        }
        return freed;
    }
}
