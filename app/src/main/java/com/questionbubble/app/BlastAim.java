package com.questionbubble.app;

import java.util.Arrays;

/**
 * Learns where to put the finger so a dragged piece lands where we want it, separately for every
 * board row and column.
 *
 * Block Blast draws a held piece above your finger, and how far depends on where on the board you
 * are. For each target row we keep "lift": how many rows below the piece's middle the finger goes.
 * For each target column we keep "shift": how many columns to the side. Pure Java, no Android, so
 * it can be unit tested.
 *
 * - The piece landed somewhere else: we know exactly how far off it was, so we correct that row
 *   and column by that much.
 * - Nothing was placed (dropped off the board or onto blocks): we try other offsets around the
 *   current one, nearest first, until one works, and keep the one that works.
 * - A row we haven't learned yet starts from the default (2 / 2.5 / 3 rows) moved by however far
 *   the nearest learned row was from its default, so one learned row helps its neighbours.
 */
final class BlastAim {

    static final float MIN_LIFT = 0f, MAX_LIFT = 5f, MAX_SHIFT = 2f;

    /**
     * Offsets tried when a piece isn't placed, as {extra lift, extra shift}: every combination of up
     * to 2 rows up or down and 1 column left or right, nearest first. Up and down count less than
     * sideways, because the height is what Block Blast changes most.
     */
    static final float[][] TRIES = buildTries();

    private static float[][] buildTries() {
        java.util.List<float[]> t = new java.util.ArrayList<>();
        for (float dy = -2f; dy <= 2f; dy += 0.5f)
            for (float dx = -1f; dx <= 1f; dx += 0.5f)
                if (dy != 0 || dx != 0) t.add(new float[]{dy, dx});
        // stable sort: nearest first, and at the same distance higher (negative) before lower
        t.sort((p, q) -> Float.compare(p[0] * p[0] + 2 * p[1] * p[1], q[0] * q[0] + 2 * q[1] * q[1]));
        return t.toArray(new float[0][]);
    }

    private final float[] lift = new float[8];  // NaN = not learned yet
    private final float[] shift = new float[8];

    // the search after a piece wasn't placed
    private int searchRow = -1, searchCol = -1, trial;
    private float baseLift, baseShift;
    private boolean hadLift, hadShift;

    BlastAim() {
        Arrays.fill(lift, Float.NaN);
        Arrays.fill(shift, Float.NaN);
    }

    /**
     * The starting guess, measured in the game: top 2 rows 2 rows below, rows 3-5 2.5 rows below,
     * bottom 3 rows 3 rows below. centerRow is the piece's middle row, 0 = top.
     */
    static float defaultLift(float centerRow) {
        if (centerRow < 1.75f) return 2f;
        if (centerRow < 4.75f) return 2.5f;
        return 3f;
    }

    static int index(float center) {
        return Math.max(0, Math.min(7, Math.round(center)));
    }

    /** Rows below the piece's middle to put the finger, for a piece centred on centerRow. */
    float liftFor(float centerRow) {
        int i = index(centerRow);
        if (!Float.isNaN(lift[i])) return lift[i];
        int near = nearestLearned(lift, i);
        float base = defaultLift(centerRow);
        if (near < 0) return base;
        return clamp(base + lift[near] - defaultLift(near), MIN_LIFT, MAX_LIFT);
    }

    /** Columns to the side of the piece's middle to put the finger. */
    float shiftFor(float centerCol) {
        int j = index(centerCol);
        if (!Float.isNaN(shift[j])) return shift[j];
        int near = nearestLearned(shift, j);
        return near < 0 ? 0f : shift[near];
    }

    /**
     * The piece was placed, dr rows and dc columns from where we wanted it (0, 0 = right on).
     * Corrects that row and column and ends any search.
     */
    void landed(float centerRow, float centerCol, int dr, int dc) {
        int i = index(centerRow), j = index(centerCol);
        // the piece shows lift rows above the finger; it landed dr rows lower, so the real lift is lift - dr
        lift[i] = clamp(liftFor(centerRow) - dr, MIN_LIFT, MAX_LIFT);
        shift[j] = clamp(shiftFor(centerCol) - dc, -MAX_SHIFT, MAX_SHIFT);
        searchRow = searchCol = -1;
        trial = 0;
    }

    /**
     * We watched the held piece and moved it onto its spot: the finger was lift rows below and
     * shift columns beside the spot's middle. Remember that as the starting point for next time.
     */
    void aligned(float centerRow, float centerCol, float lift, float shift) {
        int i = index(centerRow), j = index(centerCol);
        this.lift[i] = clamp(lift, MIN_LIFT, MAX_LIFT);
        this.shift[j] = clamp(shift, -MAX_SHIFT, MAX_SHIFT);
        searchRow = searchCol = -1;
        trial = 0;
    }

    /**
     * The piece wasn't placed. Moves on to the next offset to try for this spot.
     *
     * @return false when every offset was tried; the spot's old values are put back.
     */
    boolean missed(float centerRow, float centerCol) {
        int i = index(centerRow), j = index(centerCol);
        if (i != searchRow || j != searchCol) {
            searchRow = i;
            searchCol = j;
            trial = 0;
            hadLift = !Float.isNaN(lift[i]);
            hadShift = !Float.isNaN(shift[j]);
            baseLift = liftFor(centerRow);
            baseShift = shiftFor(centerCol);
        }
        // skip offsets that the limits make the same as one already tried
        while (trial < TRIES.length) {
            float[] t = TRIES[trial++];
            float l = clamp(baseLift + t[0], MIN_LIFT, MAX_LIFT), s = clamp(baseShift + t[1], -MAX_SHIFT, MAX_SHIFT);
            if (l == baseLift && s == baseShift) continue;
            lift[i] = l;
            shift[j] = s;
            return true;
        }
        lift[i] = hadLift ? baseLift : Float.NaN;
        shift[j] = hadShift ? baseShift : Float.NaN;
        searchRow = searchCol = -1;
        trial = 0;
        return false;
    }

    /** How many offsets have been tried at the current spot (0 = not searching). */
    int trials() {
        return searchRow < 0 ? 0 : trial;
    }

    int learnedRows() {
        int n = 0;
        for (float v : lift) if (!Float.isNaN(v)) n++;
        return n;
    }

    // ------------------------------------------------------------------ saving

    /** 16 comma-separated numbers: lift for rows 0-7, then shift for columns 0-7 ("NaN" = not learned). */
    String save() {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 16; k++) {
            if (k > 0) sb.append(',');
            sb.append(k < 8 ? lift[k] : shift[k - 8]);
        }
        return sb.toString();
    }

    static BlastAim load(String s) {
        BlastAim a = new BlastAim();
        if (s == null) return a;
        String[] p = s.split(",");
        if (p.length != 16) return a;
        try {
            for (int k = 0; k < 16; k++) {
                float v = Float.parseFloat(p[k]);
                if (Float.isNaN(v) || Float.isInfinite(v)) continue;
                if (k < 8) a.lift[k] = clamp(v, MIN_LIFT, MAX_LIFT);
                else a.shift[k - 8] = clamp(v, -MAX_SHIFT, MAX_SHIFT);
            }
        } catch (NumberFormatException e) {
            return new BlastAim();
        }
        return a;
    }

    private static int nearestLearned(float[] v, int i) {
        for (int d = 1; d < 8; d++) {
            if (i - d >= 0 && !Float.isNaN(v[i - d])) return i - d;
            if (i + d < 8 && !Float.isNaN(v[i + d])) return i + d;
        }
        return -1;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
