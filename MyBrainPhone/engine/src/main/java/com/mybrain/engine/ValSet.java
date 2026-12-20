package com.mybrain.engine;

import java.util.ArrayList;
import java.util.List;

/** The fixed validation rows: always the same, never trained on. */
public final class ValSet {
    public final List<int[]> x = new ArrayList<>(), y = new ArrayList<>();
    public final int T;

    public ValSet(int T) { this.T = T; }

    /** Windows of T+1 tokens from the start of the validation tokens. */
    public static ValSet fromTokens(char[] tokens, int T, int maxWindows) {
        ValSet v = new ValSet(T);
        for (int start = 0; start + T + 1 <= tokens.length && v.x.size() < maxWindows; start += T) {
            int[] xx = new int[T], yy = new int[T];
            for (int t = 0; t < T; t++) { xx[t] = tokens[start + t]; yy[t] = tokens[start + t + 1]; }
            v.x.add(xx);
            v.y.add(yy);
        }
        if (v.x.isEmpty() && tokens.length >= 2) {   // very little text: one shorter row, padded
            int n = tokens.length - 1;
            int[] xx = new int[T], yy = new int[T];
            java.util.Arrays.fill(xx, Tokenizer.PAD);
            java.util.Arrays.fill(yy, -100);
            for (int t = 0; t < Math.min(n, T); t++) { xx[t] = tokens[t]; yy[t] = tokens[t + 1]; }
            v.x.add(xx);
            v.y.add(yy);
        }
        return v;
    }

    public int size() { return x.size(); }

    /** Mean loss over all counted targets. */
    public double loss(Model m, int batch) {
        double total = 0;
        long count = 0;
        for (int i = 0; i < x.size(); i += batch) {
            int rows = Math.min(batch, x.size() - i);
            int[] xx = new int[rows * T], yy = new int[rows * T];
            int c = 0;
            for (int r = 0; r < rows; r++) {
                System.arraycopy(x.get(i + r), 0, xx, r * T, T);
                System.arraycopy(y.get(i + r), 0, yy, r * T, T);
                for (int t = 0; t < T; t++) if (yy[r * T + t] >= 0) c++;
            }
            if (c == 0) continue;
            total += m.lossAndGrad(xx, yy, rows, T, 0f) * c;
            count += c;
        }
        return count == 0 ? Double.NaN : total / count;
    }
}
