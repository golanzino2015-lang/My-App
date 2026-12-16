package com.questionbubble.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads a Block Blast screen: where the 8x8 board is, which cells are filled, and the pieces
 * waiting in the tray under it. Works on raw ARGB pixels (no Android code) so it can be tested on
 * a computer.
 *
 * How it finds things:
 *  - Board: we look for its 8x8 grid: the 9 evenly spaced lines across, then down, with the
 *    strongest edges (grid lines and the edges of filled cells both sit on them). A box the user
 *    lined up once (calibration) can be passed in instead, and the grid is then fitted near it.
 *  - Cells: the middle of each cell is compared with the empty-cell colour (the darkest, least
 *    colourful cells).
 *  - Tray: pixels under the board that differ from the background (judged per row at the screen
 *    edges, since the background is a vertical gradient) are grouped into blobs, one piece per
 *    third of the board's width. The size of one tray block is worked out from all pieces together
 *    (every piece shares it), then each piece is read cell by cell.
 */
public final class BlastVision {

    /** Board position on screen: top-left corner of cell (0,0) and the size of one cell, in px. */
    public static final class Grid {
        public final float x0, y0, cell;
        public final double strength;

        Grid(float x0, float y0, float cell, double strength) {
            this.x0 = x0;
            this.y0 = y0;
            this.cell = cell;
            this.strength = strength;
        }

        public float cx(float col) {
            return x0 + col * cell;
        }

        public float cy(float row) {
            return y0 + row * cell;
        }

        public float right() {
            return x0 + 8 * cell;
        }

        public float bottom() {
            return y0 + 8 * cell;
        }

        @Override
        public String toString() {
            return String.format("grid x0=%.1f y0=%.1f cell=%.1f", x0, y0, cell);
        }
    }

    /** One tray slot. piece is null when the slot is empty. */
    public static final class Slot {
        public BlastEngine.Piece piece;
        public int left, top, right, bottom;
        public float cell;

        public float centerX() {
            return (left + right) / 2f;
        }

        public float centerY() {
            return (top + bottom) / 2f;
        }
    }

    public static final class Reading {
        public Grid grid;
        public long board;
        public final Slot[] slots = new Slot[3];
        public int emptyColor;
        /** Tray block size divided by board cell size (remember it between screens). */
        public float trayScale;
        public String problem;

        public boolean ok() {
            return problem == null && grid != null;
        }

        public BlastEngine.Piece[] pieces() {
            BlastEngine.Piece[] p = new BlastEngine.Piece[3];
            for (int i = 0; i < 3; i++) p[i] = slots[i] == null ? null : slots[i].piece;
            return p;
        }

        public int pieceCount() {
            int n = 0;
            for (Slot s : slots) if (s != null && s.piece != null) n++;
            return n;
        }

        /** Same board and same pieces (positions on screen may wobble a pixel or two). */
        public boolean sameAs(Reading o) {
            if (o == null || !ok() || !o.ok() || board != o.board) return false;
            for (int i = 0; i < 3; i++) {
                BlastEngine.Piece a = slots[i] == null ? null : slots[i].piece;
                BlastEngine.Piece b = o.slots[i] == null ? null : o.slots[i].piece;
                if (a == null ? b != null : !a.sameShape(b)) return false;
            }
            return true;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(grid).append('\n').append(BlastEngine.boardString(board));
            for (int i = 0; i < 3; i++)
                sb.append("slot ").append(i).append(": ")
                        .append(slots[i] == null || slots[i].piece == null ? "-" : slots[i].piece.toString())
                        .append('\n');
            return sb.toString();
        }
    }

    private final int[] px;
    private final int w, h;

    public BlastVision(int[] pixels, int width, int height) {
        this.px = pixels;
        this.w = width;
        this.h = height;
    }

    // ------------------------------------------------------------------ colour helpers

    static int red(int c) {
        return (c >> 16) & 0xFF;
    }

    static int green(int c) {
        return (c >> 8) & 0xFF;
    }

    static int blue(int c) {
        return c & 0xFF;
    }

    static int lum(int c) {
        return (red(c) * 299 + green(c) * 587 + blue(c) * 114) / 1000;
    }

    static int dist(int a, int b) {
        int dr = red(a) - red(b), dg = green(a) - green(b), db = blue(a) - blue(b);
        return (int) Math.sqrt(dr * dr + dg * dg + db * db);
    }

    /**
     * Edge strength between two brightness values, capped: a faint grid line repeated down the
     * whole board must beat a few loud edges (tray pieces, ads, the score).
     */
    private static int edge(int d) {
        if (d < 0) d = -d;
        return d < 3 ? 0 : Math.min(d, 12);
    }

    private int at(int x, int y) {
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (x >= w) x = w - 1;
        if (y >= h) y = h - 1;
        return px[y * w + x];
    }

    private int mean(int x0, int y0, int x1, int y1, int step) {
        long r = 0, g = 0, b = 0, n = 0;
        for (int y = y0; y <= y1; y += step)
            for (int x = x0; x <= x1; x += step) {
                int c = at(x, y);
                r += red(c);
                g += green(c);
                b += blue(c);
                n++;
            }
        if (n == 0) return 0;
        return 0xFF000000 | (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
    }

    private static int median(int[] cs, int n) {
        if (n == 0) return 0;
        int[] r = new int[n], g = new int[n], b = new int[n];
        for (int i = 0; i < n; i++) {
            r[i] = red(cs[i]);
            g[i] = green(cs[i]);
            b[i] = blue(cs[i]);
        }
        Arrays.sort(r);
        Arrays.sort(g);
        Arrays.sort(b);
        return 0xFF000000 | r[n / 2] << 16 | g[n / 2] << 8 | b[n / 2];
    }

    // ------------------------------------------------------------------ main entry

    /**
     * Read the screen.
     * @param box        a board box the user lined up (left, top, right, bottom), or null to search
     * @param trayScale  remembered tray block size / board cell size, or 0 if not known yet
     */
    public Reading read(int[] box, float trayScale) {
        Reading out = new Reading();
        Grid g;
        if (box != null) {
            g = fitGrid(box[0], box[1], box[2], box[3]);
        } else {
            g = findBoard();
        }
        if (g == null) {
            out.problem = "Can't find the board's grid";
            return out;
        }
        out.grid = g;
        readCells(out);
        readTray(out, trayScale);
        if (out.pieceCount() == 0 && out.problem == null) out.problem = "No pieces in the tray";
        return out;
    }

    // ------------------------------------------------------------------ board

    /**
     * Search the whole screen for the board: the 9 evenly spaced vertical lines (cell edges and grid
     * lines) with the strongest edges, then the 9 horizontal ones under them. Works whether the
     * board is empty or nearly full, because filled cells have edges on the same lines.
     */
    Grid findBoard() {
        int ys = (int) (h * 0.08), ye = (int) (h * 0.92);
        int step = Math.max(1, w / 360);
        double[] vx = new double[w];
        for (int y = ys; y < ye; y += step)
            for (int x = 1; x < w - 1; x++)
                vx[x] += edge(lum(px[y * w + x + 1]) - lum(px[y * w + x - 1]));
        double[] bx = bestLines(vx, 1, w - 2, w * 0.5 / 8, w * 1.0 / 8);
        if (bx == null) return null;
        double p = bx[1];
        int xs = (int) Math.max(1, bx[0]), xe = (int) Math.min(w - 2, bx[0] + 8 * p);
        double[] vy = new double[h];
        for (int y = ys; y < ye; y++)
            for (int x = xs; x <= xe; x += step)
                vy[y] += edge(lum(px[(y + 1) * w + x]) - lum(px[(y - 1) * w + x]));
        double[] by = bestLines(vy, ys, ye - 1, p * 0.97, p * 1.03);
        if (by == null) return null;
        // the board is square: tighten the spacing using both directions
        Grid rough = new Grid((float) bx[0], (float) by[0], (float) ((bx[1] + by[1]) / 2), bx[2] + by[2]);
        if (rough.strength < 1.6) return null;
        Grid fine = fitGrid(Math.round(rough.x0), Math.round(rough.y0), Math.round(rough.right()), Math.round(rough.bottom()));
        return fine != null ? fine : rough;
    }

    /**
     * Lock onto the 8x8 grid near a box: find the spacing and start of 9 evenly spaced lines with the
     * strongest edges, across and down.
     */
    Grid fitGrid(int left, int top, int right, int bottom) {
        int side = Math.max(right - left, bottom - top);
        if (side < 64) return null;
        int margin = Math.max(4, side / 14);
        int x0 = Math.max(1, left - margin), x1 = Math.min(w - 2, right + margin);
        int y0 = Math.max(1, top - margin), y1 = Math.min(h - 2, bottom + margin);
        int step = Math.max(1, side / 400);
        double[] vx = new double[w], vy = new double[h];
        for (int y = y0; y <= y1; y += step)
            for (int x = x0; x <= x1; x++)
                vx[x] += edge(lum(px[y * w + x + 1]) - lum(px[y * w + x - 1]));
        for (int y = y0; y <= y1; y++)
            for (int x = x0; x <= x1; x += step)
                vy[y] += edge(lum(px[(y + 1) * w + x]) - lum(px[(y - 1) * w + x]));
        double[] bx = bestLines(vx, x0, x1, side * 0.84 / 8, side * 1.04 / 8);
        double[] by = bestLines(vy, y0, y1, side * 0.84 / 8, side * 1.04 / 8);
        if (bx == null || by == null) return null;
        float cell = (float) ((bx[1] + by[1]) / 2);
        return new Grid((float) bx[0], (float) by[0], cell, bx[2] + by[2]);
    }

    /** {offset, period, strength}: 9 evenly spaced peaks in the edge profile. */
    private static double[] bestLines(double[] prof, int lo, int hi, double pMin, double pMax) {
        // smooth a little so a line 1-2 px wide still lands
        double[] s = new double[prof.length];
        for (int i = lo; i <= hi; i++) {
            double a = prof[i];
            if (i > lo) a = Math.max(a, prof[i - 1] * 0.85);
            if (i < hi) a = Math.max(a, prof[i + 1] * 0.85);
            s[i] = a;
        }
        double mean = 0;
        for (int i = lo; i <= hi; i++) mean += s[i];
        mean /= Math.max(1, hi - lo + 1);
        double best = -1, bo = 0, bp = 0;
        for (double p = pMin; p <= pMax; p += 0.25) {
            for (double o = lo; o + 8 * p <= hi; o += 0.5) {
                double score = 0;
                for (int k = 0; k <= 8; k++) score += s[(int) Math.round(o + k * p)];
                if (score > best) {
                    best = score;
                    bo = o;
                    bp = p;
                }
            }
        }
        if (best <= 0) return null;
        return new double[]{bo, bp, best / (9 * Math.max(1e-6, mean))};
    }

    // ------------------------------------------------------------------ cells

    private void readCells(Reading out) {
        Grid g = out.grid;
        int[] means = new int[64];
        int st = Math.max(1, (int) (g.cell / 16));
        for (int r = 0; r < 8; r++)
            for (int c = 0; c < 8; c++) {
                int cx0 = Math.round(g.cx(c + 0.3f)), cx1 = Math.round(g.cx(c + 0.7f));
                int cy0 = Math.round(g.cy(r + 0.3f)), cy1 = Math.round(g.cy(r + 0.7f));
                means[r * 8 + c] = mean(cx0, cy0, cx1, cy1, st);
            }
        // the darkest, least colourful cells are the empty ones
        int empty;
        {
            int ref = means[0];
            int refScore = 9999;
            for (int m : means) {
                int sc = lum(m) + (Math.max(red(m), Math.max(green(m), blue(m))) - Math.min(red(m), Math.min(green(m), blue(m))));
                if (sc < refScore) {
                    refScore = sc;
                    ref = m;
                }
            }
            int[] near = new int[64];
            int n = 0;
            for (int m : means) if (dist(m, ref) < 30) near[n++] = m;
            empty = median(near, n);
        }
        out.emptyColor = empty;
        long b = 0;
        for (int i = 0; i < 64; i++) {
            int m = means[i];
            boolean filled = dist(m, empty) > 52 || lum(m) - lum(empty) > 40;
            if (filled) b |= 1L << i;
        }
        out.board = b;
    }

    // ------------------------------------------------------------------ tray

    private static final class Blob {
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = -1, b = -1, n;
        double sx;

        void add(Blob o) {
            l = Math.min(l, o.l);
            t = Math.min(t, o.t);
            r = Math.max(r, o.r);
            b = Math.max(b, o.b);
            sx += o.sx;
            n += o.n;
        }
    }

    private void readTray(Reading out, float knownScale) {
        Grid g = out.grid;
        float cell = g.cell;
        int top = Math.round(g.bottom() + cell * 0.25f);
        int bottom = Math.min(h - 1, Math.round(g.bottom() + cell * 4.3f));
        if (bottom - top < cell) {
            out.problem = "Can't see the tray";
            return;
        }
        int left = 0, right = w - 1;
        int step = Math.max(1, Math.round(cell / 16));
        int sw = (right - left) / step + 1, sh = (bottom - top) / step + 1;

        // background colour per row, from the screen edges beside the board
        int[] bg = new int[sh];
        int edgeL = Math.round(g.x0) - 3, edgeR = Math.round(g.right()) + 3;
        int[] tmp = new int[64];
        for (int yy = 0; yy < sh; yy++) {
            int y = top + yy * step, n = 0;
            if (edgeL > 4) for (int x = 2; x < edgeL && n < 32; x += Math.max(1, edgeL / 12)) tmp[n++] = at(x, y);
            if (w - edgeR > 6) for (int x = edgeR; x < w - 2 && n < 64; x += Math.max(1, (w - edgeR) / 12)) tmp[n++] = at(x, y);
            if (n < 4) {
                // board reaches the screen edges: use the gaps between the slots instead
                for (int k = 0; k <= 3; k++) tmp[n++] = at(Math.round(g.x0 + k * 8 * cell / 3f), y);
            }
            bg[yy] = median(tmp, n);
        }

        boolean[] m = new boolean[sw * sh];
        for (int yy = 0; yy < sh; yy++) {
            int y = top + yy * step;
            for (int xx = 0; xx < sw; xx++) {
                int c = at(left + xx * step, y);
                m[yy * sw + xx] = dist(c, bg[yy]) > 46;
            }
        }

        // blobs (4-connected)
        int[] label = new int[sw * sh];
        List<Blob> blobs = new ArrayList<>();
        int[] queue = new int[sw * sh];
        for (int i = 0; i < m.length; i++) {
            if (!m[i] || label[i] != 0) continue;
            Blob bl = new Blob();
            int qh = 0, qt = 0;
            queue[qt++] = i;
            label[i] = blobs.size() + 1;
            while (qh < qt) {
                int k = queue[qh++];
                int xx = k % sw, yy = k / sw;
                int x = left + xx * step, y = top + yy * step;
                bl.l = Math.min(bl.l, x);
                bl.r = Math.max(bl.r, x);
                bl.t = Math.min(bl.t, y);
                bl.b = Math.max(bl.b, y);
                bl.n++;
                bl.sx += x;
                if (xx > 0 && m[k - 1] && label[k - 1] == 0) { label[k - 1] = label[i]; queue[qt++] = k - 1; }
                if (xx < sw - 1 && m[k + 1] && label[k + 1] == 0) { label[k + 1] = label[i]; queue[qt++] = k + 1; }
                if (yy > 0 && m[k - sw] && label[k - sw] == 0) { label[k - sw] = label[i]; queue[qt++] = k - sw; }
                if (yy < sh - 1 && m[k + sw] && label[k + sw] == 0) { label[k + sw] = label[i]; queue[qt++] = k + sw; }
            }
            blobs.add(bl);
        }
        double minArea = Math.pow(cell * 0.22 / step, 2);

        // one piece per third of the board's width
        Blob[] perSlot = new Blob[3];
        float third = 8 * cell / 3f;
        for (int s = 0; s < 3; s++) {
            float sl = g.x0 + s * third, sr = sl + third;
            Blob main = null;
            for (Blob bl : blobs) {
                if (bl.n < minArea) continue;
                double cx = bl.sx / bl.n;
                if (cx < sl || cx >= sr) continue;
                if (bl.r - bl.l > third * 1.15 || bl.b - bl.t > cell * 3.9) continue; // not a piece
                if (main == null || bl.n > main.n) main = bl;
            }
            if (main == null) continue;
            // pieces with a gap between blocks show up as several blobs: join the close ones
            Blob merged = new Blob();
            merged.add(main);
            List<Blob> used = new ArrayList<>();
            used.add(main);
            boolean grew = true;
            while (grew) {
                grew = false;
                for (Blob bl : blobs) {
                    if (used.contains(bl) || bl.n < minArea * 0.3) continue;
                    double cx = bl.sx / bl.n;
                    if (cx < sl || cx >= sr) continue;
                    int gapX = Math.max(0, Math.max(bl.l - merged.r, merged.l - bl.r));
                    int gapY = Math.max(0, Math.max(bl.t - merged.b, merged.t - bl.b));
                    if (gapX < cell * 0.3 && gapY < cell * 0.3) {
                        merged.add(bl);
                        used.add(bl);
                        grew = true;
                    }
                }
            }
            perSlot[s] = merged;
        }

        // the size of one tray block, shared by every piece: try each size that makes the boxes
        // whole numbers of blocks, and keep the one where the pieces read as real shapes
        List<Double> cands = scaleCandidates(perSlot, cell, step);
        if (knownScale > 0) cands.add(0, (double) knownScale);
        if (cands.isEmpty()) cands.add(0.55);
        double bestErr = Double.MAX_VALUE;
        Slot[] best = new Slot[3];
        float bestScale = 0;
        for (double sc : cands) {
            Slot[] tryS = new Slot[3];
            double err = 0;
            int pieces = 0;
            for (int s = 0; s < 3; s++) {
                Blob bl = perSlot[s];
                if (bl == null) continue;
                pieces++;
                Slot slot = new Slot();
                slot.left = bl.l;
                slot.top = bl.t;
                slot.right = bl.r + step;
                slot.bottom = bl.b + step;
                slot.cell = (float) (sc * cell);
                double bw = (slot.right - slot.left) / slot.cell, bh = (slot.bottom - slot.top) / slot.cell;
                double nw = Math.max(1, Math.round(bw)), nh = Math.max(1, Math.round(bh));
                err += Math.abs(bw - nw) / nw + Math.abs(bh - nh) / nh;
                if (bw > 5.5 || bh > 5.5) err += 10;
                slot.piece = decode(slot, bg, top, step);
                if (slot.piece == null) err += 3;
                else if ("custom".equals(slot.piece.name)) err += 0.6;
                tryS[s] = slot;
            }
            err /= Math.max(1, pieces);
            if (knownScale > 0) err += Math.abs(sc - knownScale) / knownScale * 0.5;
            else err += Math.abs(sc - 0.55) * 0.05; // a mild nudge towards the usual tray size
            if (err < bestErr - 1e-9) {
                bestErr = err;
                best = tryS;
                bestScale = (float) sc;
            }
        }
        out.trayScale = bestScale;
        for (int s = 0; s < 3; s++) if (best[s] != null && best[s].piece != null) out.slots[s] = best[s];
    }

    /** Block sizes (as a fraction of a board cell) that turn some piece's box into whole blocks. */
    private static List<Double> scaleCandidates(Blob[] slots, float cell, int step) {
        List<Double> cands = new ArrayList<>();
        for (Blob b : slots) {
            if (b == null) continue;
            double bw = b.r - b.l + step, bh = b.b - b.t + step;
            for (int nw = 1; nw <= 5; nw++)
                for (int nh = 1; nh <= 5; nh++) {
                    double s1 = bw / nw, s2 = bh / nh;
                    if (Math.abs(s1 - s2) > Math.max(s1, s2) * 0.14) continue;
                    double sc = (s1 + s2) / 2 / cell;
                    if (sc < 0.3 || sc > 1.08) continue;
                    boolean dup = false;
                    for (double c : cands) if (Math.abs(c - sc) < sc * 0.02) dup = true;
                    if (!dup) cands.add(sc);
                }
        }
        return cands;
    }

    /** Read a tray piece cell by cell. */
    private BlastEngine.Piece decode(Slot s, int[] bg, int trayTop, int step) {
        float bw = s.right - s.left, bh = s.bottom - s.top;
        int nw = Math.max(1, Math.min(5, Math.round(bw / s.cell)));
        int nh = Math.max(1, Math.min(5, Math.round(bh / s.cell)));
        float cw = bw / nw, ch = bh / nh;
        boolean[][] grid = new boolean[nh][nw];
        int any = 0;
        for (int r = 0; r < nh; r++)
            for (int c = 0; c < nw; c++) {
                int hits = 0, total = 0;
                for (float fy = 0.3f; fy <= 0.71f; fy += 0.2f)
                    for (float fx = 0.3f; fx <= 0.71f; fx += 0.2f) {
                        int x = Math.round(s.left + (c + fx) * cw);
                        int y = Math.round(s.top + (r + fy) * ch);
                        int row = Math.max(0, Math.min(bg.length - 1, (y - trayTop) / step));
                        if (dist(at(x, y), bg[row]) > 46) hits++;
                        total++;
                    }
                grid[r][c] = hits * 2 > total;
                if (grid[r][c]) any++;
            }
        if (any == 0) return null;
        return BlastEngine.fromGrid(grid);
    }
}
