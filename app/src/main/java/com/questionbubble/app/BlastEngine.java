package com.questionbubble.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Our own Block Blast engine (no Android code, so it can be tested on a computer).
 *
 * The 8x8 board is one 64-bit number: bit (row * 8 + col) is set when that cell is filled,
 * row 0 at the top. For the pieces in the tray it tries every order and every position of every
 * piece, clearing full rows and columns after each placement exactly like the game does. With
 * three small pieces on an open board that is well over a million move sequences per turn. Every
 * finished board gets a fast score; the best few hundred then get a deeper check of how many
 * future pieces still fit, and the best plan wins.
 */
public final class BlastEngine {

    public static final int N = 8;
    static final long FULL = -1L;
    static final long COL0 = 0x0101010101010101L;
    static final long COL7 = COL0 << 7;
    static final long ROW0 = 0xFFL;

    // ------------------------------------------------------------------ pieces

    /** A shape. Cells are (row, col) from its top-left corner. */
    public static final class Piece {
        public final String name;
        public final int w, h, cells;
        /** The shape at the board's top-left corner. */
        public final long mask;
        /** Every position on an 8x8 board: mask, and the top-left row / col it sits at. */
        final long[] spots;
        final byte[] spotRow, spotCol;
        /** How often the game deals it, relative to the others (used to plan ahead). */
        public final double weight;

        Piece(String name, long mask, int w, int h, double weight) {
            this.name = name;
            this.mask = mask;
            this.w = w;
            this.h = h;
            this.cells = Long.bitCount(mask);
            this.weight = weight;
            int n = (N - w + 1) * (N - h + 1);
            spots = new long[n];
            spotRow = new byte[n];
            spotCol = new byte[n];
            int i = 0;
            for (int r = 0; r + h <= N; r++) {
                for (int c = 0; c + w <= N; c++) {
                    spots[i] = mask << (r * N + c);
                    spotRow[i] = (byte) r;
                    spotCol[i] = (byte) c;
                    i++;
                }
            }
        }

        public boolean filled(int r, int c) {
            return r >= 0 && c >= 0 && r < h && c < w && ((mask >>> (r * N + c)) & 1L) != 0;
        }

        /** True when the piece fits somewhere on the board. */
        public boolean fits(long board) {
            for (long s : spots) if ((board & s) == 0) return true;
            return false;
        }

        public boolean sameShape(Piece o) {
            return o != null && o.mask == mask && o.w == w && o.h == h;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            for (int r = 0; r < h; r++) {
                if (r > 0) sb.append('|');
                for (int c = 0; c < w; c++) sb.append(filled(r, c) ? 'X' : '.');
            }
            return sb.toString();
        }
    }

    /** "XX.|.XX" -> piece. Rows are separated by '|', 'X' is a block. */
    public static Piece parse(String name, String pattern, double weight) {
        String[] rows = pattern.split("\\|");
        int h = rows.length, w = 0;
        for (String r : rows) w = Math.max(w, r.length());
        long m = 0;
        for (int r = 0; r < h; r++)
            for (int c = 0; c < rows[r].length(); c++)
                if (rows[r].charAt(c) == 'X') m |= 1L << (r * N + c);
        return new Piece(name, m, w, h, weight);
    }

    /** A piece from a grid read off the screen ([row][col], true = block), trimmed to its box. */
    public static Piece fromGrid(boolean[][] g) {
        int r0 = 99, r1 = -1, c0 = 99, c1 = -1;
        for (int r = 0; r < g.length; r++)
            for (int c = 0; c < g[r].length; c++)
                if (g[r][c]) {
                    r0 = Math.min(r0, r);
                    r1 = Math.max(r1, r);
                    c0 = Math.min(c0, c);
                    c1 = Math.max(c1, c);
                }
        if (r1 < 0 || r1 - r0 >= N || c1 - c0 >= N) return null;
        long m = 0;
        for (int r = r0; r <= r1; r++)
            for (int c = c0; c <= c1; c++)
                if (g[r][c]) m |= 1L << ((r - r0) * N + (c - c0));
        Piece known = catalogMatch(m, c1 - c0 + 1, r1 - r0 + 1);
        return known != null ? known : new Piece("custom", m, c1 - c0 + 1, r1 - r0 + 1, 0.5);
    }

    /**
     * The shapes Block Blast deals: lines, squares, rectangles, L / J, T, S / Z and the big corner,
     * in every rotation the game uses. Anything else read off the screen still works (see fromGrid);
     * this list is only used to plan for pieces that haven't been dealt yet.
     */
    public static final Piece[] CATALOG = buildCatalog();

    private static Piece[] buildCatalog() {
        List<Piece> l = new ArrayList<>();
        l.add(parse("dot", "X", 0.6));
        l.add(parse("line2", "XX", 1));
        l.add(parse("line2v", "X|X", 1));
        l.add(parse("line3", "XXX", 1));
        l.add(parse("line3v", "X|X|X", 1));
        l.add(parse("line4", "XXXX", 1));
        l.add(parse("line4v", "X|X|X|X", 1));
        l.add(parse("line5", "XXXXX", 0.9));
        l.add(parse("line5v", "X|X|X|X|X", 0.9));
        l.add(parse("sq2", "XX|XX", 1.2));
        l.add(parse("sq3", "XXX|XXX|XXX", 0.9));
        l.add(parse("rect23", "XXX|XXX", 0.9));
        l.add(parse("rect32", "XX|XX|XX", 0.9));
        l.add(parse("l3a", "XX|X.", 0.8));
        l.add(parse("l3b", "XX|.X", 0.8));
        l.add(parse("l3c", "X.|XX", 0.8));
        l.add(parse("l3d", ".X|XX", 0.8));
        l.add(parse("L1", "X.|X.|XX", 0.6));
        l.add(parse("L2", "XXX|X..", 0.6));
        l.add(parse("L3", "XX|.X|.X", 0.6));
        l.add(parse("L4", "..X|XXX", 0.6));
        l.add(parse("J1", ".X|.X|XX", 0.6));
        l.add(parse("J2", "X..|XXX", 0.6));
        l.add(parse("J3", "XX|X.|X.", 0.6));
        l.add(parse("J4", "XXX|..X", 0.6));
        l.add(parse("T1", "XXX|.X.", 0.6));
        l.add(parse("T2", ".X.|XXX", 0.6));
        l.add(parse("T3", "X.|XX|X.", 0.6));
        l.add(parse("T4", ".X|XX|.X", 0.6));
        l.add(parse("S1", ".XX|XX.", 0.5));
        l.add(parse("S2", "X.|XX|.X", 0.5));
        l.add(parse("Z1", "XX.|.XX", 0.5));
        l.add(parse("Z2", ".X|XX|X.", 0.5));
        l.add(parse("C1", "XXX|X..|X..", 0.6));
        l.add(parse("C2", "XXX|..X|..X", 0.6));
        l.add(parse("C3", "X..|X..|XXX", 0.6));
        l.add(parse("C4", "..X|..X|XXX", 0.6));
        return l.toArray(new Piece[0]);
    }

    static Piece catalogMatch(long mask, int w, int h) {
        for (Piece p : CATALOG) if (p.mask == mask && p.w == w && p.h == h) return p;
        return null;
    }

    // ------------------------------------------------------------------ board rules

    /** Result of placing a piece: the new board in the low part, lines cleared in clears[0]. */
    static long place(long board, long spot, int[] clears) {
        long b = board | spot;
        long clear = 0;
        int n = 0;
        for (int r = 0; r < N; r++) {
            long row = ROW0 << (r * N);
            if ((b & row) == row) {
                clear |= row;
                n++;
            }
        }
        for (int c = 0; c < N; c++) {
            long col = COL0 << c;
            if ((b & col) == col) {
                clear |= col;
                n++;
            }
        }
        if (clears != null) clears[0] = n;
        return b & ~clear;
    }

    public static long clearLines(long board) {
        return place(board, 0, null);
    }

    // ------------------------------------------------------------------ plans

    /** One placement: which tray slot, and the top-left cell the piece goes on. */
    public static final class Move {
        public final int slot, row, col;
        public final Piece piece;
        /** The board right after this move (lines already cleared). */
        public final long after;
        public final int cleared;

        Move(int slot, Piece piece, int row, int col, long after, int cleared) {
            this.slot = slot;
            this.piece = piece;
            this.row = row;
            this.col = col;
            this.after = after;
            this.cleared = cleared;
        }

        @Override
        public String toString() {
            return "slot " + slot + " " + piece.name + " -> r" + row + " c" + col
                    + (cleared > 0 ? " (clears " + cleared + ")" : "");
        }
    }

    public static final class Plan {
        public final List<Move> moves;
        public final double score;
        /** True when every piece in the tray gets placed. */
        public final boolean complete;
        public final long sequencesTried;

        Plan(List<Move> moves, double score, boolean complete, long tried) {
            this.moves = moves;
            this.score = score;
            this.complete = complete;
            this.sequencesTried = tried;
        }

        public long finalBoard(long start) {
            return moves.isEmpty() ? start : moves.get(moves.size() - 1).after;
        }
    }

    // search state
    private Piece[] tray;
    private int[] traySlot;
    private int[] order;
    private final int[] pathSpot = new int[3];
    private final long[] pathBoard = new long[3];
    private final int[] pathClears = new int[3];
    private long tried;
    private int bestDepth;

    private static final int KEEP = 256;
    private final double[] candScore = new double[KEEP];
    private final long[] candBoard = new long[KEEP];
    private final int[][] candOrder = new int[KEEP][3];
    private final int[][] candSpot = new int[KEEP][3];
    private final int[] candDepth = new int[KEEP];
    private final int[] candClears = new int[KEEP];
    private int candCount;
    private int worst; // index of the lowest-scoring kept candidate

    private final int[] clearsTmp = new int[1];

    /**
     * Find the best way to place the tray. pieces[i] may be null for an empty slot (a piece already
     * used). Returns a plan with no moves when nothing fits.
     */
    public synchronized Plan solve(long board, Piece[] pieces) {
        List<Piece> ps = new ArrayList<>();
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < pieces.length; i++) {
            if (pieces[i] != null) {
                ps.add(pieces[i]);
                slots.add(i);
            }
        }
        int k = ps.size();
        tray = ps.toArray(new Piece[0]);
        traySlot = new int[k];
        for (int i = 0; i < k; i++) traySlot[i] = slots.get(i);
        tried = 0;
        bestDepth = 0;
        candCount = 0;
        if (k == 0) return new Plan(new ArrayList<>(), 0, true, 0);

        // every order of the pieces, skipping orders that are the same because two pieces match
        List<int[]> orders = permutations(k);
        List<int[]> unique = new ArrayList<>();
        outer:
        for (int[] o : orders) {
            for (int[] u : unique) {
                boolean same = true;
                for (int i = 0; i < k; i++) if (!tray[o[i]].sameShape(tray[u[i]])) same = false;
                if (same) continue outer;
            }
            unique.add(o);
        }
        for (int[] o : unique) {
            order = o;
            dfs(board, 0, 0, k);
        }

        // deeper look at the best finished boards
        int best = -1;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < candCount; i++) {
            double s = candScore[i] + (candDepth[i] == bestDepth ? futureScore(candBoard[i]) : 0);
            if (s > bestScore) {
                bestScore = s;
                best = i;
            }
        }
        List<Move> moves = new ArrayList<>();
        if (best >= 0) {
            long b = board;
            for (int d = 0; d < candDepth[best]; d++) {
                int pi = candOrder[best][d];
                Piece p = tray[pi];
                int si = candSpot[best][d];
                long nb = place(b, p.spots[si], clearsTmp);
                moves.add(new Move(traySlot[pi], p, p.spotRow[si], p.spotCol[si], nb, clearsTmp[0]));
                b = nb;
            }
        }
        return new Plan(moves, bestScore, bestDepth == k, tried);
    }

    private void dfs(long board, int depth, int clears, int k) {
        if (depth == k) {
            tried++;
            consider(board, depth, clears);
            return;
        }
        Piece p = tray[order[depth]];
        boolean any = false;
        long[] spots = p.spots;
        for (int i = 0; i < spots.length; i++) {
            long s = spots[i];
            if ((board & s) != 0) continue;
            any = true;
            long nb = place(board, s, clearsTmp);
            int c = clearsTmp[0];
            pathSpot[depth] = i;
            pathBoard[depth] = nb;
            pathClears[depth] = c;
            dfs(nb, depth + 1, clears + comboValue(c), k);
        }
        if (!any) {
            // this order gets stuck here: keep it only as a fallback for when nothing places all
            tried++;
            consider(board, depth, clears);
        }
    }

    /** Clearing several lines at once scores more (and Block Blast rewards combos). */
    private static int comboValue(int lines) {
        return lines == 0 ? 0 : lines * lines + lines;
    }

    private void consider(long board, int depth, int clears) {
        if (depth < bestDepth) return;
        if (depth > bestDepth) {
            bestDepth = depth;
            candCount = 0;
        }
        double s = quickScore(board) + clears * W_CLEAR;
        if (candCount < KEEP) {
            store(candCount, board, depth, clears, s);
            candCount++;
            if (candCount == KEEP) findWorst();
            return;
        }
        if (s <= candScore[worst]) return;
        // the same final board reached another way: keep only one
        for (int i = 0; i < candCount; i++) if (candBoard[i] == board && candScore[i] >= s) return;
        store(worst, board, depth, clears, s);
        findWorst();
    }

    private void store(int i, long board, int depth, int clears, double s) {
        candScore[i] = s;
        candBoard[i] = board;
        candDepth[i] = depth;
        candClears[i] = clears;
        for (int d = 0; d < depth; d++) {
            candOrder[i][d] = order[d];
            candSpot[i][d] = pathSpot[d];
        }
    }

    private void findWorst() {
        worst = 0;
        for (int i = 1; i < candCount; i++) if (candScore[i] < candScore[worst]) worst = i;
    }

    private static List<int[]> permutations(int k) {
        List<int[]> out = new ArrayList<>();
        permute(new int[k], new boolean[k], 0, k, out);
        return out;
    }

    private static void permute(int[] cur, boolean[] used, int d, int k, List<int[]> out) {
        if (d == k) {
            out.add(cur.clone());
            return;
        }
        for (int i = 0; i < k; i++) {
            if (used[i]) continue;
            used[i] = true;
            cur[d] = i;
            permute(cur, used, d + 1, k, out);
            used[i] = false;
        }
    }

    // ------------------------------------------------------------------ scoring

    // Weights, tuned by self-play (see BlastEngineTest).
    static double W_CLEAR = 6.0;
    static double W_EMPTY = 1.0;
    static double W_ISOLATED = 9.0;
    static double W_TRANSITION = 1.1;
    static double W_SQ3 = 14.0;
    static double W_LINE5 = 5.2;
    static double W_RECT = 4.0;
    static double W_FUTURE = 30.0;

    /** Fast board score: open space, few lonely holes, smooth edges, room for the big pieces. */
    static double quickScore(long b) {
        long e = ~b;
        int empty = Long.bitCount(e);
        // empty cells with no empty neighbour: only a single block can ever fill them
        long nb = (e << 8) | (e >>> 8) | ((e << 1) & ~COL0) | ((e >>> 1) & ~COL7);
        int isolated = Long.bitCount(e & ~nb);
        // filled / empty edges between neighbours, walls counting as filled
        int trans = Long.bitCount((b ^ (b >>> 1)) & ~COL7) + Long.bitCount((b ^ (b >>> 8)) & 0x00FFFFFFFFFFFFFFL)
                + Long.bitCount(e & COL0) + Long.bitCount(e & COL7)
                + Long.bitCount(e & ROW0) + Long.bitCount(e & (ROW0 << 56));
        double s = empty * W_EMPTY - isolated * W_ISOLATED - trans * W_TRANSITION;
        if (hasSquare3(e)) s += W_SQ3;
        if (hasRun5H(e)) s += W_LINE5 * 0.5;
        if (hasRun5V(e)) s += W_LINE5 * 0.5;
        if (hasRect(e)) s += W_RECT;
        return s;
    }

    // e = empty cells. Shifting right by 1 moves col c+1 onto col c (masking stops row wrap).
    private static long right1(long e) {
        return (e >>> 1) & ~COL7;
    }

    private static long run3H(long e) {
        return e & right1(e) & right1(right1(e));
    }

    static boolean hasSquare3(long e) {
        long h = run3H(e);
        return (h & (h >>> 8) & (h >>> 16)) != 0;
    }

    static boolean hasRun5H(long e) {
        long r = e;
        long s = e;
        for (int i = 0; i < 4; i++) {
            s = right1(s);
            r &= s;
        }
        return r != 0;
    }

    static boolean hasRun5V(long e) {
        return (e & (e >>> 8) & (e >>> 16) & (e >>> 24) & (e >>> 32)) != 0;
    }

    /** Room for a 2x3 or a 3x2 rectangle. */
    static boolean hasRect(long e) {
        long h3 = run3H(e);
        if ((h3 & (h3 >>> 8)) != 0) return true;
        long h2 = e & right1(e);
        return (h2 & (h2 >>> 8) & (h2 >>> 16)) != 0;
    }

    /** How much of the catalog still fits: the big, awkward pieces matter most. */
    static double futureScore(long b) {
        double total = 0, fit = 0;
        for (Piece p : CATALOG) {
            double w = p.weight * (1 + p.cells / 3.0);
            total += w;
            if (p.fits(b)) fit += w;
        }
        return W_FUTURE * fit / total;
    }

    // ------------------------------------------------------------------ helpers

    public static String boardString(long b) {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < N; r++) {
            for (int c = 0; c < N; c++) sb.append(((b >>> (r * N + c)) & 1L) != 0 ? '#' : '.');
            sb.append('\n');
        }
        return sb.toString();
    }

    public static long boardFrom(boolean[][] cells) {
        long b = 0;
        for (int r = 0; r < N; r++)
            for (int c = 0; c < N; c++)
                if (cells[r][c]) b |= 1L << (r * N + c);
        return b;
    }

    public static boolean cell(long b, int r, int c) {
        return ((b >>> (r * N + c)) & 1L) != 0;
    }

    static String describe(Piece[] ps) {
        return Arrays.toString(ps);
    }
}
