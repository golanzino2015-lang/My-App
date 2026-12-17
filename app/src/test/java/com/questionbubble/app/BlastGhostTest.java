package com.questionbubble.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;

import java.util.Random;

import org.junit.Test;

/** Draws the game's see-through landing ghost (with the held piece floating above it) and checks it's found exactly. */
public class BlastGhostTest {

    static final int PIECE = 0xFFE66D21, EMPTY = BlastHeldTest.EMPTY;

    static int blend(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 255) * t + ((b >> 16) & 255) * (1 - t));
        int g = Math.round(((a >> 8) & 255) * t + ((b >> 8) & 255) * (1 - t));
        int bl = Math.round((a & 255) * t + (b & 255) * (1 - t));
        return 0xFF000000 | r << 16 | g << 8 | bl;
    }

    @Test
    public void findsTheGhostUnderTheHeldPiece() {
        Random rnd = new Random(11);
        long board = 0x8100000000000081L | (1L << 27) | 0x00FF000000000000L;
        int found = 0, tries = 0;
        for (int i = 0; i < 300; i++) {
            int r = rnd.nextInt(6), c = rnd.nextInt(7);
            long spot = BlastHeldTest.L_MASK << (r * 8 + c);
            if ((spot & board) != 0) continue;
            tries++;
            int[] px = BlastHeldTest.screen(board);
            float alpha = 0.35f + rnd.nextFloat() * 0.3f;
            BlastHeldTest.piece(px, BlastHeldTest.L, r, c, blend(PIECE, EMPTY, alpha)); // the ghost
            // the held piece, drawn about 2 cells higher and a little off, can hide part of the ghost
            BlastHeldTest.piece(px, BlastHeldTest.L, r - 1.6f - rnd.nextFloat() * 0.8f, c + rnd.nextFloat() * 0.8f - 0.4f, PIECE);
            int[] g = new BlastVision(px, BlastHeldTest.W, BlastHeldTest.H).findGhost(BlastHeldTest.G, board, BlastHeldTest.L_MASK, PIECE, EMPTY);
            if (g != null) {
                assertArrayEquals("ghost at " + r + "," + c, new int[]{r, c}, g);
                found++;
            }
        }
        System.out.println("ghost found exactly in " + found + " of " + tries);
        org.junit.Assert.assertTrue(found >= tries * 0.9);
    }

    @Test
    public void noGhostNoAnswer() {
        long board = 0x8100000000000081L;
        int[] px = BlastHeldTest.screen(board);
        BlastHeldTest.piece(px, BlastHeldTest.L, 2.3f, 3.2f, PIECE); // held piece only, no ghost
        assertNull(new BlastVision(px, BlastHeldTest.W, BlastHeldTest.H).findGhost(BlastHeldTest.G, board, BlastHeldTest.L_MASK, PIECE, EMPTY));
    }
}
