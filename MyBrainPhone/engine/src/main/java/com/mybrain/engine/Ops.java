package com.mybrain.engine;

/**
 * The math of the brain on plain float arrays, split over the CPU cores.
 *
 * Matrices are stored row by row. A layer weight W has the PyTorch layout [out, in]:
 * y = x W^T, so y[n][o] = sum_i x[n][i] * W[o][i].
 */
public final class Ops {
    private Ops() {}

    // ------------------------------------------------------------------ linear layers
    //
    // All three products of a linear layer (forward, input gradient, weight gradient) are written
    // as one kernel: each output row is a sum of rows of a matrix B, out[r][:] = sum_k a[r][k] * B[k][:].
    // B is handed over as separate row arrays and the sum goes into a row buffer that starts at
    // index 0, because Java compilers only turn such simple loops into vector (SIMD) code.
    // On a test CPU this was about 5 times faster than looping over one flat array.

    /** Row arrays, reused between calls of the same shape (one set per thread). */
    private static final ThreadLocal<java.util.HashMap<Long, float[][]>> ROWS =
            ThreadLocal.withInitial(java.util.HashMap::new);
    /** One row buffer per worker thread. */
    private static final ThreadLocal<float[][]> ACC = ThreadLocal.withInitial(() -> new float[1][0]);

    private static float[][] rows(int n, int len, int slot) {
        long key = ((long) slot << 58) | ((long) n << 29) | len;
        java.util.HashMap<Long, float[][]> m = ROWS.get();
        float[][] r = m.get(key);
        if (r == null) {
            r = new float[n][len];
            m.put(key, r);
        }
        return r;
    }

    private static float[] acc(int len) {
        float[][] h = ACC.get();
        if (h[0].length < len) h[0] = new float[len];
        return h[0];
    }

    /** Frees the reused row arrays of the calling thread (after training). */
    public static void releaseRows() { ROWS.remove(); }

    /**
     * c[r] (+)= sum_k a[aOff + r*aStride + k] * b[k]  for rows r of [r0, r1), each of length len.
     * Row r of c starts at cOff + r * len.
     */
    private static void sumRows(float[] a, int aOff, int aStride, int kN, float[][] b, int len,
                                float[] c, int cOff, int r0, int r1, boolean accumulate) {
        float[] s = acc(len);
        for (int r = r0; r < r1; r++) {
            int ar = aOff + r * aStride, cr = cOff + r * len;
            boolean zero = true;                                     // ignored targets give rows of zeros
            for (int k = 0; k < kN && zero; k++) zero = a[ar + k] == 0f;
            if (zero) {
                if (!accumulate) java.util.Arrays.fill(c, cr, cr + len, 0f);
                continue;
            }
            if (accumulate) System.arraycopy(c, cr, s, 0, len);
            else java.util.Arrays.fill(s, 0, len, 0f);
            int k = 0;
            for (; k + 4 <= kN; k += 4)
                axpy4(s, len, a[ar + k], b[k], a[ar + k + 1], b[k + 1], a[ar + k + 2], b[k + 2], a[ar + k + 3], b[k + 3]);
            for (; k < kN; k++) axpy1(s, len, a[ar + k], b[k]);
            System.arraycopy(s, 0, c, cr, len);
        }
    }

    // The inner loops are separate small methods on purpose: compiled on their own, they become
    // vector code; written inline in sumRows they ran 3 to 4 times slower in our measurements.
    private static void axpy4(float[] s, int len, float a0, float[] b0, float a1, float[] b1, float a2, float[] b2, float a3, float[] b3) {
        for (int j = 0; j < len; j++) s[j] += a0 * b0[j] + a1 * b1[j] + a2 * b2[j] + a3 * b3[j];
    }

    /** s[0..len) += a * b[0..len). */
    public static void axpy(float[] s, int len, float a, float[] b) {
        for (int j = 0; j < len; j++) s[j] += a * b[j];
    }

    private static void axpy1(float[] s, int len, float a0, float[] b0) {
        for (int j = 0; j < len; j++) s[j] += a0 * b0[j];
    }

    /** W [out, in] as `in` rows of length out (W transposed). */
    private static float[][] transposed(float[] w, int in, int out) {
        float[][] t = rows(in, out, 0);
        Par.forRange(in, 8, (a, b) -> {
            for (int i = a; i < b; i++) {
                float[] ti = t[i];
                for (int o = 0; o < out; o++) ti[o] = w[o * in + i];
            }
        });
        return t;
    }

    /** n rows of length len copied from a flat array starting at row r0. */
    private static float[][] split(float[] m, int r0, int n, int len, int slot) {
        float[][] t = rows(n, len, slot);
        for (int r = 0; r < n; r++) System.arraycopy(m, (r0 + r) * len, t[r], 0, len);
        return t;
    }

    /** y[N,out] = x[N,in] W[out,in]^T. */
    public static void linear(float[] x, float[] w, float[] y, int n, int in, int out) {
        if (n >= 16) {
            float[][] wT = transposed(w, in, out);                  // [in][out]
            Par.forRange(n, 4, (a, b) -> sumRows(x, 0, in, in, wT, out, y, 0, a, b, false));
        } else {
            // Few rows (generation): dot products, split over the outputs.
            Par.forRange(out, 64, (a, b) -> linearDots(x, w, y, n, a, b, in, out));
        }
    }

    private static void linearDots(float[] x, float[] w, float[] y, int n, int o0, int o1, int in, int out) {
        for (int r = 0; r < n; r++) {
            int xr = r * in;
            for (int o = o0; o < o1; o++) {
                int wo = o * in;
                float s0 = 0, s1 = 0, s2 = 0, s3 = 0;
                int i = 0;
                for (; i + 4 <= in; i += 4) {
                    s0 += x[xr + i] * w[wo + i];
                    s1 += x[xr + i + 1] * w[wo + i + 1];
                    s2 += x[xr + i + 2] * w[wo + i + 2];
                    s3 += x[xr + i + 3] * w[wo + i + 3];
                }
                for (; i < in; i++) s0 += x[xr + i] * w[wo + i];
                y[r * out + o] = (s0 + s1) + (s2 + s3);
            }
        }
    }

    /** dx[N,in] (+)= dy[N,out] W[out,in]. */
    public static void linearBackX(float[] dy, float[] w, float[] dx, int n, int in, int out, boolean accumulate) {
        float[][] wr = split(w, 0, out, in, 1);                     // [out][in]
        Par.forRange(n, 4, (a, b) -> sumRows(dy, 0, out, out, wr, in, dx, 0, a, b, accumulate));
    }

    /**
     * dW[out,in] += dy[r0:r0+n, out]^T x[r0:r0+n, in]. dyT is scratch of at least n*out floats
     * (dy of these rows, transposed).
     */
    public static void linearBackW(float[] dy, float[] x, float[] dw, int r0, int n, int in, int out, float[] dyT) {
        Par.forRange(out, 16, (a, b) -> {
            for (int r = 0; r < n; r++) {
                int s = (r0 + r) * out;
                for (int o = a; o < b; o++) dyT[o * n + r] = dy[s + o];
            }
        });
        float[][] xr = split(x, r0, n, in, 2);                      // [n][in]
        Par.forRange(out, 4, (a, b) -> sumRows(dyT, 0, n, n, xr, in, dw, 0, a, b, true));
    }

    // ------------------------------------------------------------------ RMSNorm

    /** y = x / rms(x) * w per row; stores 1/rms in inv[n]. */
    public static void rmsnorm(float[] x, float[] w, float[] y, float[] inv, int n, int c, float eps) {
        Par.forRange(n, 32, (a, b) -> {
            for (int r = a; r < b; r++) {
                int o = r * c;
                double ss = 0;
                for (int i = 0; i < c; i++) ss += (double) x[o + i] * x[o + i];
                float iv = (float) (1.0 / Math.sqrt(ss / c + eps));
                if (inv != null) inv[r] = iv;
                for (int i = 0; i < c; i++) y[o + i] = x[o + i] * iv * w[i];
            }
        });
    }

    /** Backward of rmsnorm: dx (+)= ..., dw += ... . scratch must hold threads*c floats. */
    public static void rmsnormBack(float[] dy, float[] x, float[] w, float[] inv, float[] dx, float[] dw,
                                   int n, int c, boolean accumulate, float[] scratch) {
        int pieces = Math.min(Par.threads(), Math.max(1, n / 32));
        int step = (n + pieces - 1) / pieces;
        java.util.Arrays.fill(scratch, 0, pieces * c, 0f);
        Par.forRange(pieces, 1, (pa, pb) -> {
            for (int p = pa; p < pb; p++) {
                int base = p * c;
                for (int r = p * step; r < Math.min(n, (p + 1) * step); r++) {
                    int o = r * c;
                    float iv = inv[r];
                    double dot = 0;
                    for (int i = 0; i < c; i++) {
                        float xh = x[o + i] * iv;
                        float g = dy[o + i];
                        scratch[base + i] += g * xh;
                        dot += (double) g * w[i] * xh;
                    }
                    float m = (float) (dot / c);
                    for (int i = 0; i < c; i++) {
                        float xh = x[o + i] * iv;
                        float v = iv * (dy[o + i] * w[i] - xh * m);
                        if (accumulate) dx[o + i] += v; else dx[o + i] = v;
                    }
                }
            }
        });
        for (int p = 0; p < pieces; p++) for (int i = 0; i < c; i++) dw[i] += scratch[p * c + i];
    }

    // ------------------------------------------------------------------ rotary positions

    /** cos and sin tables, each [length, D/2], same formula as the PC version. */
    public static float[][] ropeTables(int headDim, int length, double base) {
        int half = headDim / 2;
        float[] cos = new float[length * half], sin = new float[length * half];
        for (int j = 0; j < half; j++) {
            // inv_freq computed in float32, like torch.
            float invFreq = (float) (1.0 / Math.pow(base, (float) (2 * j) / headDim));
            for (int t = 0; t < length; t++) {
                float f = (float) t * invFreq;
                cos[t * half + j] = (float) Math.cos(f);
                sin[t * half + j] = (float) Math.sin(f);
            }
        }
        return new float[][]{cos, sin};
    }

    /**
     * Rotates one head vector in place: v[off .. off+D) at position pos.
     * First half x1, second half x2: [x1 cos - x2 sin, x1 sin + x2 cos]. With inverse=true it undoes it
     * (used for gradients, because a rotation's backward is the opposite rotation).
     */
    public static void rotate(float[] v, int off, int d, int pos, float[] cos, float[] sin, boolean inverse) {
        int half = d / 2, t = pos * half;
        for (int j = 0; j < half; j++) {
            float c = cos[t + j], s = inverse ? -sin[t + j] : sin[t + j];
            float x1 = v[off + j], x2 = v[off + half + j];
            v[off + j] = x1 * c - x2 * s;
            v[off + half + j] = x1 * s + x2 * c;
        }
    }

    public static float silu(float g) { return g / (1f + (float) Math.exp(-g)); }
}
