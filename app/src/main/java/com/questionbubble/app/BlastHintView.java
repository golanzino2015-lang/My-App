package com.questionbubble.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * Full-screen, see-through, untouchable layer that shows the next piece to place: its tray piece
 * glows, and the spot on the board where it goes is drawn in the same colour, with a dashed arrow
 * from one to the other. Coordinates are screen pixels, the same as the screenshot.
 */
@SuppressLint("ViewConstructor")
final class BlastHintView extends View {

    private static final int COLOR = 0xFF4ADE80;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();

    private BlastVision.Reading reading;
    private BlastEngine.Move move;
    private final int[] onScreen = new int[2];

    BlastHintView(Context c) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(COLOR);
        glow.setStyle(Paint.Style.STROKE);
        arrow.setStyle(Paint.Style.STROKE);
        arrow.setStrokeCap(Paint.Cap.ROUND);
        arrow.setColor(COLOR);
        head.setColor(COLOR);
    }

    /** Show where this piece goes (null to show nothing). */
    void show(BlastVision.Reading reading, BlastEngine.Move move) {
        this.reading = reading;
        this.move = move;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        BlastEngine.Move m = move;
        if (reading == null || reading.grid == null || m == null) return;
        BlastVision.Grid g = reading.grid;
        float cell = g.cell;
        // positions are screen pixels: undo wherever this layer actually starts on screen
        getLocationOnScreen(onScreen);
        canvas.translate(-onScreen[0], -onScreen[1]);
        // gentle pulse so it's easy to spot
        float t = (SystemClock.uptimeMillis() % 1200) / 1200f;
        float pulse = 0.5f + 0.5f * (float) Math.sin(t * Math.PI * 2);
        postInvalidateOnAnimation();

        // the spot on the board
        float inset = cell * 0.06f, rad = cell * 0.16f;
        fill.setColor((COLOR & 0x00FFFFFF) | ((int) (0x55 + 0x40 * pulse) << 24));
        stroke.setStrokeWidth(Math.max(3f, cell * 0.07f));
        for (int pr = 0; pr < m.piece.h; pr++)
            for (int pc = 0; pc < m.piece.w; pc++) {
                if (!m.piece.filled(pr, pc)) continue;
                r.set(g.cx(m.col + pc) + inset, g.cy(m.row + pr) + inset,
                        g.cx(m.col + pc + 1) - inset, g.cy(m.row + pr + 1) - inset);
                canvas.drawRoundRect(r, rad, rad, fill);
                canvas.drawRoundRect(r, rad, rad, stroke);
            }

        // the tray piece to pick up
        BlastVision.Slot s = m.slot >= 0 && m.slot < 3 ? reading.slots[m.slot] : null;
        if (s == null) return;
        float pad = cell * (0.2f + 0.08f * pulse);
        r.set(s.left - pad, s.top - pad, s.right + pad, s.bottom + pad);
        glow.setColor((COLOR & 0x00FFFFFF) | ((int) (0x40 + 0x50 * pulse) << 24));
        glow.setStrokeWidth(cell * 0.28f);
        canvas.drawRoundRect(r, cell * 0.3f, cell * 0.3f, glow);
        stroke.setStrokeWidth(Math.max(3f, cell * 0.08f));
        canvas.drawRoundRect(r, cell * 0.3f, cell * 0.3f, stroke);

        // dashed arrow from the tray piece to its spot
        float x1 = s.centerX(), y1 = r.top - cell * 0.1f;
        float x2 = g.cx(m.col + m.piece.w / 2f), y2 = g.cy(m.row + m.piece.h) + cell * 0.12f;
        if (y1 - y2 > cell * 0.6f) {
            arrow.setStrokeWidth(Math.max(3f, cell * 0.07f));
            arrow.setPathEffect(new DashPathEffect(new float[]{cell * 0.22f, cell * 0.16f}, -t * cell * 0.38f * 3));
            canvas.drawLine(x1, y1, x2, y2 + cell * 0.2f, arrow);
            double a = Math.atan2(y2 - y1, x2 - x1);
            float len = cell * 0.36f;
            path.reset();
            path.moveTo(x2, y2);
            path.lineTo((float) (x2 - len * Math.cos(a - 0.5)), (float) (y2 - len * Math.sin(a - 0.5)));
            path.lineTo((float) (x2 - len * Math.cos(a + 0.5)), (float) (y2 - len * Math.sin(a + 0.5)));
            path.close();
            canvas.drawPath(path, head);
        }
    }
}
