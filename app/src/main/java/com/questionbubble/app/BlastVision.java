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
        /** When it was read (uptime ms), set by the player. */
        public long at;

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

    /**
     * What most of several readings of the same screen agree on: each board cell as most of them
     * read it, and each tray slot as the piece most of them saw there (at least 2 must agree).
     * Null if there aren't 3 usable readings or a slot has no agreement.
     */
    static Reading consensus(List<Reading> rs) {
        List<Reading> ok = new ArrayList<>();
        for (Reading r : rs) if (r != null && r.ok()) ok.add(r);
        int n = ok.size();
        if (n < 3) return null;
        Reading latest = ok.get(n - 1);
        Reading out = new Reading();
        out.grid = latest.grid;
        out.emptyColor = latest.emptyColor;
        out.trayScale = latest.trayScale;
        long board = 0;
        for (int i = 0; i < 64; i++) {
            int votes = 0;
            for (Reading r : ok) if ((r.board >>> i & 1L) != 0) votes++;
            if (votes * 2 > n) board |= 1L << i;
        }
        out.board = board;
        for (int s = 0; s < 3; s++) {
            int bestVotes = 0;
            Slot best = null;
            boolean bestEmpty = false;
            for (int a = n - 1; a >= 0; a--) {
                Slot sa = ok.get(a).slots[s];
                int votes = 0;
                for (Reading r : ok) {
                    Slot sb = r.slots[s];
                    if (sa == null ? sb == null : sb != null && sa.piece.sameShape(sb.piece)) votes++;
                }
                if (votes > bestVotes) {
                    bestVotes = votes;
                    best = sa;
                    bestEmpty = sa == null;
                }
            }
            if (bestVotes < 2) return null;
            out.slots[s] = bestEmpty ? null : best;
        }
        if (out.pieceCount() == 0) return null;
        return out;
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

    // ------------------------------------------------------------------ the piece being dragged

    /** Colour change that counts as "something is drawn here now". */
    static final int HELD_CHANGE = 48;

    /**
     * Finds the piece the finger is holding, by comparing a screenshot taken while dragging (cur)
     * with one taken before it was picked up (ref).
     *
     * The screen is cut into board-sized cells, also past the board's edges, and each cell is
     * checked at 10 x 10 points: has the colour there changed? Cells that already had a block are
     * skipped (the game recolours rows it is about to clear), and so are the tray slot the piece came
     * from and anything above skipAbove (our own control pill). The biggest connected patch of
     * changed cells is the held piece (plus the game's landing preview, which sits right under it).
     * Its centre of mass gives a first guess; then the piece's shape is slid around that guess, a
     * fiftieth of a cell at a time, to where its edges best match the changed points, so cells we
     * couldn't look at don't pull the answer off.
     *
     * @param shape the held piece's cells (bit row * 8 + col), or 0 to skip the shape fit
     * @param expRow where we expect the piece's middle to be (from the finger), in board cells, or
     *               NaN: then the patch nearest to it is taken, not the biggest one, so moving things
     *               elsewhere (ads, a video, the score) can't be mistaken for the piece
     * @return {row, column of the piece's centre of mass, how many cells it covers}, in board cells
     *         from the board's top-left corner (row 0.5 = the middle of the top row), or null if it
     *         can't be seen.
     */
    static float[] findHeld(int[] ref, int[] cur, int w, int h, Grid g, long refBoard, Slot from, int skipAbove, long shape) {
        return findHeld(ref, cur, w, h, g, refBoard, from, skipAbove, shape, Float.NaN, Float.NaN, 0);
    }

    /** How close a colour must be to the held piece's own colour to count as part of it. */
    static final int HELD_COLOR = 75;

    /**
     * The typical colour of a tray piece: the middle value of every pixel in its box that isn't
     * background. Used to tell the bright held piece apart from the dark landing shadow under it.
     */
    static int pieceColor(int[] px, int w, int h, Slot s) {
        if (s == null) return 0;
        int bx = Math.max(0, s.left - 14), by = Math.max(0, s.top - 14);
        int bg = px[by * w + bx];
        int[] hr = new int[256], hg = new int[256], hb = new int[256];
        int n = 0;
        for (int y = Math.max(0, s.top); y < Math.min(h, s.bottom); y += 2)
            for (int x = Math.max(0, s.left); x < Math.min(w, s.right); x += 2) {
                int v = px[y * w + x];
                if (dist(v, bg) <= 46) continue;
                hr[red(v)]++;
                hg[green(v)]++;
                hb[blue(v)]++;
                n++;
            }
        if (n < 8) return 0;
        return 0xFF000000 | middle(hr, n) << 16 | middle(hg, n) << 8 | middle(hb, n);
    }

    private static int middle(int[] hist, int n) {
        int acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc * 2 >= n) return i;
        }
        return 255;
    }

    /** How far (in cells) from where we expect it a patch may be and still count as the piece. */
    static final float HELD_RADIUS = 3.5f;

    static float[] findHeld(int[] ref, int[] cur, int w, int h, Grid g, long refBoard, Slot from, int skipAbove, long shape,
                            float expRow, float expCol) {
        return findHeld(ref, cur, w, h, g, refBoard, from, skipAbove, shape, expRow, expCol, 0);
    }

    /**
     * @param color the held piece's own colour (see pieceColor), or 0. When given, only points that
     *              turned that colour count, so the game's dark landing shadow is ignored and the
     *              position found is where the held piece itself is drawn.
     */
    static float[] findHeld(int[] ref, int[] cur, int w, int h, Grid g, long refBoard, Slot from, int skipAbove, long shape,
                            float expRow, float expCol, int color) {
        return findHeld(ref, cur, w, h, g, refBoard, from, skipAbove, shape, expRow, expCol, color, HELD_RADIUS);
    }

    /** @param radius how far (cells) from the expected spot the piece may be */
    static float[] findHeld(int[] ref, int[] cur, int w, int h, Grid g, long refBoard, Slot from, int skipAbove, long shape,
                            float expRow, float expCol, int color, float radius) {
        float c = g.cell;
        if (c < 4) return null;
        // the board plus a margin: far enough for a piece being lined up, not down into the ads
        final int r0 = -4, r1 = 12, c0 = -2, c1 = 10, rows = r1 - r0, cols = c1 - c0, sub = HELD_SUB;
        final int sw = cols * sub;
        // per point: 0 = can't look here, 1 = unchanged, 2 = changed
        byte[] pt = new byte[rows * sub * sw];
        float[] cov = new float[rows * cols];
        float pad = c * 0.3f, st = c / sub;
        for (int rr = r0; rr < r1; rr++)
            for (int cc = c0; cc < c1; cc++) {
                float x = g.x0 + cc * c, y = g.y0 + rr * c;
                if (x < 0 || y < skipAbove || x + c > w || y + c > h) continue;
                if (rr >= 0 && rr < 8 && cc >= 0 && cc < 8 && (refBoard >>> (rr * 8 + cc) & 1L) != 0) continue;
                if (from != null && x < from.right + pad && x + c > from.left - pad
                        && y < from.bottom + pad && y + c > from.top - pad) continue;
                int changed = 0;
                for (int i = 0; i < sub; i++) {
                    int py = (int) (y + (i + 0.5f) * st);
                    int row = ((rr - r0) * sub + i) * sw + (cc - c0) * sub;
                    for (int j = 0; j < sub; j++) {
                        int k = py * w + (int) (x + (j + 0.5f) * st);
                        if (color != 0 && dist(ref[k], color) < HELD_COLOR) continue; // was that colour already: can't tell
                        boolean ch = dist(ref[k], cur[k]) > HELD_CHANGE && (color == 0 || dist(cur[k], color) < HELD_COLOR);
                        pt[row + j] = (byte) (ch ? 2 : 1);
                        if (ch) changed++;
                    }
                }
                float f = changed / (float) (sub * sub);
                if (f >= 0.15f) cov[(rr - r0) * cols + (cc - c0)] = f;
            }
        // biggest connected patch of changed cells (touching at sides or corners)
        int[] label = new int[rows * cols];
        int[] stack = new int[rows * cols];
        int best = 0, next = 0;
        float bestMass = 0, bestDist = Float.MAX_VALUE;
        boolean near = !Float.isNaN(expRow) && !Float.isNaN(expCol);
        for (int start = 0; start < cov.length; start++) {
            if (cov[start] == 0 || label[start] != 0) continue;
            int id = ++next, top = 0;
            float mass = 0, mr0 = 0, mc0 = 0;
            stack[top++] = start;
            label[start] = id;
            while (top > 0) {
                int k = stack[--top];
                mass += cov[k];
                int kr = k / cols, kc = k % cols;
                mr0 += cov[k] * (kr + r0 + 0.5f);
                mc0 += cov[k] * (kc + c0 + 0.5f);
                for (int dr = -1; dr <= 1; dr++)
                    for (int dc = -1; dc <= 1; dc++) {
                        int nr = kr + dr, nc = kc + dc;
                        if (nr < 0 || nc < 0 || nr >= rows || nc >= cols) continue;
                        int q = nr * cols + nc;
                        if (cov[q] == 0 || label[q] != 0) continue;
                        label[q] = id;
                        stack[top++] = q;
                    }
            }
            if (near) {
                if (mass < 0.6f) continue;
                float d = (float) Math.hypot(mr0 / mass - expRow, mc0 / mass - expCol);
                if (d < bestDist) {
                    bestDist = d;
                    bestMass = mass;
                    best = id;
                }
            } else if (mass > bestMass) {
                bestMass = mass;
                best = id;
            }
        }
        if (best == 0 || bestMass < 0.6f || (near && bestDist > radius)) return null;
        // centre of the changed points in that patch
        double sr = 0, sc = 0;
        int cnt = 0;
        for (int k = 0; k < cov.length; k++) {
            if (label[k] != best) continue;
            int kr = k / cols, kc = k % cols;
            for (int i = 0; i < sub; i++)
                for (int j = 0; j < sub; j++)
                    if (pt[(kr * sub + i) * sw + kc * sub + j] == 2) {
                        sr += kr + (i + 0.5) / sub;
                        sc += kc + (j + 0.5) / sub;
                        cnt++;
                    }
        }
        float cr = (float) (sr / cnt) + r0, ccol = (float) (sc / cnt) + c0;
        if (shape == 0) return new float[]{cr, ccol, bestMass};

        // slide the shape around the first guess and keep the best match
        int pn = Long.bitCount(shape), ph = 0, pw = 0;
        float mr = 0, mc = 0;
        for (int b = 0; b < 64; b++)
            if ((shape >>> b & 1L) != 0) {
                mr += b / 8 + 0.5f;
                mc += b % 8 + 0.5f;
                ph = Math.max(ph, b / 8 + 1);
                pw = Math.max(pw, b % 8 + 1);
            }
        mr /= pn;
        mc /= pn;
        float bestR = cr - mr, bestC = ccol - mc;
        // one fixed window of points for every candidate, big enough for the whole search
        int wr0 = Math.max(0, ((int) Math.floor(bestR) - 3 - r0) * sub), wr1 = Math.min(rows * sub, ((int) Math.floor(bestR) + ph + 3 - r0) * sub);
        int wc0 = Math.max(0, ((int) Math.floor(bestC) - 3 - c0) * sub), wc1 = Math.min(sw, ((int) Math.floor(bestC) + pw + 3 - c0) * sub);
        int[] win = {wr0, wr1, wc0, wc1};
        long bestErr = fitError(bestR - r0, bestC - c0, shape, pt, sw, sub, win);
        // coarse: +-1.5 cells in eighths; fine: +-0.125 in fiftieths, averaging equally good spots
        float aroundR = bestR, aroundC = bestC;
        for (float dr = -1.5f; dr <= 1.5001f; dr += 0.125f)
            for (float dc = -1.5f; dc <= 1.5001f; dc += 0.125f) {
                long e = fitError(aroundR + dr - r0, aroundC + dc - c0, shape, pt, sw, sub, win);
                if (e < bestErr) {
                    bestErr = e;
                    bestR = aroundR + dr;
                    bestC = aroundC + dc;
                }
            }
        aroundR = bestR;
        aroundC = bestC;
        double sumR = 0, sumC = 0;
        int ties = 0;
        for (float dr = -0.12f; dr <= 0.1201f; dr += 0.02f)
            for (float dc = -0.12f; dc <= 0.1201f; dc += 0.02f) {
                long e = fitError(aroundR + dr - r0, aroundC + dc - c0, shape, pt, sw, sub, win);
                if (e < bestErr) {
                    bestErr = e;
                    sumR = sumC = 0;
                    ties = 0;
                }
                if (e == bestErr) {
                    sumR += aroundR + dr;
                    sumC += aroundC + dc;
                    ties++;
                }
            }
        if (ties > 0) {
            bestR = (float) (sumR / ties);
            bestC = (float) (sumC / ties);
        }
        // does it really look like this piece? (the landing shadow next to it adds some mismatch)
        if (bestErr > pn * sub * sub * HELD_MAX_MISMATCH) return null;
        return new float[]{bestR + mr, bestC + mc, bestMass};
    }

    /** Most points that may disagree with the piece's shape, as a share of the piece's own area. */
    static final float HELD_MAX_MISMATCH = 1.0f;

    /** Points checked per cell side when looking for the held piece. */
    static final int HELD_SUB = 10;

    /**
     * How many points in the window disagree with a piece whose top-left is at (r, c) (in cells,
     * counted from the scanned area's corner): changed but outside the piece, or inside but unchanged.
     */
    private static long fitError(float r, float c, long shape, byte[] pt, int sw, int sub, int[] win) {
        long err = 0;
        for (int i = win[0]; i < win[1]; i++) {
            float py = (i + 0.5f) / sub - r;
            int a = py < 0 ? -1 : (int) py;
            int base = i * sw;
            for (int j = win[2]; j < win[3]; j++) {
                byte v = pt[base + j];
                if (v == 0) continue;
                boolean inside = false;
                if (a >= 0 && a < 8) {
                    float px = (j + 0.5f) / sub - c;
                    if (px >= 0) {
                        int b = (int) px;
                        inside = b < 8 && (shape >>> (a * 8 + b) & 1L) != 0;
                    }
                }
                if (inside != (v == 2)) err++;
            }
        }
        return err;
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

    // ------------------------------------------------------------------ the landing ghost

    /** How a board cell looks while a piece is held: still empty, the see-through ghost, or under the held piece. */
    private static final int EMPTY_LOOK = 0, GHOST_LOOK = 1, PIECE_LOOK = 2, OTHER_LOOK = 3;

    /**
     * While a piece is held over the board, the game draws a see-through copy of it (the "ghost")
     * on the exact cells it would land on if you let go now. Finding that ghost says precisely where
     * the piece goes: no fractions of a cell, no guessing.
     *
     * Each cell that was empty before the pickup is compared with the empty colour and the piece's
     * colour: about halfway between them is the ghost, all the way is the held piece itself (drawn
     * higher up, it can hide part of the ghost). The ghost is where the piece's shape fits on cells
     * that are ghost or hidden by the held piece, with as many ghost cells as possible.
     *
     * @param board      the board before the pickup
     * @param mask       the piece's cells, top-left at row 0 col 0 (bit r * 8 + c)
     * @param pieceColor the piece's colour in the tray
     * @param emptyColor the colour of an empty cell
     * @return {row, col} of the ghost's top-left cell, or null if there's no clear ghost
     */
    int[] findGhost(Grid g, long board, long mask, int pieceColor, int emptyColor) {
        int[] look = new int[64];
        int st = Math.max(1, (int) (g.cell / 14));
        int er = red(emptyColor), eg = green(emptyColor), eb = blue(emptyColor);
        float dr = red(pieceColor) - er, dg = green(pieceColor) - eg, db = blue(pieceColor) - eb;
        float len2 = dr * dr + dg * dg + db * db;
        if (len2 < 60 * 60) return null; // the piece looks too much like the board to tell
        for (int i = 0; i < 64; i++) {
            if ((board >>> i & 1L) != 0) {
                look[i] = OTHER_LOOK;
                continue;
            }
            int r = i / 8, c = i % 8;
            int m = medianIn(Math.round(g.cx(c + 0.25f)), Math.round(g.cy(r + 0.25f)), Math.round(g.cx(c + 0.75f)), Math.round(g.cy(r + 0.75f)), st);
            float vr = red(m) - er, vg = green(m) - eg, vb = blue(m) - eb;
            float a = (vr * dr + vg * dg + vb * db) / len2;          // 0: empty, 1: the piece's colour
            float or = vr - a * dr, og = vg - a * dg, ob = vb - a * db; // how far off that line
            float off = (float) Math.sqrt(or * or + og * og + ob * ob);
            if (off > 45 + 0.25f * Math.sqrt(len2)) look[i] = OTHER_LOOK;
            else if (a < 0.18f) look[i] = EMPTY_LOOK;
            else if (a < 0.8f) look[i] = GHOST_LOOK;
            else look[i] = PIECE_LOOK;
        }
        int pw = 0, ph = 0, cells = Long.bitCount(mask);
        for (int i = 0; i < 64; i++)
            if ((mask >>> i & 1L) != 0) {
                pw = Math.max(pw, i % 8 + 1);
                ph = Math.max(ph, i / 8 + 1);
            }
        int ghostsAll = 0;
        for (int v : look) if (v == GHOST_LOOK) ghostsAll++;
        if (ghostsAll == 0) return null;
        int bestScore = Integer.MIN_VALUE, bestR = -1, bestC = -1, bestGhosts = 0;
        for (int r = 0; r + ph <= 8; r++)
            for (int c = 0; c + pw <= 8; c++) {
                long spot = mask << (r * 8 + c);
                if ((spot & board) != 0) continue;
                int ghosts = 0;
                boolean fits = true;
                for (int i = 0; i < 64 && fits; i++) {
                    if ((spot >>> i & 1L) == 0) continue;
                    if (look[i] == GHOST_LOOK) ghosts++;
                    else if (look[i] != PIECE_LOOK) fits = false;
                }
                if (!fits || ghosts == 0) continue;
                int score = ghosts * 2 - (ghostsAll - ghosts); // ghost cells left over count against it
                if (score > bestScore) {
                    bestScore = score;
                    bestR = r;
                    bestC = c;
                    bestGhosts = ghosts;
                }
            }
        if (bestR < 0) return null;
        // enough of the ghost must be visible, and not much ghost-looking left elsewhere
        if (bestGhosts * 3 < cells || ghostsAll - bestGhosts > Math.max(1, bestGhosts / 2)) return null;
        return new int[]{bestR, bestC};
    }

    private int[] medianBuf = new int[64];

    /** Per-channel median colour of the points in a rectangle, every step pixels. */
    private int medianIn(int x0, int y0, int x1, int y1, int step) {
        int n = 0;
        for (int y = y0; y <= y1; y += step)
            for (int x = x0; x <= x1; x += step) {
                if (n == medianBuf.length) medianBuf = Arrays.copyOf(medianBuf, n * 2);
                medianBuf[n++] = at(x, y);
            }
        return median(medianBuf, n);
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
        return read(box, trayScale, false);
    }

    /** @param sure the tray scale was learned from a real placement: stick to it */
    public Reading read(int[] box, float trayScale, boolean sure) {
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
        readTray(out, trayScale, sure);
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
                // median, not mean: a sparkle over part of a cell doesn't change it
                means[r * 8 + c] = medianIn(cx0, cy0, cx1, cy1, st);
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

    /**
     * At least one tray block's worth: big enough both ways and mostly solid. Effects like sparkles,
     * glints and thin streaks around the tray fail this.
     */
    private static boolean blockLike(Blob bl, float cell, int step, double minArea) {
        if (bl.n < minArea) return false;
        float bw = bl.r - bl.l + step, bh = bl.b - bl.t + step;
        if (Math.min(bw, bh) < cell * 0.25f) return false;
        double box = (double) (bw / step) * (bh / step);
        return bl.n >= box * 0.3;
    }

    private void readTray(Reading out, float knownScale, boolean sure) {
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
                if (!blockLike(bl, cell, step, minArea)) continue; // sparkles and glints aren't pieces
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
                    if (used.contains(bl) || !blockLike(bl, cell, step, minArea)) continue;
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
        List<Double> cands = sure ? new ArrayList<>() : scaleCandidates(perSlot, cell, step);
        if (knownScale > 0) cands.add(0, (double) knownScale);
        if (cands.isEmpty()) cands.add(TYPICAL_TRAY);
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
            else err += Math.abs(sc - TYPICAL_TRAY) * 0.05; // a mild nudge towards the usual tray size
            if (err < bestErr - 1e-9) {
                bestErr = err;
                best = tryS;
                bestScale = (float) sc;
            }
        }
        out.trayScale = bestScale;
        for (int s = 0; s < 3; s++) if (best[s] != null && best[s].piece != null) out.slots[s] = best[s];
    }

    /**
     * Learns the tray block size from a piece that was really placed. The board is read reliably at
     * full size, so the cells a placement added show the piece's true shape. Dividing the tray
     * picture's size by that shape's size in blocks gives the exact tray block size, with no guessing.
     *
     * @param before the reading just before the piece was placed
     * @param after  the reading just after
     * @return tray block size / board cell size, or 0 if this change doesn't tell us for sure
     */
    static float learnTrayScale(Reading before, Reading after) {
        if (before == null || after == null || before.grid == null) return 0;
        long b0 = before.board, b1 = after.board;
        if (b0 == b1) return 0;
        float cell = before.grid.cell;
        // what shapes could have made this change? {w, h} of each
        List<int[]> shapes = new ArrayList<>();
        long gained = b1 & ~b0, lost = b0 & ~b1;
        if (lost == 0) {
            // no lines cleared: the new cells are the piece itself
            int minR = 8, minC = 8, maxR = -1, maxC = -1;
            for (int i = 0; i < 64; i++)
                if ((gained >>> i & 1L) != 0) {
                    minR = Math.min(minR, i / 8);
                    maxR = Math.max(maxR, i / 8);
                    minC = Math.min(minC, i % 8);
                    maxC = Math.max(maxC, i % 8);
                }
            if (maxR - minR > 4 || maxC - minC > 4) return 0;
            shapes.add(new int[]{maxC - minC + 1, maxR - minR + 1});
        } else {
            // lines were cleared: find which known pieces, placed where, give exactly this board
            for (BlastEngine.Piece p : BlastEngine.CATALOG) {
                for (long spot : p.spots) {
                    if ((b0 & spot) != 0 || BlastEngine.place(b0, spot, null) != b1) continue;
                    boolean dup = false;
                    for (int[] d : shapes) dup |= d[0] == p.w && d[1] == p.h;
                    if (!dup) shapes.add(new int[]{p.w, p.h});
                    break;
                }
            }
        }
        if (shapes.isEmpty()) return 0;
        // which tray piece was it? prefer the slots that just emptied
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < 3; i++) if (before.slots[i] != null && after.slots[i] == null) slots.add(i);
        if (slots.size() > 1) return 0; // more than one piece placed between looks: can't tell
        if (slots.isEmpty()) for (int i = 0; i < 3; i++) if (before.slots[i] != null) slots.add(i);
        float lo = Float.MAX_VALUE, hi = 0, sum = 0;
        int n = 0;
        for (int i : slots) {
            Slot sl = before.slots[i];
            for (int[] d : shapes) {
                float sx = (sl.right - sl.left) / (d[0] * cell), sy = (sl.bottom - sl.top) / (d[1] * cell);
                if (Math.abs(sx - sy) > Math.max(sx, sy) * 0.15f) continue;
                float sc = (sx + sy) / 2;
                if (sc < 0.3f || sc > 1.1f) continue;
                lo = Math.min(lo, sc);
                hi = Math.max(hi, sc);
                sum += sc;
                n++;
            }
        }
        // only when every way of explaining it agrees
        if (n == 0 || hi - lo > lo * 0.06f) return 0;
        return sum / n;
    }

    /** Tray block size / board cell size measured on a real phone (1080 x 2340): 53.6 / 119.5. */
    static final double TYPICAL_TRAY = 0.45;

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
