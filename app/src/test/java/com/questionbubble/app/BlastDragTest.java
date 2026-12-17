package com.questionbubble.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class BlastDragTest {

    static BlastEngine.Piece piece(String name) {
        for (BlastEngine.Piece p : BlastEngine.CATALOG) if (p.name.equals(name)) return p;
        throw new AssertionError("no piece " + name);
    }

    @Test
    public void topRowsSidesAndBigPiecesGo27Below() {
        BlastEngine.Piece dot = piece("dot");
        assertEquals(2.7f, BlastDrag.liftRows(0, 3, dot), 0);   // top row
        assertEquals(2.7f, BlastDrag.liftRows(1, 3, dot), 0);   // second row
        assertEquals(2.7f, BlastDrag.liftRows(4, 0, dot), 0);   // left edge
        assertEquals(2.7f, BlastDrag.liftRows(6, 7, dot), 0);   // right edge
        BlastEngine.Piece line4 = BlastEngine.CATALOG[0];
        for (BlastEngine.Piece p : BlastEngine.CATALOG) if (p.w == 4 && p.h == 1) line4 = p;
        assertEquals(2.7f, BlastDrag.liftRows(6, 2, line4), 0); // 1 x 4 horizontal
    }

    @Test
    public void otherwiseByRow() {
        BlastEngine.Piece dot = piece("dot");
        assertEquals(2.5f, BlastDrag.liftRows(2, 3, dot), 0);
        assertEquals(2.5f, BlastDrag.liftRows(4, 3, dot), 0);
        assertEquals(3f, BlastDrag.liftRows(5, 3, dot), 0);
        assertEquals(3f, BlastDrag.liftRows(7, 3, dot), 0);
    }
}
