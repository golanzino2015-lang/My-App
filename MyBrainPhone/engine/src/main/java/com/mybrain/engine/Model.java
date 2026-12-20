package com.mybrain.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The brain: a decoder-only transformer, the same design as the PC version.
 *
 * Token embedding (shared with the output layer), then per layer:
 *   x = x + Attention(RMSNorm(x))      causal self-attention with rotary positions
 *   x = x + SwiGLU(RMSNorm(x))         feed-forward
 * then a final RMSNorm and the output layer. No biases.
 *
 * Shape names used in the comments:
 *   B batch, T tokens per row, N = B*T rows, C width, H heads, D = C/H head width,
 *   F feed-forward width, V vocabulary size.
 *
 * Training (forward + backward) is written by hand here; there is no autograd.
 */
public final class Model {
    /** One weight tensor with its gradient and AdamW state. */
    public static final class Param {
        public final String name;
        public final int[] shape;
        public final float[] w, g, m, v;
        public final boolean decay;

        Param(String name, int... shape) {
            this.name = name;
            this.shape = shape;
            int n = 1;
            for (int s : shape) n *= s;
            w = new float[n]; g = new float[n]; m = new float[n]; v = new float[n];
            decay = shape.length >= 2;   // weight decay on matrices only
        }

        public int size() { return w.length; }
    }

    public final Config cfg;
    public final List<Param> params = new ArrayList<>();
    final Param emb, normF;
    final Param[] norm1, qkv, proj, norm2, gate, up, down;
    final float[] ropeCos, ropeSin;

    public Model(Config cfg) {
        this.cfg = cfg;
        int C = cfg.dim, F = cfg.ffnHidden(), L = cfg.nLayers;
        emb = add(new Param("tok_emb.weight", cfg.vocabSize, C));
        norm1 = new Param[L]; qkv = new Param[L]; proj = new Param[L];
        norm2 = new Param[L]; gate = new Param[L]; up = new Param[L]; down = new Param[L];
        for (int l = 0; l < L; l++) {
            String p = "blocks." + l + ".";
            norm1[l] = add(new Param(p + "norm1.weight", C));
            qkv[l] = add(new Param(p + "attn.qkv.weight", 3 * C, C));
            proj[l] = add(new Param(p + "attn.proj.weight", C, C));
            norm2[l] = add(new Param(p + "norm2.weight", C));
            gate[l] = add(new Param(p + "ffn.gate.weight", F, C));
            up[l] = add(new Param(p + "ffn.up.weight", F, C));
            down[l] = add(new Param(p + "ffn.down.weight", C, F));
        }
        normF = add(new Param("norm.weight", C));
        float[][] rope = Ops.ropeTables(cfg.headDim(), cfg.context, cfg.ropeBase);
        ropeCos = rope[0];
        ropeSin = rope[1];
    }

    private Param add(Param p) { params.add(p); return p; }

    public Param param(String name) {
        for (Param p : params) if (p.name.equals(name)) return p;
        return null;
    }

    public long parameterCount() {
        long n = 0;
        for (Param p : params) n += p.size();
        return n;
    }

    /** Random start: std 0.02, the last layer of each residual branch 0.02/sqrt(2*layers), norms 1. */
    public void initRandom(long seed) {
        Rng r = new Rng(seed);
        double branch = 0.02 / Math.sqrt(2.0 * cfg.nLayers);
        for (Param p : params) {
            if (p.shape.length == 1) { Arrays.fill(p.w, 1f); continue; }
            double std = (p.name.endsWith("attn.proj.weight") || p.name.endsWith("ffn.down.weight")) ? branch : 0.02;
            for (int i = 0; i < p.w.length; i++) p.w[i] = (float) (r.nextGaussian() * std);
        }
    }

    public void zeroGrads() { for (Param p : params) Arrays.fill(p.g, 0f); }

    // ================================================================== training forward/backward

    /** Buffers for one batch shape, reused between steps. */
    private static final class Work {
        final int B, T, N;
        final float[][] xs, h1, qkv, att, xmid, h2, g, u, s, r1, r2, lse;
        final float[] hn, rn, logits, tmpC, dX, dXmid, dH, dAtt, dQKV, dS, dG, dU, dyT, normScratch;

        Work(Config c, int B, int T) {
            this.B = B; this.T = T; this.N = B * T;
            int C = c.dim, F = c.ffnHidden(), L = c.nLayers, V = c.vocabSize, H = c.nHeads;
            xs = new float[L + 1][N * C];
            h1 = new float[L][N * C]; qkv = new float[L][N * 3 * C]; att = new float[L][N * C];
            xmid = new float[L][N * C]; h2 = new float[L][N * C];
            g = new float[L][N * F]; u = new float[L][N * F]; s = new float[L][N * F];
            r1 = new float[L][N]; r2 = new float[L][N]; lse = new float[L][B * H * T];
            hn = new float[N * C]; rn = new float[N]; logits = new float[N * V]; tmpC = new float[N * C];
            dX = new float[N * C]; dXmid = new float[N * C]; dH = new float[N * C]; dAtt = new float[N * C];
            dQKV = new float[N * 3 * C]; dS = new float[N * F]; dG = new float[N * F]; dU = new float[N * F];
            dyT = new float[Math.max(V, Math.max(3 * C, F)) * Math.min(N, CHUNK)];
            normScratch = new float[Par.threads() * C];
        }
    }

    static final int CHUNK = 256;   // rows per piece when a weight gradient is built
    private Work work;

    /** Bytes of memory one batch of B rows x T tokens needs for training (estimate from the buffer sizes). */
    public static long workBytes(Config c, int B, int T) {
        long N = (long) B * T, C = c.dim, F = c.ffnHidden(), L = c.nLayers, V = c.vocabSize;
        long perLayer = N * (C * 6 + 3 * C + 3 * F) + 2 * N + (long) B * c.nHeads * T;
        long rest = N * C * (2 + 6) + N * 3 * C + 3 * N * F + N * V + N + Math.max(V, Math.max(3 * C, F)) * Math.min(N, CHUNK);
        return 4 * (L * perLayer + N * C + rest);
    }

    /** Bytes for weights, gradients and AdamW state. */
    public long stateBytes() { return 16L * parameterCount(); }

    private Work work(int B, int T) {
        if (work == null || work.B != B || work.T != T) {
            work = null;
            work = new Work(cfg, B, T);
        }
        return work;
    }

    /** Frees the training buffers (for example before chatting). */
    public void releaseWork() { work = null; Ops.releaseRows(); }

    /**
     * Runs the brain on idx [B*T] and returns the mean loss over targets that are not -100.
     * If gradScale != 0, also adds d(loss * gradScale)/dweights into each Param.g.
     */
    public double lossAndGrad(int[] idx, int[] targets, int B, int T, float gradScale) {
        if (T > cfg.context) throw new IllegalArgumentException("rows longer than the context");
        Work k = work(B, T);
        forward(idx, k);
        int N = k.N, V = cfg.vocabSize;
        int count = 0;
        for (int i = 0; i < N; i++) if (targets[i] >= 0) count++;
        if (count == 0) return Double.NaN;
        final boolean grads = gradScale != 0f;
        final float scale = gradScale / count;
        double[] partial = new double[N];
        Par.forRange(N, 16, (a, b) -> {
            for (int r = a; r < b; r++) {
                int o = r * V, t = targets[r];
                if (t < 0) {
                    if (grads) Arrays.fill(k.logits, o, o + V, 0f);
                    continue;
                }
                float max = Float.NEGATIVE_INFINITY;
                for (int i = 0; i < V; i++) if (k.logits[o + i] > max) max = k.logits[o + i];
                double sum = 0;
                for (int i = 0; i < V; i++) sum += Math.exp(k.logits[o + i] - max);
                double lse = max + Math.log(sum);
                partial[r] = lse - k.logits[o + t];
                if (grads) {
                    for (int i = 0; i < V; i++) k.logits[o + i] = (float) (Math.exp(k.logits[o + i] - lse) * scale);
                    k.logits[o + t] -= scale;
                }
            }
        });
        double loss = 0;
        for (double p : partial) loss += p;
        loss /= count;
        if (grads) backward(idx, k);
        return loss;
    }

    /** Logits [T, V] for one row of tokens, without the cache (used to check generation). */
    public float[] logits(int[] tokens) {
        Work k = work(1, tokens.length);
        forward(tokens, k);
        return Arrays.copyOf(k.logits, tokens.length * cfg.vocabSize);
    }

    private void forward(int[] idx, Work k) {
        final int N = k.N, T = k.T, C = cfg.dim, F = cfg.ffnHidden(), L = cfg.nLayers, V = cfg.vocabSize;
        final float eps = (float) cfg.normEps;
        float[] x0 = k.xs[0];
        for (int n = 0; n < N; n++) {
            int t = idx[n];
            if (t < 0 || t >= V) throw new IllegalArgumentException("token id outside the vocabulary");
            System.arraycopy(emb.w, t * C, x0, n * C, C);                       // x: [N, C]
        }
        for (int l = 0; l < L; l++) {
            final float[] xin = k.xs[l], h1 = k.h1[l], qkvL = k.qkv[l], att = k.att[l], xmid = k.xmid[l];
            Ops.rmsnorm(xin, norm1[l].w, h1, k.r1[l], N, C, eps);              // h1: [N, C]
            Ops.linear(h1, qkv[l].w, qkvL, N, C, 3 * C);                       // qkv: [N, 3C] = q | k | v
            applyRotary(qkvL, N, T, false);                                     // rotate q and k by position
            attentionForward(qkvL, att, k.lse[l], k.B, T);                      // att: [N, C]
            Ops.linear(att, proj[l].w, k.tmpC, N, C, C);                        // [N, C]
            for (int i = 0; i < N * C; i++) xmid[i] = xin[i] + k.tmpC[i];       // residual
            Ops.rmsnorm(xmid, norm2[l].w, k.h2[l], k.r2[l], N, C, eps);
            Ops.linear(k.h2[l], gate[l].w, k.g[l], N, C, F);                    // g: [N, F]
            Ops.linear(k.h2[l], up[l].w, k.u[l], N, C, F);                      // u: [N, F]
            final float[] g = k.g[l], u = k.u[l], s = k.s[l];
            Par.forRange(N * F, 4096, (a, b) -> { for (int i = a; i < b; i++) s[i] = Ops.silu(g[i]) * u[i]; });
            Ops.linear(s, down[l].w, k.tmpC, N, F, C);                          // [N, C]
            final float[] xout = k.xs[l + 1];
            for (int i = 0; i < N * C; i++) xout[i] = xmid[i] + k.tmpC[i];      // residual
        }
        Ops.rmsnorm(k.xs[L], normF.w, k.hn, k.rn, N, C, eps);                  // hn: [N, C]
        Ops.linear(k.hn, emb.w, k.logits, N, C, V);                            // logits: [N, V]
    }

    /** Rotates (or un-rotates) the q and k parts of every row of a [N, 3C] array. */
    private void applyRotary(float[] qkvL, int N, int T, boolean inverse) {
        final int C = cfg.dim, H = cfg.nHeads, D = cfg.headDim();
        Par.forRange(N, 64, (a, b) -> {
            for (int n = a; n < b; n++) {
                int pos = n % T, base = n * 3 * C;
                for (int h = 0; h < H; h++) {
                    Ops.rotate(qkvL, base + h * D, D, pos, ropeCos, ropeSin, inverse);       // q head h
                    Ops.rotate(qkvL, base + C + h * D, D, pos, ropeCos, ropeSin, inverse);   // k head h
                }
            }
        });
    }

    /**
     * Causal attention. For each row b and head h, token t looks at tokens 0..t:
     *   score_j = (q_t . k_j) / sqrt(D),  p = softmax(score),  y_t = sum_j p_j v_j
     * qkv: [N, 3C] (q at column h*D, k at C + h*D, v at 2C + h*D), out y: [N, C],
     * lse: [B, H, T] log-sum-exp of each softmax row, kept so the backward pass can rebuild p.
     *
     * Each (b, h) first copies its q, k and v into small row arrays, and k also as columns
     * (kT: [D][T]), so every inner loop is a simple "row += number * row" that the compiler
     * turns into vector code (see Ops.axpy).
     */
    private void attentionForward(float[] qkvL, float[] y, float[] lse, int B, int T) {
        final int C = cfg.dim, H = cfg.nHeads, D = cfg.headDim();
        final float scale = (float) (1.0 / Math.sqrt(D));
        Par.forRange(B * H, 1, (a, b) -> {
            Head w = Head.get(T, D);
            float[] sc = w.sc, out = w.out;                                  // sc: [T] scores of one query, out: [D]
            for (int bh = a; bh < b; bh++) {
                int bi = bh / H, h = bh % H, row0 = bi * T;
                w.load(qkvL, null, row0, h, C, T, D, true);                 // q: [T][D], kT: [D][T], v: [T][D]
                for (int t = 0; t < T; t++) {
                    int n = t + 1;
                    java.util.Arrays.fill(sc, 0, n, 0f);
                    float[] qt = w.q[t];
                    for (int d = 0; d < D; d++) Ops.axpy(sc, n, qt[d], w.kT[d]);   // sc[j] = q_t . k_j
                    float max = Float.NEGATIVE_INFINITY;
                    for (int j = 0; j < n; j++) { sc[j] *= scale; if (sc[j] > max) max = sc[j]; }
                    double sum = 0;
                    for (int j = 0; j < n; j++) { float e = (float) Math.exp(sc[j] - max); sc[j] = e; sum += e; }
                    float inv = (float) (1.0 / sum);
                    java.util.Arrays.fill(out, 0, D, 0f);
                    for (int j = 0; j < n; j++) Ops.axpy(out, D, sc[j] * inv, w.v[j]);   // y_t = sum_j p_j v_j
                    System.arraycopy(out, 0, y, (row0 + t) * C + h * D, D);
                    lse[bh * T + t] = (float) (max + Math.log(sum));
                }
            }
        });
    }

    /** Backward of attentionForward: from dY [N, C] to dQKV [N, 3C] (in the rotated space). */
    private void attentionBackward(float[] dY, float[] y, float[] qkvL, float[] lse, float[] dQKV, int B, int T) {
        final int C = cfg.dim, H = cfg.nHeads, D = cfg.headDim(), C3 = 3 * C;
        final float scale = (float) (1.0 / Math.sqrt(D));
        Par.forRange(B * H, 1, (a, b) -> {
            Head w = Head.get(T, D);
            float[] sc = w.sc, dp = w.dp, out = w.out;
            for (int bh = a; bh < b; bh++) {
                int bi = bh / H, h = bh % H, row0 = bi * T;
                w.load(qkvL, dY, row0, h, C, T, D, false);                  // also k: [T][D], vT: [D][T], dy: [T][D]
                for (float[] r : w.dkT) java.util.Arrays.fill(r, 0f);
                for (float[] r : w.dvT) java.util.Arrays.fill(r, 0f);
                for (int t = 0; t < T; t++) {
                    int n = t + 1, yo = (row0 + t) * C + h * D;
                    float[] qt = w.q[t], dyt = w.dy[t];
                    float di = 0;                                               // sum_d dY_t * Y_t
                    for (int d = 0; d < D; d++) di += dY[yo + d] * y[yo + d];
                    java.util.Arrays.fill(sc, 0, n, 0f);
                    java.util.Arrays.fill(dp, 0, n, 0f);
                    for (int d = 0; d < D; d++) {
                        Ops.axpy(sc, n, qt[d], w.kT[d]);                        // q_t . k_j
                        Ops.axpy(dp, n, dyt[d], w.vT[d]);                       // dY_t . v_j
                    }
                    float l = lse[bh * T + t];
                    for (int j = 0; j < n; j++) {
                        float p = (float) Math.exp(sc[j] * scale - l);          // softmax weight rebuilt
                        sc[j] = p;                                              // sc now holds p
                        dp[j] = p * (dp[j] - di) * scale;                       // dp now holds d score
                    }
                    java.util.Arrays.fill(out, 0, D, 0f);
                    for (int j = 0; j < n; j++) Ops.axpy(out, D, dp[j], w.k[j]);    // dq_t = sum_j ds_j k_j
                    System.arraycopy(out, 0, dQKV, (row0 + t) * C3 + h * D, D);
                    for (int d = 0; d < D; d++) {
                        Ops.axpy(w.dkT[d], n, qt[d], dp);                        // dk_j += ds_j q_t
                        Ops.axpy(w.dvT[d], n, dyt[d], sc);                       // dv_j += p_j dY_t
                    }
                }
                for (int t = 0; t < T; t++) {
                    int kk = (row0 + t) * C3 + C + h * D, vv = kk + C;
                    for (int d = 0; d < D; d++) {
                        dQKV[kk + d] = w.dkT[d][t];
                        dQKV[vv + d] = w.dvT[d][t];
                    }
                }
            }
        });
    }

    /** Scratch rows of one attention head, one set per worker thread. */
    private static final class Head {
        private static final ThreadLocal<Head> LOCAL = new ThreadLocal<>();
        final int T, D;
        final float[][] q, k, v, dy, kT, vT, dkT, dvT;
        final float[] sc, dp, out;

        private Head(int T, int D) {
            this.T = T; this.D = D;
            q = new float[T][D]; k = new float[T][D]; v = new float[T][D]; dy = new float[T][D];
            kT = new float[D][T]; vT = new float[D][T]; dkT = new float[D][T]; dvT = new float[D][T];
            sc = new float[T]; dp = new float[T]; out = new float[D];
        }

        static Head get(int T, int D) {
            Head h = LOCAL.get();
            if (h == null || h.T < T || h.D != D) { h = new Head(T, D); LOCAL.set(h); }
            return h;
        }

        /** Copies head h of rows row0..row0+T-1 (forward: q, kT, v; backward: q, k, kT, vT, dy). */
        void load(float[] qkvL, float[] dY, int row0, int h, int C, int T, int D, boolean forward) {
            int C3 = 3 * C;
            for (int t = 0; t < T; t++) {
                int base = (row0 + t) * C3 + h * D;
                System.arraycopy(qkvL, base, q[t], 0, D);
                if (forward) System.arraycopy(qkvL, base + 2 * C, v[t], 0, D);
                else {
                    System.arraycopy(qkvL, base + C, k[t], 0, D);
                    System.arraycopy(dY, (row0 + t) * C + h * D, dy[t], 0, D);
                }
                for (int d = 0; d < D; d++) {
                    kT[d][t] = qkvL[base + C + d];
                    if (!forward) vT[d][t] = qkvL[base + 2 * C + d];
                }
            }
        }
    }

    private void backward(int[] idx, Work k) {
        final int N = k.N, T = k.T, C = cfg.dim, F = cfg.ffnHidden(), L = cfg.nLayers, V = cfg.vocabSize;
        // Output layer (shares the embedding) and final norm.
        backW(k.logits, k.hn, emb.g, N, C, V, k.dyT);
        Ops.linearBackX(k.logits, emb.w, k.dH, N, C, V, false);                // d hn: [N, C]
        Ops.rmsnormBack(k.dH, k.xs[L], normF.w, k.rn, k.dX, normF.g, N, C, false, k.normScratch);
        for (int l = L - 1; l >= 0; l--) {
            // Feed-forward branch: x_out = x_mid + down(silu(g) * u)
            backW(k.dX, k.s[l], down[l].g, N, F, C, k.dyT);
            Ops.linearBackX(k.dX, down[l].w, k.dS, N, F, C, false);            // dS: [N, F]
            final float[] g = k.g[l], u = k.u[l], dS = k.dS, dG = k.dG, dU = k.dU;
            Par.forRange(N * F, 4096, (a, b) -> {
                for (int i = a; i < b; i++) {
                    float gi = g[i], sig = 1f / (1f + (float) Math.exp(-gi));
                    dU[i] = dS[i] * gi * sig;
                    dG[i] = dS[i] * u[i] * sig * (1f + gi * (1f - sig));
                }
            });
            backW(dG, k.h2[l], gate[l].g, N, C, F, k.dyT);
            backW(dU, k.h2[l], up[l].g, N, C, F, k.dyT);
            Ops.linearBackX(dG, gate[l].w, k.dH, N, C, F, false);
            Ops.linearBackX(dU, up[l].w, k.dH, N, C, F, true);                 // d h2: [N, C]
            System.arraycopy(k.dX, 0, k.dXmid, 0, N * C);
            Ops.rmsnormBack(k.dH, k.xmid[l], norm2[l].w, k.r2[l], k.dXmid, norm2[l].g, N, C, true, k.normScratch);
            // Attention branch: x_mid = x_in + proj(attn(rmsnorm(x_in)))
            backW(k.dXmid, k.att[l], proj[l].g, N, C, C, k.dyT);
            Ops.linearBackX(k.dXmid, proj[l].w, k.dAtt, N, C, C, false);       // d att: [N, C]
            attentionBackward(k.dAtt, k.att[l], k.qkv[l], k.lse[l], k.dQKV, k.B, T);
            applyRotary(k.dQKV, N, T, true);                                    // back to un-rotated q, k
            backW(k.dQKV, k.h1[l], qkv[l].g, N, C, 3 * C, k.dyT);
            Ops.linearBackX(k.dQKV, qkv[l].w, k.dH, N, C, 3 * C, false);       // d h1: [N, C]
            System.arraycopy(k.dXmid, 0, k.dX, 0, N * C);
            Ops.rmsnormBack(k.dH, k.xs[l], norm1[l].w, k.r1[l], k.dX, norm1[l].g, N, C, true, k.normScratch);
        }
        for (int n = 0; n < N; n++) {                                           // embedding rows
            int o = idx[n] * C, d = n * C;
            for (int i = 0; i < C; i++) emb.g[o + i] += k.dX[d + i];
        }
    }

    /** dW += dy^T x, in pieces of CHUNK rows so the scratch space stays small. */
    private static void backW(float[] dy, float[] x, float[] dw, int N, int in, int out, float[] scratch) {
        for (int r0 = 0; r0 < N; r0 += CHUNK) Ops.linearBackW(dy, x, dw, r0, Math.min(CHUNK, N - r0), in, out, scratch);
    }

    // ================================================================== optimizer

    /** Scales all gradients so their total length is at most maxNorm. Returns the length before. */
    public double clipGrads(double maxNorm) {
        double ss = 0;
        for (Param p : params) for (float x : p.g) ss += (double) x * x;
        double norm = Math.sqrt(ss);
        if (norm > maxNorm && norm > 0) {
            float f = (float) (maxNorm / (norm + 1e-6));
            for (Param p : params) for (int i = 0; i < p.g.length; i++) p.g[i] *= f;
        }
        return norm;
    }

    /** One AdamW step (same formula as torch.optim.AdamW), step counted from 1. */
    public void adamw(double lr, double wd, double beta1, double beta2, double eps, long step) {
        double bc1 = 1 - Math.pow(beta1, step), bc2 = 1 - Math.pow(beta2, step);
        final float b1 = (float) beta1, b2 = (float) beta2;
        final float stepSize = (float) (lr / bc1), sqrtBc2 = (float) Math.sqrt(bc2), e = (float) eps;
        for (Param p : params) {
            final float decayF = p.decay ? (float) (1 - lr * wd) : 1f;
            final float[] w = p.w, g = p.g, m = p.m, v = p.v;
            Par.forRange(w.length, 16384, (a, b) -> {
                for (int i = a; i < b; i++) {
                    w[i] *= decayF;
                    m[i] = b1 * m[i] + (1 - b1) * g[i];
                    v[i] = b2 * v[i] + (1 - b2) * g[i] * g[i];
                    w[i] -= stepSize * m[i] / ((float) Math.sqrt(v[i]) / sqrtBc2 + e);
                }
            });
        }
    }

    /** Copies weights (not optimizer state) from another model of the same config. */
    public void copyWeightsFrom(Model o) {
        for (int i = 0; i < params.size(); i++) System.arraycopy(o.params.get(i).w, 0, params.get(i).w, 0, params.get(i).w.length);
    }
}
