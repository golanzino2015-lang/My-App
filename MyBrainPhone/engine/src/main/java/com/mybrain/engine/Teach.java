package com.mybrain.engine;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Teaching a brain to answer: fine-tuning on question and answer pairs. The loss counts only
 * the brain's answers, never the user's text. The result is a new brain, <name>-chat.
 */
public final class Teach {
    /** Pairs read from a file, and the lines that were skipped with the reason. */
    public static final class Pairs {
        public final List<String[]> pairs = new ArrayList<>();
        public final List<String> skipped = new ArrayList<>();
    }

    /** .jsonl with {"user": "...", "brain": "..."} per line, or .txt with lines starting "User:" and "Brain:". */
    @SuppressWarnings("unchecked")
    public static Pairs parse(String fileName, byte[] raw) {
        String text = TextData.decode(raw)[0];
        Pairs p = new Pairs();
        String[] lines = text.split("\r?\n", -1);
        if (fileName.toLowerCase(Locale.ROOT).endsWith(".jsonl")) {
            for (int i = 0; i < lines.length; i++) {
                String line = TextData.strip(lines[i]);
                if (line.isEmpty()) continue;
                Object o;
                try { o = Json.parse(line); } catch (RuntimeException e) { p.skipped.add("line " + (i + 1) + ": not valid JSON"); continue; }
                if (!(o instanceof Map)) { p.skipped.add("line " + (i + 1) + ": not a {\"user\": ..., \"brain\": ...} object"); continue; }
                Map<String, Object> m = (Map<String, Object>) o;
                Object u = m.get("user"), b = m.get("brain");
                if (!(u instanceof String) || !(b instanceof String)) { p.skipped.add("line " + (i + 1) + ": needs both \"user\" and \"brain\" text"); continue; }
                if (TextData.strip((String) u).isEmpty() || TextData.strip((String) b).isEmpty()) { p.skipped.add("line " + (i + 1) + ": empty question or answer"); continue; }
                p.pairs.add(new String[]{(String) u, (String) b});
            }
        } else {
            String user = null;
            int userLine = 0;
            for (int i = 0; i < lines.length; i++) {
                String line = TextData.strip(lines[i]);
                if (line.isEmpty()) continue;
                String low = line.toLowerCase(Locale.ROOT);
                if (low.startsWith("user:")) {
                    if (user != null) p.skipped.add("line " + userLine + ": a User: line without a Brain: answer");
                    user = TextData.strip(line.substring(5));
                    userLine = i + 1;
                } else if (low.startsWith("brain:")) {
                    String ans = TextData.strip(line.substring(6));
                    if (user == null) p.skipped.add("line " + (i + 1) + ": a Brain: line without a User: line before it");
                    else if (user.isEmpty() || ans.isEmpty()) p.skipped.add("line " + (i + 1) + ": empty question or answer");
                    else p.pairs.add(new String[]{user, ans});
                    user = null;
                } else {
                    p.skipped.add("line " + (i + 1) + ": does not start with User: or Brain:");
                }
            }
            if (user != null) p.skipped.add("line " + userLine + ": a User: line without a Brain: answer");
        }
        return p;
    }

    /** Input ids and targets for one pair; targets are -100 except on the answer and its <|end|>. */
    public static int[][] encodePair(Tokenizer tok, String user, String brain, int context) {
        int[] q = tok.encode(TextData.clean(user)), a = tok.encode(TextData.clean(brain));
        int maxQ = Math.max(1, context / 2);
        if (q.length > maxQ) q = Arrays.copyOfRange(q, q.length - maxQ, q.length);
        IntList ids = new IntList(q.length + a.length + 4);
        ids.add(Tokenizer.USER);
        ids.addAll(q);
        ids.add(Tokenizer.END);
        ids.add(Tokenizer.BRAIN);
        int answerStart = ids.size();
        int room = Math.max(1, context + 1 - answerStart - 1);
        ids.addAll(a.length > room ? Arrays.copyOf(a, room) : a);
        ids.add(Tokenizer.END);
        int[] all = ids.toArray();
        if (all.length > context + 1) all = Arrays.copyOf(all, context + 1);
        int[] x = Arrays.copyOf(all, all.length - 1), y = new int[all.length - 1];
        for (int j = 0; j < y.length; j++) y[j] = (j + 1) >= answerStart ? all[j + 1] : -100;
        return new int[][]{x, y};
    }

    /** Rows of pairs, padded to one length, in a new fixed order every pass. */
    public static final class Rows implements Batches {
        final List<int[][]> rows;
        final int T;
        final long seed;
        int pass, cursor;
        int[] order;

        public Rows(List<int[][]> rows, int T, long seed) {
            this.rows = rows; this.T = T; this.seed = seed;
            order = Rng.permutation(rows.size(), seed + pass);
        }

        @Override
        public void next(int[] x, int[] y, int n, int t) {
            for (int r = 0; r < n; r++) {
                if (cursor >= rows.size()) { pass++; cursor = 0; order = Rng.permutation(rows.size(), seed + pass); }
                int[][] row = rows.get(order[cursor++]);
                Arrays.fill(x, r * t, (r + 1) * t, Tokenizer.PAD);
                Arrays.fill(y, r * t, (r + 1) * t, -100);
                System.arraycopy(row[0], 0, x, r * t, Math.min(t, row[0].length));
                System.arraycopy(row[1], 0, y, r * t, Math.min(t, row[1].length));
            }
        }

        @Override public int pass() { return pass; }

        @Override
        public Map<String, Object> state() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pass", pass); m.put("cursor", cursor);
            return m;
        }

        @Override
        public void setState(Map<String, Object> s) {
            pass = Json.toInt(s.get("pass"));
            cursor = Json.toInt(s.get("cursor"));
            order = Rng.permutation(rows.size(), seed + pass);
        }
    }

    static ValSet toVal(List<int[][]> rows, int T) {
        ValSet v = new ValSet(T);
        for (int[][] r : rows) {
            int[] x = new int[T], y = new int[T];
            Arrays.fill(x, Tokenizer.PAD);
            Arrays.fill(y, -100);
            System.arraycopy(r[0], 0, x, 0, Math.min(T, r[0].length));
            System.arraycopy(r[1], 0, y, 0, Math.min(T, r[1].length));
            v.x.add(x);
            v.y.add(y);
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    static ValSet valFromFile(File f) throws IOException {
        Map<String, Object> m = Files2.readJson(f);
        int T = Json.toInt(m.get("T"));
        ValSet v = new ValSet(T);
        for (Object o : (List<Object>) m.get("x")) v.x.add(ints((List<Object>) o));
        for (Object o : (List<Object>) m.get("y")) v.y.add(ints((List<Object>) o));
        return v;
    }

    static List<int[][]> rowsFromJson(List<Object> list) {
        List<int[][]> out = new ArrayList<>();
        for (Object o : list) {
            @SuppressWarnings("unchecked") List<Object> pair = (List<Object>) o;
            @SuppressWarnings("unchecked") int[] x = ints((List<Object>) pair.get(0));
            @SuppressWarnings("unchecked") int[] y = ints((List<Object>) pair.get(1));
            out.add(new int[][]{x, y});
        }
        return out;
    }

    static int[] ints(List<Object> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = Json.toInt(l.get(i));
        return a;
    }

    static List<Object> rowsToJson(List<int[][]> rows) {
        List<Object> out = new ArrayList<>();
        for (int[][] r : rows) out.add(Arrays.asList(r[0], r[1]));
        return out;
    }

    // ------------------------------------------------------------------ the teach job

    /**
     * Teaches the brain `base` with the pairs file. Continues an unfinished teach run of the same
     * base if there is one. Returns the new brain's name.
     */
    @SuppressWarnings("unchecked")
    public static String run(Library lib, String base, String fileName, byte[] raw, Controls controls, Listener say) throws IOException {
        controls.reset();
        Par.setThreads(lib.settings.getInt("threads") > 0 ? lib.settings.getInt("threads") : Runtime.getRuntime().availableProcessors());
        File baseZip = lib.zipFile(base);
        if (!baseZip.exists()) throw new UserError("There is no brain called " + base + "; load or train one first.");
        String name = null;
        for (String n : lib.unfinished()) {
            Map<String, Object> r = lib.runInfo(n);
            if ("teach".equals(r.get("kind")) && base.equals(r.get("base")) && fileName.equals(r.get("teach_file"))) { name = n; break; }
        }
        Map<String, Object> info;
        File dir, work;
        long t0 = System.currentTimeMillis();
        if (name == null) {
            say.line("[1/3] Reading " + fileName + " ...");
            Pairs p = parse(fileName, raw);
            say.line(String.format(Locale.US, "  Read %,d question and answer pairs.", p.pairs.size()));
            for (int i = 0; i < Math.min(10, p.skipped.size()); i++) say.line("  Skipped " + p.skipped.get(i));
            if (p.skipped.size() > 10) say.line("  ... and " + (p.skipped.size() - 10) + " more skipped lines.");
            if (p.pairs.size() < 2) throw new UserError("The file has fewer than 2 usable question and answer pairs; see the example file for the format.");
            name = base + "-chat";
            for (int i = 2; lib.nameTaken(name); i++) name = base + "-chat-" + i;
            say.line("The taught brain will be saved as " + name + "; " + base + " stays unchanged.");
            say.line("[2/3] Preparing ...");
            dir = lib.runDir(name);
            work = new File(dir, "work");
            work.mkdirs();
            // The base weights: the full-precision checkpoint if it still exists, otherwise the zip.
            Model model;
            String tokJson, from;
            Map<String, Object> baseInfo = lib.runInfo(base);
            Checkpoint baseStore = new Checkpoint(new File(lib.runDir(base), "checkpoints"));
            BrainZip.Loaded loaded = BrainZip.read(baseZip);
            tokJson = loaded.tokenizerJson;
            model = loaded.model;
            from = "the brain file of " + base;
            File bestFile = baseStore.best().exists() ? baseStore.best() : baseStore.latest();
            if (baseInfo != null && bestFile.exists()) {
                try {
                    Checkpoint.load(bestFile, model, false);
                    from = "the full-precision checkpoint of " + base;
                } catch (IOException | RuntimeException e) {
                    model = BrainZip.read(baseZip).model;
                }
            }
            Tokenizer tok = Tokenizer.fromJson(tokJson);
            Files2.writeAtomic(new File(work, "tokenizer.json"), tokJson.getBytes("UTF-8"));
            List<int[][]> rows = new ArrayList<>();
            for (String[] pr : p.pairs) rows.add(encodePair(tok, pr[0], pr[1], model.cfg.context));
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) order.add(i);
            Collections.shuffle(order, new Random(lib.settings.getInt("seed")));
            int nVal = rows.size() >= 10 ? Math.max(1, rows.size() / 10) : 0;
            List<int[][]> train = new ArrayList<>(), val = new ArrayList<>();
            for (int i = 0; i < order.size(); i++) (i < nVal ? val : train).add(rows.get(order.get(i)));
            int T = 1;
            for (int[][] r : rows) T = Math.max(T, r[0].length);
            ValSet vs = toVal(val.isEmpty() ? train : val, T);
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("T", T);
            List<Object> vx = new ArrayList<>(), vy = new ArrayList<>();
            for (int i = 0; i < vs.size(); i++) { vx.add(vs.x.get(i)); vy.add(vs.y.get(i)); }
            vm.put("x", vx); vm.put("y", vy);
            Files2.writeJson(new File(work, "teach_val.json"), vm);
            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("T", T);
            tr.put("rows", rowsToJson(train));
            Files2.writeJson(new File(work, "teach_rows.json"), tr);

            String size = model.cfg.sizeName();
            Plan plan = new Plan();
            plan.seqLen = T;
            plan.microBatch = Math.min(8, train.size());
            plan.accum = 1;
            plan.stepsPerPass = (train.size() + plan.microBatch - 1) / plan.microBatch;
            plan.maxPasses = (int) Math.max(3, Math.min(30, Math.round(150.0 / plan.stepsPerPass)));
            plan.totalSteps = plan.stepsPerPass * plan.maxPasses;
            plan.peakLr = 0.3 * Plan.peakLr(size);
            plan.warmupSteps = Math.max(1, Math.round(0.02 * plan.totalSteps));
            plan.valInterval = plan.stepsPerPass;
            plan.patience = lib.settings.getInt("patience");
            info = new LinkedHashMap<>();
            info.put("name", name); info.put("kind", "teach"); info.put("status", "training");
            info.put("created", Library.now()); info.put("base", base); info.put("teach_file", fileName);
            info.put("teach_pairs", p.pairs.size()); info.put("size", size); info.put("seed", (long) lib.settings.getInt("seed"));
            info.put("plan", plan.toMap()); info.put("export_pending", false);
            lib.saveRunInfo(name, info);
            // The starting weights become the first checkpoint, so a stop before step 1 loses nothing.
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("config", model.cfg.toMap());
            Files2.writeAtomic(new File(work, "base_from.txt"), from.getBytes("UTF-8"));
            Checkpoint start = new Checkpoint(new File(work, "start"));
            start.saveBest(model, h);
            say.line(String.format(Locale.US, "[2/3] done in %s: %,d pairs to learn from, %,d kept aside to check; %d passes, %,d steps",
                    Fmt.seconds((System.currentTimeMillis() - t0) / 1000.0), train.size(), val.size(), plan.maxPasses, plan.totalSteps));
        } else {
            info = lib.runInfo(name);
            say.line("Continuing unfinished teaching of " + name + " (" + lib.percentDone(name) + "%).");
        }
        dir = lib.runDir(name);
        work = new File(dir, "work");
        Plan plan = Plan.fromMap((Map<String, Object>) info.get("plan"));
        Map<String, Object> tr = Files2.readJson(new File(work, "teach_rows.json"));
        List<int[][]> train = rowsFromJson((List<Object>) tr.get("rows"));
        ValSet vs = valFromFile(new File(work, "teach_val.json"));
        Tokenizer tok = Tokenizer.fromJson(Files2.readText(new File(work, "tokenizer.json")));
        Rows rows = new Rows(train, plan.seqLen, Json.toLong(info.get("seed")));
        Checkpoint startCk = new Checkpoint(new File(work, "start"));
        Map<String, Object> sh = Checkpoint.header(startCk.best());
        Model model = new Model(Config.fromMap((Map<String, Object>) sh.get("config")));
        Checkpoint.load(startCk.best(), model, true);
        Map<String, Object> tinfo = new LinkedHashMap<>();
        tinfo.put("name", name); tinfo.put("size", info.get("size")); tinfo.put("params", model.parameterCount());
        tinfo.put("tokens_per_word", 1.3); tinfo.put("text_words", 0);
        final String sampleQ = "Hello! How are you?";
        Trainer trn = new Trainer(model, plan, rows, vs, new Checkpoint(new File(dir, "checkpoints")), controls, say, tinfo,
                m -> sampleAnswer(m, tok, sampleQ));
        trn.autosaveMinutes = lib.settings.get("autosave_minutes");
        trn.logFile = new File(dir, "log.csv");
        if (new Checkpoint(new File(dir, "checkpoints")).any()) trn.restore();
        say.line("[3/3] Teaching, starting from " + Files2.readText(new File(work, "base_from.txt")) + " ...");
        say.line("Sample question for the live screen: \"" + sampleQ + "\"");
        say.line("Starting. Press Stop to stop and save, Pause to pause, Save to save now.");
        String reason;
        try { reason = trn.run(); } finally { trn.closeLog(); }
        boolean done = reason.equals("finished") || reason.equals("early_stop");
        if (reason.equals("finished")) say.line(String.format(Locale.US, "Training finished: all passes are done. Best validation loss %.3f at step %,d.", trn.state.bestVal, trn.state.bestStep));
        if (reason.equals("early_stop")) say.line(String.format(Locale.US, "Training finished: validation loss stopped improving. Best validation loss %.3f at step %,d.", trn.state.bestVal, trn.state.bestStep));
        info.put("status", done ? "finished" : "stopped");
        info.put("export_pending", true);
        lib.saveRunInfo(name, info);
        if (reason.equals("fast_stop")) {
            say.line("Fast stop: saved only; the brain file will be made the next time MyBrain opens.");
            return name;
        }
        Exporter.export(lib, name, done, lib.settings.getInt("bits"), say);
        info.put("export_pending", false);
        lib.saveRunInfo(name, info);
        say.line(done ? "Open Chat to talk to " + name + "." : "Press Teach to continue, or Chat to talk to it.");
        return name;
    }

    static String sampleAnswer(Model m, Tokenizer tok, String q) {
        Generator g = new Generator(m, 12345);
        List<Integer> prompt = new ArrayList<>();
        prompt.add(Tokenizer.USER);
        for (int t : tok.encode(q)) prompt.add(t);
        prompt.add(Tokenizer.END);
        prompt.add(Tokenizer.BRAIN);
        IntList out = new IntList(32);
        g.generate(prompt, 32, 0.8, 0.95, 1.1, Talk.STOP, t -> { out.add(t); return true; });
        return tok.decode(out.toArray()).replace('\n', ' ').trim();
    }
}
