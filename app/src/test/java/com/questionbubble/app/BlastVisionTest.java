package com.questionbubble.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import com.questionbubble.app.BlastEngine.Piece;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.Random;

import org.junit.Test;

/**
 * Draws Block Blast-like screens (gradient background, framed dark board with thin grid lines,
 * bevelled coloured blocks, smaller tray pieces, an ad banner) and checks every cell and piece
 * is read back exactly.
 */
public class BlastVisionTest {

    private static final Color[] BLOCK = {new Color(0xE84B4B), new Color(0xF29B2C), new Color(0xF5D03A),
            new Color(0x5CC94A), new Color(0x3FC8E6), new Color(0x3E6EF0), new Color(0x9B59E0)};

    private static void block(Graphics2D g, int x, int y, int s, Color c) {
        g.setColor(c);
        g.fillRect(x, y, s, s);
        int b = Math.max(2, s / 7);
        g.setColor(c.brighter());
        g.fillPolygon(new int[]{x, x + s, x + s - b, x + b}, new int[]{y, y, y + b, y + b}, 4);
        g.setColor(c.darker());
        g.fillPolygon(new int[]{x, x + s, x + s - b, x + b}, new int[]{y + s, y + s, y + s - b, y + s - b}, 4);
    }

    private static final class Screen {
        int[] px;
        long board;
        Piece[] tray = new Piece[3];
        int x0, y0, cell;
    }

    private static Screen draw(int w, int h, Random rnd) {
        Screen s = new Screen();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setPaint(new GradientPaint(0, 0, new Color(0x4A6FC8), 0, h, new Color(0x2E4C9E)));
        g.fillRect(0, 0, w, h);
        g.setColor(Color.WHITE);
        g.fillRoundRect(w / 2 - 80, (int) (h * 0.12), 160, 50, 20, 20); // the score
        int side = (int) (w * 0.92), bx = (w - side) / 2, by = (int) (h * 0.27);
        int frame = side / 60;
        s.cell = (side - 2 * frame) / 8;
        s.x0 = bx + frame;
        s.y0 = by + frame;
        g.setColor(new Color(0x141C40));
        g.fillRoundRect(bx, by, side, side, 18, 18);
        g.setColor(new Color(0x1E295A));
        g.fillRect(s.x0, s.y0, s.cell * 8, s.cell * 8);
        g.setColor(new Color(0x17204A));
        for (int k = 0; k <= 8; k++) {
            g.fillRect(s.x0 + k * s.cell - 1, s.y0, 2, s.cell * 8);
            g.fillRect(s.x0, s.y0 + k * s.cell - 1, s.cell * 8, 2);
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
            Color col = BLOCK[rnd.nextInt(7)];
            for (int r = 0; r < p.h; r++)
                for (int c = 0; c < p.w; c++)
                    if (p.filled(r, c)) block(g, px0 + c * tc, py0 + r * tc, tc - 1, col);
        }
        int ban = Math.min(140, h - (by + side + (int) (s.cell * 4.4)));
        if (ban > 20) {
            g.setColor(Color.WHITE);
            g.fillRect(0, h - ban, w, ban);
            g.setColor(Color.RED);
            g.fillRect(30, h - ban + 10, 300, ban - 20);
        }
        g.dispose();
        s.px = img.getRGB(0, 0, w, h, null, 0, w);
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
