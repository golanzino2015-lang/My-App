package com.questionbubble.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Full-screen, see-through, untouchable layer that shows the engine's plan: each piece drawn where
 * it should go, numbered in the order to place them, with the same number on its tray slot.
 * Coordinates are screen pixels, the same as the screenshot.
 */
@SuppressLint("ViewConstructor")
final class BlastHintView extends View {

    private static final int[] COLORS = {0xFF4ADE80, 0xFFFACC15, 0xFFF472B6};

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint num = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    private BlastVision.Reading reading;
    private List<BlastEngine.Move> moves = new ArrayList<>();

    BlastHintView(Context c) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        num.setColor(0xFF000000);
        num.setTextAlign(Paint.Align.CENTER);
        num.setTypeface(Typeface.DEFAULT_BOLD);
    }

    void show(BlastVision.Reading reading, BlastEngine.Plan plan) {
        this.reading = reading;
        this.moves = plan == null ? new ArrayList<>() : plan.moves;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (reading == null || reading.grid == null) return;
        BlastVision.Grid g = reading.grid;
        float cell = g.cell;
        float inset = cell * 0.08f;
        stroke.setStrokeWidth(Math.max(3f, cell * 0.06f));
        num.setTextSize(cell * 0.42f);
        for (int i = moves.size() - 1; i >= 0; i--) {
            BlastEngine.Move m = moves.get(i);
            int col = COLORS[i % COLORS.length];
            // where it goes
            fill.setColor((col & 0x00FFFFFF) | 0x70000000);
            stroke.setColor(col);
            for (int pr = 0; pr < m.piece.h; pr++)
                for (int pc = 0; pc < m.piece.w; pc++) {
                    if (!m.piece.filled(pr, pc)) continue;
                    r.set(g.cx(m.col + pc) + inset, g.cy(m.row + pr) + inset,
                            g.cx(m.col + pc + 1) - inset, g.cy(m.row + pr + 1) - inset);
                    canvas.drawRoundRect(r, cell * 0.16f, cell * 0.16f, fill);
                    canvas.drawRoundRect(r, cell * 0.16f, cell * 0.16f, stroke);
                }
            // the number, on the piece's first block
            int fr = 0, fc = 0;
            outer:
            for (int pr = 0; pr < m.piece.h; pr++)
                for (int pc = 0; pc < m.piece.w; pc++)
                    if (m.piece.filled(pr, pc)) {
                        fr = pr;
                        fc = pc;
                        break outer;
                    }
            drawBadge(canvas, g.cx(m.col + fc + 0.5f), g.cy(m.row + fr + 0.5f), cell * 0.3f, col, i + 1);
            // and which tray piece it is
            BlastVision.Slot s = m.slot >= 0 && m.slot < 3 ? reading.slots[m.slot] : null;
            if (s != null) {
                float pad = cell * 0.18f;
                r.set(s.left - pad, s.top - pad, s.right + pad, s.bottom + pad);
                stroke.setColor(col);
                canvas.drawRoundRect(r, cell * 0.25f, cell * 0.25f, stroke);
                drawBadge(canvas, r.left + cell * 0.05f, r.top + cell * 0.05f, cell * 0.26f, col, i + 1);
            }
        }
    }

    private void drawBadge(Canvas canvas, float x, float y, float rad, int col, int n) {
        badge.setColor(col);
        canvas.drawCircle(x, y, rad, badge);
        Paint.FontMetrics fm = num.getFontMetrics();
        canvas.drawText(String.valueOf(n), x, y - (fm.ascent + fm.descent) / 2, num);
    }
}
