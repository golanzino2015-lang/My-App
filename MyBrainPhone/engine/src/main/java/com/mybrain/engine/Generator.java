package com.mybrain.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Text generation with a KV cache: keys and values of earlier tokens are kept, so each new
 * token costs one pass of a single row instead of the whole sequence.
 */
public final class Generator {
    public interface TokenSink { boolean accept(int token); }   // return false to stop

    private final Model m;
    private final Config c;
    private final float[][] kCache, vCache;   // per layer: [context, C] (head h at columns h*D)
    private int length;                        // positions filled
    private final float[] x, h, qkv, att, tmp, g, u, logits, scores;
    private final Rng rng;

    public Generator(Model model, long seed) {
        this.m = model;
        this.c = model.cfg;
        int C = c.dim, F = c.ffnHidden();
        kCache = new float[c.nLayers][c.context * C];
        vCache = new float[c.nLayers][c.context * C];
        x = new float[C]; h = new float[C]; qkv = new float[3 * C]; att = new float[C]; tmp = new float[C];
        g = new float[F]; u = new float[F]; logits = new float[c.vocabSize]; scores = new float[c.context];
        rng = new Rng(seed);
    }

    public void reset() { length = 0; }

    public int length() { return length; }

    /** Feeds one token at the next position and returns the logits for the token after it. */
    public float[] step(int token) {
        if (length >= c.context) throw new IllegalStateException("context full");
        final int C = c.dim, F = c.ffnHidden(), H = c.nHeads, D = c.headDim(), pos = length;
        final float eps = (float) c.normEps, scale = (float) (1.0 / Math.sqrt(D));
        System.arraycopy(m.emb.w, token * C, x, 0, C);                          // x: [C]
        for (int l = 0; l < c.nLayers; l++) {
            Ops.rmsnorm(x, m.norm1[l].w, h, null, 1, C, eps);
            Ops.linear(h, m.qkv[l].w, qkv, 1, C, 3 * C);                        // [3C] = q | k | v
            for (int hh = 0; hh < H; hh++) {
                Ops.rotate(qkv, hh * D, D, pos, m.ropeCos, m.ropeSin, false);
                Ops.rotate(qkv, C + hh * D, D, pos, m.ropeCos, m.ropeSin, false);
            }
            float[] kc = kCache[l], vc = vCache[l];
            System.arraycopy(qkv, C, kc, pos * C, C);                           // store k, v at pos
            System.arraycopy(qkv, 2 * C, vc, pos * C, C);
            for (int hh = 0; hh < H; hh++) {                                    // attention over 0..pos
                int q = hh * D;
                float max = Float.NEGATIVE_INFINITY;
                for (int j = 0; j <= pos; j++) {
                    int kk = j * C + hh * D;
                    float s = 0;
                    for (int d = 0; d < D; d++) s += qkv[q + d] * kc[kk + d];
                    s *= scale;
                    scores[j] = s;
                    if (s > max) max = s;
                }
                double sum = 0;
                for (int j = 0; j <= pos; j++) { float e = (float) Math.exp(scores[j] - max); scores[j] = e; sum += e; }
                float inv = (float) (1.0 / sum);
                for (int d = 0; d < D; d++) att[hh * D + d] = 0f;
                for (int j = 0; j <= pos; j++) {
                    float p = scores[j] * inv;
                    int vv = j * C + hh * D;
                    for (int d = 0; d < D; d++) att[hh * D + d] += p * vc[vv + d];
                }
            }
            Ops.linear(att, m.proj[l].w, tmp, 1, C, C);
            for (int i = 0; i < C; i++) x[i] += tmp[i];
            Ops.rmsnorm(x, m.norm2[l].w, h, null, 1, C, eps);
            Ops.linear(h, m.gate[l].w, g, 1, C, F);
            Ops.linear(h, m.up[l].w, u, 1, C, F);
            for (int i = 0; i < F; i++) g[i] = Ops.silu(g[i]) * u[i];
            Ops.linear(g, m.down[l].w, tmp, 1, F, C);
            for (int i = 0; i < C; i++) x[i] += tmp[i];
        }
        Ops.rmsnorm(x, m.normF.w, h, null, 1, C, eps);
        Ops.linear(h, m.emb.w, logits, 1, C, c.vocabSize);                     // [V]
        length++;
        return logits;
    }

    /** Picks the next token: repetition penalty, temperature (0 = most likely), then top-p. */
    public int pick(float[] logitsIn, List<Integer> history, double temperature, double topP, double repetitionPenalty) {
        int V = logitsIn.length;
        float[] l = Arrays.copyOf(logitsIn, V);
        if (repetitionPenalty > 0 && repetitionPenalty != 1.0 && !history.isEmpty()) {
            boolean[] seen = new boolean[V];
            for (int t : history) if (t >= 0 && t < V) seen[t] = true;
            float rp = (float) repetitionPenalty;
            for (int i = 0; i < V; i++) if (seen[i]) l[i] = l[i] > 0 ? l[i] / rp : l[i] * rp;
        }
        if (temperature <= 0) {
            int best = 0;
            for (int i = 1; i < V; i++) if (l[i] > l[best]) best = i;
            return best;
        }
        float max = Float.NEGATIVE_INFINITY;
        for (float v : l) if (v > max) max = v;
        double[] p = new double[V];
        double sum = 0;
        for (int i = 0; i < V; i++) { p[i] = Math.exp((l[i] - max) / temperature); sum += p[i]; }
        for (int i = 0; i < V; i++) p[i] /= sum;
        if (topP > 0 && topP < 1.0) {
            Integer[] order = new Integer[V];
            for (int i = 0; i < V; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Double.compare(p[b], p[a]));
            double cum = 0;
            boolean dropping = false;
            for (int k = 0; k < V; k++) {
                int i = order[k];
                if (dropping) { p[i] = 0; continue; }
                cum += p[i];
                if (cum >= topP) dropping = true;   // keep the smallest set whose total reaches top_p
            }
        }
        double total = 0;
        for (double v : p) total += v;
        double r = rng.nextDouble() * total;
        for (int i = 0; i < V; i++) { r -= p[i]; if (r < 0) return i; }
        for (int i = V - 1; i >= 0; i--) if (p[i] > 0) return i;
        return 0;
    }

    /**
     * Continues `prompt` and hands each new token to sink, until a stop token, maxNew tokens,
     * or the sink returns false. When the context fills up, the newest half is kept and refilled.
     */
    public void generate(List<Integer> prompt, int maxNew, double temperature, double topP, double repetitionPenalty,
                         Set<Integer> stopIds, TokenSink sink) {
        int ctx = c.context;
        List<Integer> tokens = new ArrayList<>(prompt);
        int room = Math.max(1, Math.min(maxNew, ctx / 2));
        if (tokens.size() > ctx - room) tokens = new ArrayList<>(tokens.subList(tokens.size() - (ctx - room), tokens.size()));
        if (tokens.isEmpty()) throw new IllegalArgumentException("empty prompt");
        reset();
        float[] last = null;
        for (int t : tokens) last = step(t);
        int produced = 0;
        while (produced < maxNew) {
            List<Integer> hist = tokens.size() > ctx ? tokens.subList(tokens.size() - ctx, tokens.size()) : tokens;
            int next = pick(last, hist, temperature, topP, repetitionPenalty);
            produced++;
            if (stopIds != null && stopIds.contains(next)) return;
            tokens.add(next);
            if (!sink.accept(next)) return;
            if (length >= ctx) {
                // Keep the newest half: rotary positions are relative, so restarting them is fine.
                List<Integer> keep = new ArrayList<>(tokens.subList(tokens.size() - ctx / 2, tokens.size()));
                reset();
                for (int k = 0; k < keep.size(); k++) last = step(keep.get(k));
            } else {
                last = step(next);
            }
        }
    }
}
