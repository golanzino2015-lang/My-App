package com.questionbubble.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BlastAimTest {

    @Test
    public void startsFromTheMeasuredDefaults() {
        BlastAim a = new BlastAim();
        assertEquals(2f, a.liftFor(0), 0);
        assertEquals(2f, a.liftFor(1), 0);
        assertEquals(2.5f, a.liftFor(2), 0);
        assertEquals(2.5f, a.liftFor(4), 0);
        assertEquals(3f, a.liftFor(5), 0);
        assertEquals(3f, a.liftFor(7), 0);
        assertEquals(0f, a.shiftFor(3), 0);
    }

    @Test
    public void correctsByHowFarThePieceLandedOff() {
        BlastAim a = new BlastAim();
        a.landed(6, 2, 1, -1); // landed one row too low and one column too far left
        assertEquals(2f, a.liftFor(6), 0);
        assertEquals(1f, a.shiftFor(2), 0);
        // a neighbouring row that wasn't learned moves along with it
        assertEquals(2f, a.liftFor(7), 0);
        assertEquals(1.5f, a.liftFor(4), 0);
    }

    @Test
    public void searchesUntilAnOffsetWorksAndKeepsIt() {
        // the game really needs the finger 4 rows below row 6, 0.5 columns right of column 3
        float realLift = 4f, realShift = 0.5f;
        BlastAim a = new BlastAim();
        int tries = 0;
        while (Math.abs(a.liftFor(6) - realLift) > 0.25f || Math.abs(a.shiftFor(3) - realShift) > 0.25f) {
            assertTrue("gave up before finding it", a.missed(6, 3));
            assertTrue(++tries <= BlastAim.TRIES.length);
        }
        a.landed(6, 3, 0, 0);
        assertEquals(realLift, a.liftFor(6), 0);
        assertEquals(realShift, a.shiftFor(3), 0);
        assertEquals(0, a.trials());
        BlastAim back = BlastAim.load(a.save());
        assertEquals(realLift, back.liftFor(6), 0);
        assertEquals(realShift, back.shiftFor(3), 0);
    }

    @Test
    public void givesUpAndPutsTheOldAimBack() {
        BlastAim a = new BlastAim();
        a.landed(3, 3, 0, 0);
        float lift = a.liftFor(3), shift = a.shiftFor(3);
        int n = 0;
        while (a.missed(3, 3)) n++;
        assertTrue(n >= 10);
        assertEquals(lift, a.liftFor(3), 0);
        assertEquals(shift, a.shiftFor(3), 0);
        assertFalse(Float.isNaN(a.liftFor(0)));
    }

    @Test
    public void ignoresBrokenSaves() {
        assertEquals(2f, BlastAim.load("junk").liftFor(0), 0);
        assertEquals(2f, BlastAim.load(null).liftFor(0), 0);
        assertEquals(2f, BlastAim.load("1,2,x,4,5,6,7,8,9,10,11,12,13,14,15,16").liftFor(0), 0);
    }
}
