package com.questionbubble.app;

/**
 * Where to put the finger when dragging a piece in Block Blast. The game draws a held piece above
 * your finger, so the finger goes some rows below the spot the piece should land on. The numbers
 * were measured in the game:
 * <ul>
 *   <li>top 2 rows: 2.7 rows below</li>
 *   <li>pieces against the left or right edge, and big pieces (4 or more wide, like a 1 x 4
 *       horizontal, or 6 or more blocks, like 3 x 3 and 2 x 3): 2.7 rows below</li>
 *   <li>otherwise rows 3-5: 2.5 rows below, bottom 3 rows: 3 rows below</li>
 * </ul>
 * The finger goes under the middle of the target spot. The game snaps a dropped piece to the nearest
 * cells, so being close is enough for it to land exactly there. Pure Java, so it can be unit tested.
 */
final class BlastDrag {

    static final float TOP_OR_SIDE_OR_BIG = 2.7f, MIDDLE = 2.5f, BOTTOM = 3f;

    /** Rows below the target's middle to put the finger, for a piece landing at (row, col). */
    static float liftRows(int row, int col, BlastEngine.Piece p) {
        float centerRow = row + (p.h - 1) / 2f;
        boolean top = centerRow < 2f;
        boolean side = col == 0 || col + p.w == BlastEngine.N;
        boolean big = p.w >= 4 || p.cells >= 6;
        if (top || side || big) return TOP_OR_SIDE_OR_BIG;
        if (centerRow < 4.75f) return MIDDLE;
        return BOTTOM;
    }

    static float liftRows(BlastEngine.Move m) {
        return liftRows(m.row, m.col, m.piece);
    }

    private BlastDrag() {}
}
