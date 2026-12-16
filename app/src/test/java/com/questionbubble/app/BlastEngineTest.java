package com.questionbubble.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.questionbubble.app.BlastEngine.Move;
import com.questionbubble.app.BlastEngine.Piece;
import com.questionbubble.app.BlastEngine.Plan;

import java.util.Random;

import org.junit.Test;

public class BlastEngineTest {

    private static Piece named(String name) {
        for (Piece p : BlastEngine.CATALOG) if (p.name.equals(name)) return p;
        throw new AssertionError(name);
    }

    @Test
    public void fullRowsAndColumnsClear() {
        long row3 = 0xFFL << 24;
        assertEquals(0L, BlastEngine.clearLines(row3));
        long col5 = BlastEngine.COL0 << 5;
        assertEquals(0L, BlastEngine.clearLines(col5));
        // a row and a column at once, sharing a cell
        int[] n = new int[1];
        long almost = (row3 | col5) & ~(1L << (3 * 8 + 5));
        assertEquals(0L, BlastEngine.place(almost, 1L << (3 * 8 + 5), n));
        assertEquals(2, n[0]);
    }

    @Test
    public void plansAreLegalAndUseEveryPiece() {
        long board = 0;
        Piece[] tray = {named("sq3"), named("line5"), named("T1")};
        Plan plan = new BlastEngine().solve(board, tray);
        assertTrue(plan.complete);
        assertEquals(3, plan.moves.size());
        long b = board;
        for (Move m : plan.moves) {
            long spot = m.piece.mask << (m.row * 8 + m.col);
            assertEquals("piece overlaps", 0, b & spot);
            b = BlastEngine.place(b, spot, null);
            assertEquals(b, m.after);
        }
    }

    @Test
    public void takesTheLineClear() {
        // bottom row full except the last two cells: a 1x2 should finish it
        long board = 0x3FL << 56;
        Plan plan = new BlastEngine().solve(board, new Piece[]{named("line2"), null, null});
        assertEquals(1, plan.moves.size());
        Move m = plan.moves.get(0);
        assertEquals(1, m.cleared);
        assertEquals(0L, plan.finalBoard(board));
    }

    @Test
    public void reportsWhenNothingFits() {
        // checkerboard: no 2-cell piece fits
        long board = 0xAA55AA55AA55AA55L;
        Plan plan = new BlastEngine().solve(board, new Piece[]{named("line2"), named("sq2"), named("line3")});
        assertTrue(plan.moves.isEmpty());
        assertFalse(plan.complete);
    }

    @Test
    public void readsShapesFromAGrid() {
        boolean[][] g = new boolean[5][5];
        g[1][1] = g[1][2] = g[1][3] = g[2][2] = true; // a T, off-centre in the grid
        Piece p = BlastEngine.fromGrid(g);
        assertNotNull(p);
        assertEquals("T1", p.name);
    }

    @Test
    public void survivesLongGamesOfRandomPieces() {
        BlastEngine e = new BlastEngine();
        Piece[] cat = BlastEngine.CATALOG;
        double tw = 0;
        for (Piece p : cat) tw += p.weight;
        int total = 0, games = 8;
        for (int g = 0; g < games; g++) {
            Random rnd = new Random(77 + g);
            long b = 0;
            int trays = 0;
            while (trays < 150) {
                Piece[] t = new Piece[3];
                for (int i = 0; i < 3; i++) {
                    double x = rnd.nextDouble() * tw;
                    for (Piece p : cat) {
                        x -= p.weight;
                        if (x <= 0) {
                            t[i] = p;
                            break;
                        }
                    }
                    if (t[i] == null) t[i] = cat[0];
                }
                Plan pl = e.solve(b, t);
                if (!pl.complete) break;
                b = pl.finalBoard(b);
                trays++;
            }
            total += trays;
        }
        // uniformly random trays are much harsher than the real game; this guards against regressions
        assertTrue("average trays survived: " + (total / (double) games), total / (double) games > 80);
    }
}
