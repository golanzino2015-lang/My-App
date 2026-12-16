package com.questionbubble.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The tray block size is measured from pieces that were really placed. */
public class BlastTrayScaleTest {

    static final float CELL = 100, SCALE = 0.55f;

    static BlastVision.Slot slot(int left, int top, int wBlocks, int hBlocks) {
        BlastVision.Slot s = new BlastVision.Slot();
        s.left = left;
        s.top = top;
        s.right = left + Math.round(wBlocks * SCALE * CELL);
        s.bottom = top + Math.round(hBlocks * SCALE * CELL);
        return s;
    }

    static BlastVision.Reading reading(long board, BlastVision.Slot a, BlastVision.Slot b, BlastVision.Slot c) {
        BlastVision.Reading r = new BlastVision.Reading();
        r.grid = new BlastVision.Grid(40, 400, CELL, 1);
        r.board = board;
        r.slots[0] = a;
        r.slots[1] = b;
        r.slots[2] = c;
        return r;
    }

    final BlastVision.Slot line3 = slot(60, 1300, 3, 1), square = slot(330, 1300, 2, 2), ell = slot(600, 1300, 2, 3);

    @Test
    public void measuresFromThePlacedShape() {
        BlastVision.Reading before = reading(0, line3, square, ell);
        long line = 0b111L << (4 * 8 + 2);
        BlastVision.Reading after = reading(line, null, square, ell);
        assertEquals(SCALE, BlastVision.learnTrayScale(before, after), 0.01f);
    }

    @Test
    public void worksWhenTheMoveClearsALine() {
        long row0 = 0b11111L; // cols 0-4 of the top row
        BlastVision.Reading before = reading(row0 | 1L << 20, line3, square, ell);
        BlastVision.Reading after = reading(1L << 20, null, square, ell); // line 3 at cols 5-7 cleared it
        assertEquals(SCALE, BlastVision.learnTrayScale(before, after), 0.01f);
    }

    @Test
    public void staysQuietWhenItCantTell() {
        BlastVision.Reading before = reading(0, line3, square, ell);
        // two pieces gone at once
        long both = 0b111L | 0b11L << 40 | 0b11L << 48;
        assertEquals(0, BlastVision.learnTrayScale(before, reading(both, null, null, ell)), 0);
        // nothing changed
        assertEquals(0, BlastVision.learnTrayScale(before, reading(0, line3, square, ell)), 0);
    }
}
