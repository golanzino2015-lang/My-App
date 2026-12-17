package com.questionbubble.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import com.questionbubble.app.BlastEngine.Piece;

import java.util.Random;

import org.junit.Test;

/**
 * Draws Block Blast-like screens (gradient background, framed dark board with thin grid lines,
 * bevelled coloured blocks, smaller tray pieces, an ad banner) and checks every cell and piece
 * is read back exactly.
 */
public class BlastVisionTest {

    private static final int[] BLOCK = {0xE84B4B, 0xF29B2C, 0xF5D03A, 0x5CC94A, 0x3FC8E6, 0x3E6EF0, 0x9B59E0};

    /** A tiny canvas over plain pixels (Android unit tests can't use java.awt). */
    private static final class Canvas {
        final int w, h;
        final int[] px;

        Canvas(int w, int h) {
            this.w = w;
            this.h = h;
            px = new int[w * h];
        }

        void rect(int x, int y, int rw, int rh, int rgb) {
            for (int yy = Math.max(0, y); yy < Math.min(h, y + rh); yy++)
                for (int xx = Math.max(0, x); xx < Math.min(w, x + rw); xx++)
                    px[yy * w + xx] = 0xFF000000 | rgb;
        }

        void verticalGradient(int top, int bottom) {
            for (int y = 0; y < h; y++) {
                float t = y / (float) (h - 1);
                int r = Math.round(((top >> 16) & 255) * (1 - t) + ((bottom >> 16) & 255) * t);
                int g = Math.round(((top >> 8) & 255) * (1 - t) + ((bottom >> 8) & 255) * t);
                int b = Math.round((top & 255) * (1 - t) + (bottom & 255) * t);
                rect(0, y, w, 1, r << 16 | g << 8 | b);
            }
        }
    }

    private static int shade(int rgb, float f) {
        int r = Math.min(255, Math.round(((rgb >> 16) & 255) * f));
        int g = Math.min(255, Math.round(((rgb >> 8) & 255) * f));
        int b = Math.min(255, Math.round((rgb & 255) * f));
        return r << 16 | g << 8 | b;
    }

    /** A block with a light top edge and a dark bottom edge, like the game's bevel. */
    private static void block(Canvas g, int x, int y, int s, int rgb) {
        g.rect(x, y, s, s, rgb);
        int b = Math.max(2, s / 7);
        g.rect(x, y, s, b, shade(rgb, 1.3f));
        g.rect(x, y + s - b, s, b, shade(rgb, 0.7f));
        g.rect(x, y + b, b, s - 2 * b, shade(rgb, 1.15f));
    }

    private static final class Screen {
        int[] px;
        long board;
        Piece[] tray = new Piece[3];
        int x0, y0, cell;
    }

    private static Screen draw(int w, int h, Random rnd) {
        Screen s = new Screen();
        Canvas g = new Canvas(w, h);
        g.verticalGradient(0x4A6FC8, 0x2E4C9E);
        g.rect(w / 2 - 80, (int) (h * 0.12), 160, 50, 0xFFFFFF); // the score
        int side = (int) (w * 0.92), bx = (w - side) / 2, by = (int) (h * 0.27);
        int frame = side / 60;
        s.cell = (side - 2 * frame) / 8;
        s.x0 = bx + frame;
        s.y0 = by + frame;
        g.rect(bx, by, side, side, 0x141C40);
        g.rect(s.x0, s.y0, s.cell * 8, s.cell * 8, 0x1E295A);
        for (int k = 0; k <= 8; k++) {
            g.rect(s.x0 + k * s.cell - 1, s.y0, 2, s.cell * 8, 0x17204A);
            g.rect(s.x0, s.y0 + k * s.cell - 1, s.cell * 8, 2, 0x17204A);
        }
        double fill = rnd.nextDouble() * 0.7;
        long board = 0;
        for (int i = 0; i < 64; i++) if (rnd.nextDouble() < fill) board |= 1L << i;
        s.board = BlastEngine.clearLines(board);
        for (int r = 0; r < 8; r++)
            for (int c = 0; c < 8; c++)
                if (BlastEngine.cell(s.board, r, c))
                    block(g, s.x0 + c * s.cell + 1, s.y0 + r * s.cell + 1, s.cell - 2, BLOCK[rnd.nextInt(7)]);
        int tc = (int) (s.cell * 0.56);
        int trayCy = by + side + s.cell * 2;
        Piece[] cat = BlastEngine.CATALOG;
        for (int i = 0; i < 3; i++) {
            if (rnd.nextDouble() < 0.15) continue;
            Piece p = cat[rnd.nextInt(cat.length)];
            s.tray[i] = p;
            int cx = s.x0 + (int) ((i + 0.5) * s.cell * 8 / 3.0);
            int px0 = cx - p.w * tc / 2, py0 = trayCy - p.h * tc / 2;
            int col = BLOCK[rnd.nextInt(7)];
            for (int r = 0; r < p.h; r++)
                for (int c = 0; c < p.w; c++)
                    if (p.filled(r, c)) block(g, px0 + c * tc, py0 + r * tc, tc - 1, col);
        }
        int ban = Math.min(140, h - (by + side + (int) (s.cell * 4.4)));
        if (ban > 20) {
            g.rect(0, h - ban, w, ban, 0xFFFFFF);
            g.rect(30, h - ban + 10, 300, ban - 20, 0xFF0000);
        }
        s.px = g.px;
        return s;
    }

    private static void check(int w, int h, int screens) {
        Random rnd = new Random(42 + w);
        float scale = 0;
        for (int t = 0; t < screens; t++) {
            Screen s = draw(w, h, rnd);
            BlastVision.Reading rd = new BlastVision(s.px, w, h).read(null, scale);
            if (rd.trayScale > 0 && rd.pieceCount() >= 2) scale = rd.trayScale;
            String where = w + "x" + h + " screen " + t;
            assertNotNull(where + ": board not found", rd.grid);
            assertEquals(where + ": board left", s.x0, rd.grid.x0, s.cell * 0.15);
            assertEquals(where + ": board top", s.y0, rd.grid.y0, s.cell * 0.15);
            assertEquals(where + ": cells\n" + rd, BlastEngine.boardString(s.board), BlastEngine.boardString(rd.board));
            for (int i = 0; i < 3; i++) {
                Piece got = rd.slots[i] == null ? null : rd.slots[i].piece;
                String exp = s.tray[i] == null ? "-" : s.tray[i].toString();
                assertEquals(where + ": tray slot " + i, exp, got == null ? "-" : got.toString());
            }
        }
    }

    @Test
    public void readsCommonPhoneScreens() {
        check(1080, 2400, 40);
        check(720, 1600, 40);
        check(1440, 3200, 25);
        check(1080, 1920, 40);
    }

    /** Little sparkles and glints: small bright stars and short streaks at the sides and around the tray. */
    private static void sparkles(int[] px, int w, int h, Screen s, Random rnd) {
        int top = s.y0 - s.cell, bottom = s.y0 + s.cell * 12;
        for (int k = 0; k < 40; k++) {
            boolean side = rnd.nextBoolean();
            int x = side ? (rnd.nextBoolean() ? rnd.nextInt(Math.max(1, s.x0)) : s.x0 + 8 * s.cell + rnd.nextInt(Math.max(1, w - s.x0 - 8 * s.cell)))
                    : rnd.nextInt(w);
            int y = top + rnd.nextInt(bottom - top);
            int r = 2 + rnd.nextInt(Math.max(2, s.cell / 10));
            int col = 0xFF000000 | (rnd.nextBoolean() ? 0xFFFFFF : 0xFFF2A0);
            for (int dy = -r; dy <= r; dy++)
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.abs(dx) + Math.abs(dy) > r && dx != 0 && dy != 0) continue;
                    int xx = x + dx, yy = y + dy;
                    if (xx >= 0 && yy >= 0 && xx < w && yy < h) px[yy * w + xx] = col;
                }
            if (rnd.nextInt(3) == 0) // a thin streak
                for (int d = 0; d < s.cell; d++) {
                    int xx = x + d, yy = y + d / 3;
                    if (xx < w && yy < h) px[yy * w + xx] = col;
                }
        }
    }

    @Test
    public void ignoresSparklesAroundTheBoardAndTray() {
        Random rnd = new Random(77);
        int w = 1080, h = 2400, bad = 0, total = 60;
        for (int t = 0; t < total; t++) {
            Screen s = draw(w, h, rnd);
            sparkles(s.px, w, h, s, rnd);
            BlastVision.Reading rd = new BlastVision(s.px, w, h).read(null, 0.56f, true);
            boolean right = rd.grid != null && rd.board == s.board;
            for (int i = 0; i < 3 && right; i++) {
                Piece got = rd.slots[i] == null ? null : rd.slots[i].piece;
                right = s.tray[i] == null ? got == null : got != null && got.sameShape(s.tray[i]);
            }
            if (!right) bad++;
        }
        // single screenshots may still be fooled now and then; the player votes over several
        org.junit.Assert.assertTrue("misread " + bad + " of " + total, bad <= 3);
    }

    @Test
    public void votesOutAFlickeringReading() {
        Screen s = draw(1080, 2400, new Random(5));
        java.util.List<BlastVision.Reading> rs = new java.util.ArrayList<>();
        for (int k = 0; k < 4; k++) {
            BlastVision.Reading rd = new BlastVision(s.px, 1080, 2400).read(null, 0.56f, true);
            rd.board ^= 1L << (k * 9); // a different cell flickers in each screenshot
            rs.add(rd);
        }
        BlastVision.Reading c = BlastVision.consensus(rs);
        assertNotNull(c);
        assertEquals(BlastEngine.boardString(s.board), BlastEngine.boardString(c.board));
    }

    @Test
    public void fitsTheGridNearALinedUpBox() {
        Screen s = draw(1080, 2400, new Random(9));
        // a box the user lined up a little off: the grid should still snap into place
        int[] box = {s.x0 + 9, s.y0 - 7, s.x0 + 8 * s.cell + 12, s.y0 + 8 * s.cell - 4};
        BlastVision.Reading rd = new BlastVision(s.px, 1080, 2400).read(box, 0);
        assertNotNull(rd.grid);
        assertEquals(s.x0, rd.grid.x0, s.cell * 0.15);
        assertEquals(s.y0, rd.grid.y0, s.cell * 0.15);
        assertEquals(BlastEngine.boardString(s.board), BlastEngine.boardString(rd.board));
    }
}
