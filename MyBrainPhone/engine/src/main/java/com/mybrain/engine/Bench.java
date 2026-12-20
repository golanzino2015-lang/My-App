package com.mybrain.engine;

import java.util.Locale;

/** Measures real training speed for each size that fits, with random tokens. */
public final class Bench {
    private Bench() {}

    public static final class Result {
        public String size;
        public long params;
        public int batch;
        public double tokensPerSecond;
        public boolean fits;
    }

    public static Result measure(String size, double seconds, Controls controls) {
        Result r = new Result();
        r.size = size;
        Config cfg = Config.forSize(size);
        r.params = cfg.parameters();
        long budget = (long) (Runtime.getRuntime().maxMemory() * 0.6) - 16L * cfg.parameters() - (48L << 20);
        int T = cfg.context, B = 1;
        while (B * 2 * T <= 4096 && Model.workBytes(cfg, B * 2, T) < budget) B *= 2;
        if (Model.workBytes(cfg, B, T) > budget) { r.fits = false; return r; }
        r.fits = true;
        r.batch = B;
        Model m = new Model(cfg);
        m.initRandom(1);
        Rng rng = new Rng(2);
        int[] x = new int[B * T], y = new int[B * T];
        for (int i = 0; i < x.length; i++) { x[i] = 4 + rng.nextInt(cfg.vocabSize - 4); y[i] = 4 + rng.nextInt(cfg.vocabSize - 4); }
        m.zeroGrads();
        m.lossAndGrad(x, y, B, T, 1f);          // warm-up
        long start = System.nanoTime(), tokens = 0;
        int steps = 0;
        while (steps < 30 && (System.nanoTime() - start < seconds * 1e9 || steps < 2)) {
            if (controls != null && controls.stop) break;
            m.zeroGrads();
            m.lossAndGrad(x, y, B, T, 1f);
            m.adamw(1e-6, 0, 0.9, 0.95, 1e-8, steps + 1);
            tokens += (long) B * T;
            steps++;
        }
        r.tokensPerSecond = tokens / ((System.nanoTime() - start) / 1e9);
        m.releaseWork();
        return r;
    }

    public static String line(Result r, long words, double tokensPerWord) {
        if (!r.fits) return String.format(Locale.US, "%-6s does not fit in the memory MyBrain gets on this phone", r.size);
        double pass = words * tokensPerWord / r.tokensPerSecond;
        return String.format(Locale.US, "%-6s %,11d params  batch %2d  %,7.0f tokens/s  %s words: 1 pass %s, 3 passes %s (estimate)",
                r.size, r.params, r.batch, r.tokensPerSecond, Fmt.count(words), Fmt.clock(pass), Fmt.clock(3 * pass));
    }
}
