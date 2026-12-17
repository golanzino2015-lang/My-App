package com.questionbubble.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.Random;

import org.junit.Test;

/** Draws a held piece floating over the board at in-between positions and checks we find its middle. */
public class BlastHeldTest {

    static final int W = 1080, H = 2200, BG = 0xFF2B3A80, EMPTY = 0xFF1E2550;
    static final BlastVision.Grid G = new BlastVision.Grid(60, 600, 120, 1);

    static int[] screen(long board) {
        int[] px = new int[W * H];
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) px[y * W + x] = BG + (y / 40) * 0x10101 % 0x080808;
        for (int r = 0; r < 8; r++)
            for (int c = 0; c < 8; c++) fill(px, G.cx(c) + 3, G.cy(r) + 3, 114, 114, (board >>> (r * 8 + c) & 1) != 0 ? 0xFF3FC8E6 : EMPTY);
        return px;
    }

    static void fill(int[] px, float x, float y, float w, float h, int color) {
        for (int yy = Math.max(0, (int) y); yy < Math.min(H, (int) (y + h)); yy++)
            for (int xx = Math.max(0, (int) x); xx < Math.min(W, (int) (x + w)); xx++) px[yy * W + xx] = color;
    }

    /** Draw piece cells (row, col pairs) with its top-left at fractional board position (r0, c0). */
    static void piece(int[] px, int[][] cells, float r0, float c0, int color) {
        for (int[] rc : cells) fill(px, G.cx(c0 + rc[1]) + 4, G.cy(r0 + rc[0]) + 4, 112, 112, color);
    }

    static final int[][] L = {{0, 0}, {1, 0}, {2, 0}, {2, 1}};
    static final long L_MASK = 1L | 1L << 8 | 1L << 16 | 1L << 17;

    @Test
    public void findsTheMiddleOfAFloatingPiece() {
        Random rnd = new Random(3);
        long board = 0x8100000000000081L | (1L << 27) | 0x00FF000000000000L | 0x0000000018000000L;
        int[] ref = screen(board);
        float maxErr = 0;
        for (int i = 0; i < 200; i++) {
            float r0 = -2 + rnd.nextFloat() * 9, c0 = rnd.nextFloat() * 6;
            int[] cur = ref.clone();
            piece(cur, L, r0, c0, 0xFFE84B4B);
            float[] seen = BlastVision.findHeld(ref, cur, W, H, G, board, null, 0, L_MASK);
            assertNotNull(seen);
            // the L's centre of mass
            float massRow = r0 + (0.5f + 1.5f + 2.5f + 2.5f) / 4, massCol = c0 + (0.5f * 3 + 1.5f) / 4;
            maxErr = Math.max(maxErr, Math.max(Math.abs(massRow - seen[0]), Math.abs(massCol - seen[1])));
        }
        System.out.println("held piece: worst error " + maxErr + " cells");
        // the game snaps to the nearest cell, so anything well under half a cell lands right
        assertEquals(0, maxErr, 0.15f);
    }

    @Test
    public void ignoresTheTraySlotAndThePill() {
        int[] ref = screen(0);
        int[] cur = ref.clone();
        BlastVision.Slot from = new BlastVision.Slot();
        from.left = 400;
        from.top = 1700;
        from.right = 560;
        from.bottom = 1860;
        fill(cur, 400, 1700, 160, 160, BG); // the piece left its slot
        fill(cur, 300, 20, 480, 100, 0xFFFFFFFF); // our pill changed
        assertNull(BlastVision.findHeld(ref, cur, W, H, G, 0, from, 140, L_MASK));
    }

    @Test
    public void looksNearTheFingerNotAtOtherThingsThatMove() {
        int[] ref = screen(0);
        int[] cur = ref.clone();
        int[][] dot = {{0, 0}};
        piece(cur, dot, 5.2f, 2.3f, 0xFFE84B4B);
        // something big changing elsewhere (an animated ad, a video)
        fill(cur, 60, G.cy(9.5f), 900, 300, 0xFFFFFFFF);
        float[] seen = BlastVision.findHeld(ref, cur, W, H, G, 0, null, 0, 1L, 5.5f, 2.5f);
        assertNotNull(seen);
        assertEquals(5.7f, seen[0], 0.15f);
        assertEquals(2.8f, seen[1], 0.15f);
        // looking somewhere with nothing like the piece finds nothing, rather than a wrong thing
        assertNull(BlastVision.findHeld(ref, cur, W, H, G, 0, null, 0, 1L, 1f, 6f));
    }

    @Test
    public void followsTheHeldPieceNotItsShadow() {
        int[] ref = screen(0);
        int[] cur = ref.clone();
        // the game's dark landing shadow on the grid, and the bright held piece drawn a bit off it
        piece(cur, L, 3f, 2f, 0xFF5A2A30);
        piece(cur, L, 3.3f, 2.25f, 0xFFE84B4B);
        float[] seen = BlastVision.findHeld(ref, cur, W, H, G, 0, null, 0, L_MASK, 4.8f, 3f, 0xFFE84B4B);
        assertNotNull(seen);
        assertEquals(3.3f + 1.75f, seen[0], 0.12f);
        assertEquals(2.25f + 0.75f, seen[1], 0.12f);
    }
}
