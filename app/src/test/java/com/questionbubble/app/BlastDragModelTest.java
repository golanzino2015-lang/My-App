package com.questionbubble.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.Test;

/** A pretend game that moves the held piece k times the finger, plus a lift, and our model against it. */
public class BlastDragModelTest {

    static final float CELL = 120;

    /** The pretend game: true values the model doesn't know. */
    static final class Game {
        final float kx, ky, liftX, liftY;
        final Random rnd = new Random(1);

        Game(float kx, float ky, float liftX, float liftY) {
            this.kx = kx;
            this.ky = ky;
            this.liftX = liftX;
            this.liftY = liftY;
        }

        /** Where the held piece is drawn, as our screen reader would see it (a little noise). */
        float[] piece(float fx, float fy, float f0x, float f0y, float p0x, float p0y) {
            float nx = (float) rnd.nextGaussian() * 0.04f * CELL, ny = (float) rnd.nextGaussian() * 0.04f * CELL;
            return new float[]{p0x + liftX * CELL + kx * (fx - f0x) + nx, p0y + liftY * CELL + ky * (fy - f0y) + ny};
        }
    }

    @Test
    public void measuresTheGameAndHitsTargets() {
        for (float[] truth : new float[][]{{1f, 1f, 0f, -2.5f}, {1f, 1.6f, 0.2f, -2.3f}, {1.4f, 2f, -0.3f, -1.2f}, {0.85f, 0.9f, 0f, -3f}}) {
            Game game = new Game(truth[0], truth[1], truth[2], truth[3]);
            BlastDragModel m = new BlastDragModel();
            // press a tray piece and visit three spots, like the app does
            float f0x = 540, f0y = 1750, p0x = 540, p0y = 1740;
            float[][] spots = {{f0x, f0y - 3 * CELL}, {f0x - 1.5f * CELL, f0y - 4.5f * CELL}, {f0x + 1.5f * CELL, f0y - 4.5f * CELL}};
            List<BlastDragModel.Sample> s = new ArrayList<>();
            for (float[] f : spots) {
                float[] p = game.piece(f[0], f[1], f0x, f0y, p0x, p0y);
                s.add(new BlastDragModel.Sample(f[0], f[1], p[0], p[1]));
            }
            assertTrue(m.fit(s, f0x, f0y, p0x, p0y, CELL));
            assertEquals(truth[0], m.kx, 0.08f);
            assertEquals(truth[1], m.ky, 0.08f);
            assertEquals(truth[3], m.liftY, 0.25f);

            // now place pieces at random targets from random tray spots: first try, then one correction
            Random rnd = new Random(7);
            int firstTry = 0, afterOne = 0;
            for (int i = 0; i < 200; i++) {
                float sx = 150 + rnd.nextInt(780), sy = 1700 + rnd.nextInt(120);
                float tx = 60 + CELL * (0.5f + rnd.nextInt(8)), ty = 553 + CELL * (0.5f + rnd.nextInt(8));
                float[] f = m.fingerFor(tx, ty, sx, sy, sx, sy - 10, CELL);
                float[] p = game.piece(f[0], f[1], sx, sy, sx, sy - 10);
                if (Math.abs(p[0] - tx) < 0.2f * CELL && Math.abs(p[1] - ty) < 0.2f * CELL) firstTry++;
                float[] d = m.fingerMove(tx - p[0], ty - p[1]);
                m.refine(f[0], f[1], p[0], p[1], sx, sy, sx, sy - 10, CELL);
                float[] p2 = game.piece(f[0] + d[0], f[1] + d[1], sx, sy, sx, sy - 10);
                // the game rounds to the nearest cell: within half a cell lands right
                if (Math.abs(p2[0] - tx) < 0.5f * CELL && Math.abs(p2[1] - ty) < 0.5f * CELL) afterOne++;
            }
            assertTrue("first try " + firstTry, firstTry > 150);
            assertEquals(200, afterOne);
        }
    }

    @Test
    public void refusesNonsense() {
        BlastDragModel m = new BlastDragModel();
        List<BlastDragModel.Sample> s = new ArrayList<>();
        s.add(new BlastDragModel.Sample(500, 1000, 100, 100));
        s.add(new BlastDragModel.Sample(500, 1000, 900, 900));
        s.add(new BlastDragModel.Sample(500, 1000, 400, 300)); // finger never moved
        assertFalse(m.fit(s, 500, 1700, 500, 1700, CELL));
        assertFalse(m.measured);
        assertFalse(BlastDragModel.load("9,9,0,0").measured);
        BlastDragModel back = BlastDragModel.load(new BlastDragModel().save());
        assertTrue(back.measured);
    }
}
