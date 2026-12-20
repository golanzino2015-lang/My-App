package com.mybrain.engine;

import java.io.*;
import java.util.*;

/**
 * The training loop. Runs on one thread; the screen only sets flags in Controls, which are
 * checked between steps. Saves checkpoints so training can always continue.
 */
public final class Trainer {
    /** Makes a short sample text from the current brain (for the live screen). */
    public interface Sampler { String sample(Model m); }

    /** Everything about the training progress that goes into a checkpoint. */
    public static final class State {
        public long step, tokensSeen, bestStep;
        public double bestVal = Double.NaN, lastVal = Double.NaN, firstVal = Double.NaN, lastTrainLoss = Double.NaN;
        public int badChecks, nanRestarts;
        public double lrScale = 1.0, trainSeconds, runSeconds;
        public final ArrayDeque<Double> recent = new ArrayDeque<>();

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("step", step); m.put("tokens_seen", tokensSeen); m.put("best_step", bestStep);
            m.put("best_val", bestVal); m.put("last_val", lastVal); m.put("first_val", firstVal);
            m.put("last_train_loss", lastTrainLoss); m.put("bad_checks", badChecks); m.put("nan_restarts", nanRestarts);
            m.put("lr_scale", lrScale); m.put("train_seconds", trainSeconds); m.put("run_seconds", runSeconds);
            m.put("recent", new ArrayList<Object>(recent));
            return m;
        }

        @SuppressWarnings("unchecked")
        static State fromMap(Map<String, Object> m) {
            State s = new State();
            s.step = Json.toLong(m.get("step")); s.tokensSeen = Json.toLong(m.get("tokens_seen"));
            s.bestStep = Json.toLong(m.get("best_step"));
            s.bestVal = d(m.get("best_val")); s.lastVal = d(m.get("last_val")); s.firstVal = d(m.get("first_val"));
            s.lastTrainLoss = d(m.get("last_train_loss"));
            s.badChecks = Json.toInt(m.get("bad_checks")); s.nanRestarts = Json.toInt(m.get("nan_restarts"));
            s.lrScale = Json.toDouble(m.get("lr_scale")); s.trainSeconds = Json.toDouble(m.get("train_seconds"));
            s.runSeconds = Json.toDouble(m.get("run_seconds"));
            Object r = m.get("recent");
            if (r instanceof List) for (Object o : (List<Object>) r) s.recent.add(d(o));
            return s;
        }

        private static double d(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : Double.NaN; }
    }

    public final Model model;
    public final Plan plan;
    public State state = new State();
    private final Batches train;
    private final ValSet val;
    private final Checkpoint store;
    private final Controls controls;
    private final Listener say;
    private final Map<String, Object> info;   // name, size, params, tokens_per_word, text_words, ...
    private final Sampler sampler;
    public double autosaveMinutes = 5, hoursLimit = 0;
    /** Only for tests: called after each step with its number, and before each step's work. */
    public static volatile java.util.function.LongConsumer afterStepForTests;
    public static volatile Runnable beforeStepForTests;

    private long lastSave = System.currentTimeMillis(), lastStatus;
    private String lastSample = "";
    private final ArrayDeque<double[]> speed = new ArrayDeque<>();   // {seconds, tokens} of recent steps

    public Trainer(Model model, Plan plan, Batches train, ValSet val, Checkpoint store, Controls controls,
                   Listener say, Map<String, Object> info, Sampler sampler) {
        this.model = model; this.plan = plan; this.train = train; this.val = val; this.store = store;
        this.controls = controls; this.say = say; this.info = info; this.sampler = sampler;
    }

    // ------------------------------------------------------------------ saving

    Map<String, Object> header() {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("config", model.cfg.toMap());
        h.put("plan", plan.toMap());
        h.put("state", state.toMap());
        h.put("data", train.state());
        h.put("info", info);
        return h;
    }

    public void save() throws IOException {
        store.saveFull(model, header());
        lastSave = System.currentTimeMillis();
    }

    /** Continues from the newest good checkpoint. Returns false if there is none. */
    @SuppressWarnings("unchecked")
    public boolean restore() {
        Map<String, Object> h = store.loadNewest(model, true, say);
        if (h == null) return false;
        state = State.fromMap((Map<String, Object>) h.get("state"));
        Plan p = Plan.fromMap((Map<String, Object>) h.get("plan"));
        plan.microBatch = p.microBatch; plan.accum = p.accum;    // a halved batch (after out-of-memory) stays halved
        train.setState((Map<String, Object>) h.get("data"));
        return true;
    }

    // ------------------------------------------------------------------ the loop

    /** Trains until done. Returns why it ended: finished, early_stop, stopped, fast_stop, hours, unstable. */
    public String run() throws IOException {
        int T = plan.seqLen;
        long runStart = System.currentTimeMillis();
        double runAtStart = state.runSeconds;
        if (Double.isNaN(state.firstVal)) {
            state.firstVal = val.loss(model, plan.microBatch);
            state.lastVal = state.firstVal;
        }
        while (state.step < plan.totalSteps) {
            // Flags from the screen, checked between steps.
            if (controls.stop) { save(); return controls.fastStop ? "fast_stop" : "stopped"; }
            if (controls.pause) {
                double ranSoFar = state.runSeconds;
                long pauseStart = System.currentTimeMillis();
                say.line("Paused: the phone's processor is idle. Press Continue to go on.");
                while (controls.pause && !controls.stop) {
                    status(true, true);
                    try { Thread.sleep(150); } catch (InterruptedException e) { Thread.currentThread().interrupt(); controls.stop = true; }
                }
                runStart += System.currentTimeMillis() - pauseStart;   // paused time is not counted
                state.runSeconds = ranSoFar;
                if (controls.stop) continue;
                say.line("Continuing.");
            }
            if (controls.saveNow) { controls.saveNow = false; save(); say.line(String.format(Locale.US, "Checkpoint saved (step %,d)", state.step)); }
            if (controls.sampleNow) { controls.sampleNow = false; makeSample(true); }

            long t0 = System.nanoTime();
            double loss = trainStep(T);
            double sec = (System.nanoTime() - t0) / 1e9;
            state.step++;
            state.tokensSeen += plan.tokensPerStep();
            state.trainSeconds += sec;
            state.runSeconds = runAtStart + (System.currentTimeMillis() - runStart) / 1000.0;
            speed.add(new double[]{sec, plan.tokensPerStep()});
            while (speed.size() > 20) speed.removeFirst();

            String bad = health(loss);
            if (bad != null) {
                if (!rollBack(bad)) return "unstable";
                runStart = System.currentTimeMillis();
                runAtStart = state.runSeconds;
                continue;
            }
            state.lastTrainLoss = loss;
            state.recent.add(loss);
            while (state.recent.size() > 50) state.recent.removeFirst();
            log(loss, Double.NaN, sec);
            if (afterStepForTests != null) afterStepForTests.accept(state.step);

            boolean last = state.step >= plan.totalSteps;
            if (state.step % plan.valInterval == 0 || last) {
                double v = val.loss(model, plan.microBatch);
                state.lastVal = v;
                logVal(v);
                if (Double.isNaN(state.bestVal) || v < state.bestVal) {
                    state.bestVal = v;
                    state.bestStep = state.step;
                    state.badChecks = 0;
                    store.saveBest(model, header());
                    save();
                } else {
                    state.badChecks++;
                    if (state.badChecks >= plan.patience) { save(); return "early_stop"; }
                }
                if (state.step % (plan.valInterval * 5) == 0) makeSample(false);
            }
            if (System.currentTimeMillis() - lastSave > autosaveMinutes * 60_000) save();
            if (hoursLimit > 0 && state.runSeconds >= hoursLimit * 3600) { save(); return "hours"; }
            status(false, false);
        }
        save();
        return "finished";
    }

    /** One optimizer step: accum micro-batches, clip, AdamW. Halves the micro-batch on out-of-memory. */
    private double trainStep(int T) {
        while (true) {
            Map<String, Object> before = train.state();
            try {
                if (beforeStepForTests != null) beforeStepForTests.run();
                model.zeroGrads();
                double total = 0;
                int B = plan.microBatch;
                int[] x = new int[B * T], y = new int[B * T];
                for (int a = 0; a < plan.accum; a++) {
                    train.next(x, y, B, T);
                    total += model.lossAndGrad(x, y, B, T, 1f / plan.accum);
                }
                double loss = total / plan.accum;
                if (!Double.isFinite(loss)) return loss;
                double gnorm = model.clipGrads(plan.gradClip);
                if (!Double.isFinite(gnorm)) return Double.NaN;
                double lr = plan.peakLr * state.lrScale * plan.lrFactor(state.step);
                model.adamw(lr, plan.weightDecay, 0.9, 0.95, 1e-8, state.step + 1);
                return loss;
            } catch (OutOfMemoryError e) {
                model.releaseWork();
                System.gc();
                if (plan.microBatch <= 1) throw new UserError("The phone ran out of memory even with the smallest batch; close other apps or choose a smaller brain.");
                train.setState(before);
                plan.microBatch /= 2;
                plan.accum *= 2;
                say.line(String.format(Locale.US, "Out of memory: batch halved to %d (with %d accumulation steps, same total batch).", plan.microBatch, plan.accum));
            }
        }
    }

    /** Returns a reason if the loss is NaN or suddenly exploded. */
    private String health(double loss) {
        if (!Double.isFinite(loss)) return "the loss became NaN";
        if (state.step > plan.warmupSteps && state.recent.size() >= 20) {
            List<Double> r = new ArrayList<>(state.recent);
            Collections.sort(r);
            double med = r.get(r.size() / 2);
            if (loss > Math.max(2 * med, med + 2)) return String.format(Locale.US, "the loss jumped from about %.2f to %.2f", med, loss);
        }
        return null;
    }

    /** Back to the last good checkpoint with half the learning rate. After 3 times, gives up. */
    @SuppressWarnings("unchecked")
    private boolean rollBack(String reason) {
        int restarts = state.nanRestarts + 1;
        if (restarts > 3) {
            say.line("Training is unstable (" + reason + ") even after halving the learning rate 3 times; it was stopped. Try a smaller brain or more text.");
            return false;
        }
        double scale = state.lrScale * 0.5;
        Map<String, Object> h = store.loadNewest(model, true, say);
        if (h == null) {
            say.line("Training became unstable (" + reason + ") before any checkpoint was saved; start again with /train new.");
            return false;
        }
        state = State.fromMap((Map<String, Object>) h.get("state"));
        train.setState((Map<String, Object>) h.get("data"));
        state.nanRestarts = restarts;
        state.lrScale = scale;
        say.line(String.format(Locale.US, "Problem: %s. Went back to step %,d and halved the learning rate (%d of 3).", reason, state.step, restarts));
        return true;
    }

    private void makeSample(boolean announce) {
        if (sampler == null) return;
        try {
            lastSample = sampler.sample(model);
            if (announce) say.line("Sample: \"" + lastSample + "\"");
        } catch (RuntimeException e) {
            lastSample = "";
        }
    }

    // ------------------------------------------------------------------ screen and log

    private PrintWriter logOut;
    public File logFile;

    private void log(double loss, double v, double sec) {
        if (logFile == null) return;
        try {
            if (logOut == null) {
                boolean fresh = !logFile.exists();
                logOut = new PrintWriter(new BufferedWriter(new FileWriter(logFile, true)));
                if (fresh) logOut.println("step,train_seconds,tokens_seen,words_seen,train_loss,val_loss,learning_rate,tokens_per_second,micro_batch,accum");
            }
            double tpw = tokensPerWord();
            logOut.printf(Locale.US, "%d,%.1f,%d,%d,%.5f,%s,%.3e,%.1f,%d,%d%n", state.step, state.trainSeconds, state.tokensSeen,
                    (long) (state.tokensSeen / tpw), loss, Double.isNaN(v) ? "" : String.format(Locale.US, "%.5f", v),
                    plan.peakLr * state.lrScale * plan.lrFactor(state.step - 1), plan.tokensPerStep() / Math.max(1e-9, sec),
                    plan.microBatch, plan.accum);
            if (state.step % 50 == 0) logOut.flush();
        } catch (IOException e) {
            logFile = null;
        }
    }

    private void logVal(double v) {
        if (logOut == null) return;
        logOut.printf(Locale.US, "%d,%.1f,%d,%d,,%.5f,,,,%n", state.step, state.trainSeconds, state.tokensSeen,
                (long) (state.tokensSeen / tokensPerWord()), v);
        logOut.flush();
    }

    public void closeLog() { if (logOut != null) { logOut.close(); logOut = null; } }

    private double tokensPerWord() {
        Object o = info.get("tokens_per_word");
        return o instanceof Number && ((Number) o).doubleValue() > 0 ? ((Number) o).doubleValue() : 1.3;
    }

    public double tokensPerSecond() {
        double s = 0, t = 0;
        for (double[] e : speed) { s += e[0]; t += e[1]; }
        return s > 0 ? t / s : 0;
    }

    private String trend() {
        int n = state.recent.size();
        if (n < 20) return "measuring";
        List<Double> r = new ArrayList<>(state.recent);
        double a = 0, b = 0;
        for (int i = 0; i < n / 2; i++) a += r.get(i);
        for (int i = n / 2; i < n; i++) b += r.get(i);
        a /= n / 2; b /= (n - n / 2);
        if (b < a - 0.01) return "falling";
        if (b > a + 0.01) return "rising";
        return "flat";
    }

    /** Builds the live numbers and hands them to the screen (at most 4 times per second). */
    public void status(boolean force, boolean paused) {
        long now = System.currentTimeMillis();
        if (!force && now - lastStatus < 250) return;
        lastStatus = now;
        say.status(snapshot(paused));
    }

    public TrainStatus snapshot(boolean paused) {
        TrainStatus s = new TrainStatus();
        s.name = String.valueOf(info.get("name"));
        s.size = String.valueOf(info.get("size"));
        s.params = model.parameterCount();
        s.step = state.step;
        s.totalSteps = plan.totalSteps;
        double tpw = tokensPerWord();
        s.wordsLearned = (long) (state.tokensSeen / tpw);
        s.wordsPlanned = (long) (plan.totalSteps * plan.tokensPerStep() / tpw);
        Object tw = info.get("text_words");
        s.textWords = tw instanceof Number ? ((Number) tw).longValue() : 0;
        s.pass = Math.min(plan.maxPasses, train.pass() + 1);
        s.maxPasses = plan.maxPasses;
        s.runSeconds = state.runSeconds;
        s.tokensPerSecond = tokensPerSecond();
        s.wordsPerSecond = s.tokensPerSecond / tpw;
        if (s.tokensPerSecond > 0) s.secondsLeft = (plan.totalSteps - state.step) * plan.tokensPerStep() / s.tokensPerSecond;
        s.trainLoss = state.lastTrainLoss;
        s.valLoss = state.lastVal;
        s.bestVal = state.bestVal;
        s.bestStep = state.bestStep;
        s.lastSaveMillis = lastSave;
        s.trend = trend();
        s.sample = lastSample;
        Runtime rt = Runtime.getRuntime();
        s.memoryUsed = rt.totalMemory() - rt.freeMemory();
        s.memoryMax = rt.maxMemory();
        s.paused = paused;
        s.phase = paused ? "Paused" : "Training";
        return s;
    }
}
