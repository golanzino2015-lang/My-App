package com.questionbubble.app;

import java.util.List;

/**
 * How Block Blast moves a held piece when the finger moves, measured on the phone itself.
 *
 * Block Blast-style games don't keep the piece glued to the finger: when you pick a piece up it
 * jumps up by some lift, and then it moves k times as far as your finger does (k can differ
 * across and up/down). Per axis:
 *
 *   piece = pieceAtRest + lift + k * (finger - fingerAtPress)
 *
 * "piece" is the held piece's centre of mass on screen, "pieceAtRest" the same point of the piece
 * while it sat in the tray, "fingerAtPress" where the finger pressed. k and lift are measured by
 * moving a held piece to a few spots and finding it on screen each time (fit), and refined after
 * every move (refine). Then the finger spot for any target is exact (fingerFor). Lifts are kept
 * in board cells so they don't depend on the screen size. Pure Java, so it can be unit tested.
 */
final class BlastDragModel {

    /** One look at a held piece: where the finger was, and where the piece was seen (pixels). */
    static final class Sample {
        final float fx, fy, px, py;

        Sample(float fx, float fy, float px, float py) {
            this.fx = fx;
            this.fy = fy;
            this.px = px;
            this.py = py;
        }
    }

    static final float K_MIN = 0.4f, K_MAX = 3.5f;

    float kx = 1f, ky = 1f;       // piece movement per finger movement
    float liftX = 0f, liftY = -2.5f; // jump when picked up, in cells (negative = up)
    boolean measured;

    /**
     * Fit k and lift from looks taken during one press.
     *
     * @return false (model unchanged) if the looks don't give a believable answer
     */
    boolean fit(List<Sample> s, float f0x, float f0y, float p0x, float p0y, float cell) {
        if (s.size() < 3) return false;
        float[] ax = line(s, true), ay = line(s, false);
        if (ax == null || ay == null) return false;
        float nkx = ax[0], nky = ay[0];
        if (nkx < K_MIN || nkx > K_MAX || nky < K_MIN || nky > K_MAX) return false;
        // piece = c + k * finger, and c = pieceAtRest + lift - k * fingerAtPress
        float lx = (ax[1] - p0x + nkx * f0x) / cell, ly = (ay[1] - p0y + nky * f0y) / cell;
        if (Math.abs(lx) > 8 || Math.abs(ly) > 8) return false;
        kx = nkx;
        ky = nky;
        liftX = lx;
        liftY = ly;
        measured = true;
        return true;
    }

    /** Least squares piece = k * finger + c along one axis: {k, c}, or null if the finger didn't move. */
    private static float[] line(List<Sample> s, boolean x) {
        double n = s.size(), mf = 0, mp = 0;
        for (Sample a : s) {
            mf += x ? a.fx : a.fy;
            mp += x ? a.px : a.py;
        }
        mf /= n;
        mp /= n;
        double sff = 0, sfp = 0;
        for (Sample a : s) {
            double df = (x ? a.fx : a.fy) - mf, dp = (x ? a.px : a.py) - mp;
            sff += df * df;
            sfp += df * dp;
        }
        if (sff < 1e-3) return null;
        double k = sfp / sff;
        return new float[]{(float) k, (float) (mp - k * mf)};
    }

    /** Where the piece should be for this finger spot (pixels). */
    float[] pieceFor(float fx, float fy, float f0x, float f0y, float p0x, float p0y, float cell) {
        return new float[]{p0x + liftX * cell + kx * (fx - f0x), p0y + liftY * cell + ky * (fy - f0y)};
    }

    /** Where to put the finger so the piece's centre of mass lands on (tx, ty) (pixels). */
    float[] fingerFor(float tx, float ty, float f0x, float f0y, float p0x, float p0y, float cell) {
        return new float[]{f0x + (tx - p0x - liftX * cell) / kx, f0y + (ty - p0y - liftY * cell) / ky};
    }

    /** How far to move the finger to move the piece by (dx, dy) pixels. */
    float[] fingerMove(float dx, float dy) {
        return new float[]{dx / kx, dy / ky};
    }

    /**
     * After a move: the piece was seen at (px, py) with the finger at (fx, fy). Nudge the lift
     * halfway towards what that says, so small errors don't build up.
     */
    void refine(float fx, float fy, float px, float py, float f0x, float f0y, float p0x, float p0y, float cell) {
        float lx = (px - p0x - kx * (fx - f0x)) / cell, ly = (py - p0y - ky * (fy - f0y)) / cell;
        if (Math.abs(lx - liftX) > 3 || Math.abs(ly - liftY) > 3) return; // a bad look, not a drift
        // gently: one look is off by about 0.1-0.2 of a cell either way (measured on a real phone)
        liftX += 0.3f * (lx - liftX);
        liftY += 0.3f * (ly - liftY);
    }

    /** Also correct k from two looks in the same press (finger moved, piece moved). */
    void refineK(Sample a, Sample b) {
        float dfx = b.fx - a.fx, dfy = b.fy - a.fy;
        if (Math.abs(dfx) > 40) {
            float k = (b.px - a.px) / dfx;
            if (k > K_MIN && k < K_MAX) kx += 0.3f * (k - kx);
        }
        if (Math.abs(dfy) > 40) {
            float k = (b.py - a.py) / dfy;
            if (k > K_MIN && k < K_MAX) ky += 0.3f * (k - ky);
        }
    }

    String save() {
        return kx + "," + ky + "," + liftX + "," + liftY;
    }

    static BlastDragModel load(String s) {
        BlastDragModel m = new BlastDragModel();
        if (s == null) return m;
        String[] p = s.split(",");
        if (p.length != 4) return m;
        try {
            float kx = Float.parseFloat(p[0]), ky = Float.parseFloat(p[1]);
            float lx = Float.parseFloat(p[2]), ly = Float.parseFloat(p[3]);
            if (kx < K_MIN || kx > K_MAX || ky < K_MIN || ky > K_MAX || Math.abs(lx) > 8 || Math.abs(ly) > 8) return m;
            m.kx = kx;
            m.ky = ky;
            m.liftX = lx;
            m.liftY = ly;
            m.measured = true;
        } catch (NumberFormatException ignored) {
        }
        return m;
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.US, "k across %.2f, k up/down %.2f, lift %.2f cells across, %.2f cells up/down%s",
                kx, ky, liftX, liftY, measured ? "" : " (not measured yet)");
    }
}
