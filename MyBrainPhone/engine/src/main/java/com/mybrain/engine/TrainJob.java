package com.mybrain.engine;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * The whole "Train" button, in order:
 *   1 check the phone, 2 get the text, 3 make the tokenizer, 4 choose the size,
 *   5 measure the speed, 6 train; then save the small brain file.
 * Every stage can be stopped and continued later without repeating finished work.
 */
public final class TrainJob {
    /** What the user chose. All optional. */
    public static final class Options {
        public String size = "auto";      // auto, tiny, small
        public long words = 5_000_000;
        public double hours = 0;
        public String name;
        public boolean startNew;
    }

    public static final String[] TRAIN_SIZES = {"tiny", "small"};

    private final Library lib;
    private final Controls controls;
    private final Listener say;
    public List<TextStage.OwnFile> ownFiles = new ArrayList<>();
    public String datasetUrl, datasetApi;    // only for tests

    public TrainJob(Library lib, Controls controls, Listener say) {
        this.lib = lib;
        this.controls = controls;
        this.say = say;
    }

    private long t0;
    private int stageNo;

    private void begin(int n, String text) {
        stageNo = n;
        t0 = System.currentTimeMillis();
        say.line("[" + n + "/6] " + text + " ...");
    }

    private void end(String text) {
        say.line(String.format(Locale.US, "[%d/6] done in %s: %s", stageNo, Fmt.seconds((System.currentTimeMillis() - t0) / 1000.0), text));
    }

    /** Runs or continues a training. Returns the run name. */
    @SuppressWarnings("unchecked")
    public String run(Options o) throws IOException {
        controls.reset();
        Par.setThreads(lib.settings.getInt("threads") > 0 ? lib.settings.getInt("threads") : Runtime.getRuntime().availableProcessors());
        String name = selectRun(o);
        Map<String, Object> info = lib.runInfo(name);
        File dir = lib.runDir(name), work = new File(dir, "work");
        work.mkdirs();
        long seed = Json.toLong(info.get("seed"));
        Map<String, Object> opts = (Map<String, Object>) info.get("options");
        long targetWords = Json.toLong(opts.get("words"));
        try {
            // 1. Check the phone.
            begin(1, "Checking your phone");
            Runtime rt = Runtime.getRuntime();
            long freeDisk = lib.root.getUsableSpace();
            say.line(String.format(Locale.US, "  Processor: %d cores. Memory for MyBrain: %s. Free storage: %s.",
                    rt.availableProcessors(), Fmt.bytes(rt.maxMemory()), Fmt.bytes(freeDisk)));
            String sizeGuess = "auto".equals(opts.get("size")) ? "small" : String.valueOf(opts.get("size"));
            long need = diskNeeded(Config.forSize(sizeGuess), targetWords);
            if (freeDisk < need) {
                throw new UserError(String.format(Locale.US, "There is not enough free storage: about %s is needed and %s is free; free up space or use fewer words.",
                        Fmt.bytes(need), Fmt.bytes(freeDisk)));
            }
            end(String.format(Locale.US, "enough storage (about %s needed, estimate)", Fmt.bytes(need)));
            controls.checkStop();

            // 2. Get the text.
            begin(2, "Getting the text");
            TextStage text = new TextStage(work, controls, say);
            if (datasetUrl != null) text.datasetUrl = datasetUrl;
            if (datasetApi != null) text.datasetApi = datasetApi;
            Map<String, Object> tp = text.run(targetWords, ownFiles);
            Files2.writeAtomic(new File(dir, "DATA_SOURCES.md"), TextStage.dataSourcesMarkdown(tp).getBytes("UTF-8"));
            end(String.format(Locale.US, "%,d words in %,d documents; %,d duplicates and %,d nearly empty documents removed",
                    Json.toLong(tp.get("words")), Json.toLong(tp.get("docs")), Json.toLong(tp.get("duplicates")), Json.toLong(tp.get("empty"))));

            // 3. Tokenizer and tokens. The vocabulary depends on the size, so the size is fixed first.
            String size = chooseAndRemember(name, info, String.valueOf(opts.get("size")), Json.toLong(tp.get("words")));
            Config cfg = Config.forSize(size);
            begin(3, "Making the tokenizer and turning text into tokens");
            TokenStage tokens = new TokenStage(work, controls, say);
            Map<String, Object> tm = tokens.run(cfg.vocabSize, seed);
            end(String.format(Locale.US, "%,d training tokens, %,d validation tokens, %.2f tokens per word; decoding a sample gave back the same text",
                    Json.toLong(tm.get("train_tokens")), Json.toLong(tm.get("val_tokens")), Json.toDouble(tm.get("tokens_per_word"))));
            controls.checkStop();

            // 4. Size.
            begin(4, "Choosing the brain size");
            say.line("  " + info.get("size_reason"));
            long trainTokens = Json.toLong(tm.get("train_tokens"));
            if (!"auto".equals(opts.get("size")) && cfg.parameters() > trainTokens)
                say.line(String.format(Locale.US, "  Warning: a %s brain has more parameters (%,d) than your text has tokens (%,d), so it will likely memorize instead of learn; more words would help.",
                        size, cfg.parameters(), trainTokens));
            end(String.format(Locale.US, "%s, %,d parameters", size, cfg.parameters()));

            // 5. Measure.
            Model model = new Model(cfg);
            Checkpoint store = new Checkpoint(new File(dir, "checkpoints"));
            Batches.Stream stream = new Batches.Stream(new File(work, "train.bin"), new File(work, "train_docs.bin"), seed);
            Plan plan;
            if (info.get("plan") instanceof Map) {
                plan = Plan.fromMap((Map<String, Object>) info.get("plan"));
                say.line(String.format(Locale.US, "[5/6] Speed was measured earlier: %,.0f tokens per second.", Json.num(info, "tokens_per_second", 0)));
            } else {
                begin(5, "Measuring the real training speed");
                plan = makePlan(cfg, size, trainTokens);
                model.initRandom(seed);
                double tps = measure(model, plan, stream);
                stream.setState(new Batches.Stream(new File(work, "train.bin"), new File(work, "train_docs.bin"), seed).state());
                info.put("plan", plan.toMap());
                info.put("tokens_per_second", tps);
                lib.saveRunInfo(name, info);
                end(String.format(Locale.US, "batch %d x %d tokens, %d accumulation step%s, %,d steps for %d passes",
                        plan.microBatch, plan.seqLen, plan.accum, plan.accum > 1 ? "s" : "", plan.totalSteps, plan.maxPasses));
                double pass = plan.stepsPerPass * plan.tokensPerStep() / Math.max(1, tps);
                say.line(String.format(Locale.US, "Brain: %s, %,d parameters", size, cfg.parameters()));
                say.line(String.format(Locale.US, "Measured speed: %,.0f tokens per second", tps));
                say.line("One pass over your text: about " + Fmt.clock(pass) + " (estimate)");
                if (pass * plan.maxPasses > 24 * 3600)
                    say.line("  Warning: all " + plan.maxPasses + " passes would take more than a day (estimate); use fewer words or the tiny size for a quicker brain.");
            }
            controls.checkStop();

            // 6. Train.
            char[] valTokens = TokenStage.readTokens(new File(work, "val.bin"));
            int maxWindows = (int) Math.max(4, Math.min(256, 0.3 * plan.valInterval * plan.tokensPerStep() / plan.seqLen));
            ValSet val = ValSet.fromTokens(valTokens, plan.seqLen, maxWindows);
            Tokenizer tok = Tokenizer.fromJson(Files2.readText(new File(work, "tokenizer.json")));
            Map<String, Object> tinfo = new LinkedHashMap<>();
            tinfo.put("name", name); tinfo.put("size", size); tinfo.put("params", cfg.parameters());
            tinfo.put("tokens_per_word", tm.get("tokens_per_word")); tinfo.put("text_words", tm.get("train_words"));
            Trainer tr = new Trainer(model, plan, stream, val, store, controls, say, tinfo,
                    m -> Talk.sample(m, tok, "Once upon a time", 24));
            tr.autosaveMinutes = lib.settings.get("autosave_minutes");
            tr.logFile = new File(dir, "log.csv");
            if (store.any() && tr.restore()) {
                say.line(String.format(Locale.US, "[6/6] Continuing training from step %,d of %,d.", tr.state.step, plan.totalSteps));
            } else {
                model.initRandom(seed);
                for (Model.Param p : model.params) { Arrays.fill(p.m, 0f); Arrays.fill(p.v, 0f); }
                say.line("[6/6] Training ...");
            }
            double hours = Json.num(opts, "hours", 0);
            if (hours > 0) {
                tr.hoursLimit = Json.num(info, "hours_base", 0) + hours;
            }
            say.line("Starting. Press Stop to stop and save, Pause to pause, Save to save now.");
            info.put("status", "training");
            lib.saveRunInfo(name, info);
            String reason;
            try {
                reason = tr.run();
            } finally {
                tr.closeLog();
            }
            after(name, info, tr, reason, tok);
            return name;
        } catch (Tokenizer.StopRequested e) {
            say.line("Stopped while preparing; nothing finished was lost. Press Train to continue.");
            return name;
        }
    }

    /** Picks the run to continue, or makes a new one. */
    private String selectRun(Options o) throws IOException {
        if (o.name != null) Library.checkName(o.name);
        if (!o.startNew) {
            if (o.name != null && lib.runInfo(o.name) != null && !"finished".equals(lib.runInfo(o.name).get("status"))) {
                say.line("Continuing unfinished training of " + o.name + " (" + lib.percentDone(o.name) + "%).");
                return o.name;
            }
            List<String> un = lib.unfinished();
            if (o.name == null && !un.isEmpty()) {
                String n = un.get(0);
                Map<String, Object> r = lib.runInfo(n);
                if ("pretrain".equals(r.get("kind"))) {
                    say.line("Continuing unfinished training of " + n + " (" + lib.percentDone(n) + "%).");
                    return n;
                }
            }
        }
        String name = o.name != null ? o.name : lib.autoName("brain");
        if (lib.nameTaken(name)) throw new UserError("A brain called " + name + " already exists; choose another name or delete it first.");
        if (!"auto".equals(o.size) && !Arrays.asList(TRAIN_SIZES).contains(o.size))
            throw new UserError("On the phone the size can be auto, tiny or small.");
        if (o.words < 10_000) throw new UserError("Use at least 10,000 words of text.");
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", name);
        info.put("kind", "pretrain");
        info.put("status", "preparing");
        info.put("created", Library.now());
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("size", o.size); opts.put("words", o.words); opts.put("hours", o.hours);
        info.put("options", opts);
        info.put("seed", (long) lib.settings.getInt("seed"));
        info.put("export_pending", false);
        lib.saveRunInfo(name, info);
        say.line("New brain: " + name + ".");
        return name;
    }

    /** auto: small when there is enough text (about 1 token per parameter) and memory, else tiny. */
    private String chooseAndRemember(String name, Map<String, Object> info, String asked, long words) throws IOException {
        if (info.get("size") instanceof String) return (String) info.get("size");
        String size, why;
        if (!"auto".equals(asked)) {
            size = asked;
            why = size + ": the size you chose.";
        } else {
            Config small = Config.forSize("small");
            long tokens = (long) (words * 1.3);
            long mem = Runtime.getRuntime().maxMemory();
            boolean memOk = 16L * small.parameters() + Model.workBytes(small, 1, small.context) < mem * 0.6;
            if (tokens >= small.parameters() && memOk) {
                size = "small";
                why = "small: you have enough text (about " + Fmt.count(tokens) + " tokens, estimate) and memory for it.";
            } else {
                size = "tiny";
                why = !memOk ? "tiny: a small brain needs more memory than the phone gives MyBrain."
                        : "tiny: " + Fmt.count(words) + " words are not enough text for a small brain (about 7.7M words are needed).";
            }
        }
        info.put("size", size);
        info.put("size_reason", why);
        lib.saveRunInfo(name, info);
        return size;
    }

    static long diskNeeded(Config cfg, long words) {
        long tokens = (long) (words * 1.35);
        return words * 7 + tokens * 2 * 2 + 16L * cfg.parameters() * 2 + 4L * cfg.parameters() + (64L << 20);
    }

    /** Batch and steps: total batch tokens grow with the text, the micro-batch fits in memory. */
    Plan makePlan(Config cfg, String size, long trainTokens) {
        Plan p = new Plan();
        int T = cfg.context;
        long maxTotal = "tiny".equals(size) ? 32768 : 65536;
        long want = Math.min(maxTotal, Math.max(T, trainTokens / 500));
        int totalRows = (int) Math.max(1, want / T);
        long budget = (long) (Runtime.getRuntime().maxMemory() * 0.6) - 16L * cfg.parameters() - (48L << 20);
        int micro = 1;
        while (micro * 2 <= totalRows && micro * 2 * T <= 4096 && Model.workBytes(cfg, micro * 2, T) < budget) micro *= 2;
        if (Model.workBytes(cfg, micro, T) > budget)
            throw new UserError("The phone does not have enough memory for a " + size + " brain; close other apps or choose tiny.");
        p.microBatch = micro;
        p.accum = Math.max(1, Math.round((float) totalRows / micro));
        p.seqLen = T;
        p.maxPasses = lib.settings.getInt("max_passes");
        p.patience = lib.settings.getInt("patience");
        p.stepsPerPass = Math.max(1, trainTokens / p.tokensPerStep());
        p.totalSteps = p.stepsPerPass * p.maxPasses;
        p.peakLr = Plan.peakLr(size);
        p.warmupSteps = Math.max(1, Math.round(0.02 * p.totalSteps));
        p.valInterval = Math.max(1, p.stepsPerPass / 50);
        return p;
    }

    /** Real training steps on the real text: 1 warm-up step, then up to 30 steps or about 20 seconds. */
    static double measure(Model m, Plan p, Batches data) {
        int B = p.microBatch, T = p.seqLen;
        int[] x = new int[B * T], y = new int[B * T];
        data.next(x, y, B, T);
        m.zeroGrads();
        m.lossAndGrad(x, y, B, T, 1f);
        long tokens = 0, start = System.nanoTime();
        for (int i = 0; i < 30 * p.accum; i++) {
            data.next(x, y, B, T);
            m.lossAndGrad(x, y, B, T, 1f);
            tokens += (long) B * T;
            if ((i + 1) % p.accum == 0) m.adamw(1e-6, 0, 0.9, 0.95, 1e-8, 1);
            if (System.nanoTime() - start > 20e9 && i >= 2) break;
        }
        return tokens / ((System.nanoTime() - start) / 1e9);
    }

    // ------------------------------------------------------------------ after training

    private void after(String name, Map<String, Object> info, Trainer tr, String reason, Tokenizer tok) throws IOException {
        long t = System.currentTimeMillis();
        switch (reason) {
            case "finished": say.line(String.format(Locale.US, "Training finished: all %d planned passes are done. Best validation loss %.3f at step %,d.", tr.plan.maxPasses, tr.state.bestVal, tr.state.bestStep)); break;
            case "early_stop": say.line(String.format(Locale.US, "Training finished: validation loss stopped improving. Best validation loss %.3f at step %,d.", tr.state.bestVal, tr.state.bestStep)); break;
            case "hours": say.line("Time limit reached."); break;
            case "unstable": break;
            default: say.line(String.format(Locale.US, "Checkpoint saved (step %,d)", tr.state.step));
        }
        boolean done = reason.equals("finished") || reason.equals("early_stop");
        info.put("status", done ? "finished" : "stopped");
        info.put("hours_base", tr.state.runSeconds / 3600.0);
        if (reason.equals("fast_stop")) {
            info.put("export_pending", true);
            lib.saveRunInfo(name, info);
            say.line("Fast stop: saved only; the brain file will be made the next time MyBrain opens.");
            return;
        }
        info.put("export_pending", true);
        lib.saveRunInfo(name, info);
        Exporter.export(lib, name, done, lib.settings.getInt("bits"), say);
        info.put("export_pending", false);
        lib.saveRunInfo(name, info);
        if (!done) say.line(String.format(Locale.US, "Stopped, saved and exported in %.1f s.", (System.currentTimeMillis() - t) / 1000.0));
        say.line(done ? "Open Chat to talk to it, Teach to teach it answers, or Train new for another brain."
                : "Press Train to continue, or Chat to talk to it.");
    }
}
