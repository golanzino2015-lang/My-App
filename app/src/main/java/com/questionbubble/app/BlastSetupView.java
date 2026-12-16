package com.questionbubble.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Line up the board once: the screen freezes and an 8x8 frame appears. Drag it onto the game's
 * board and pull the corner handle until the lines sit on the grid, then Save. "Find it" puts the
 * frame where the automatic search thinks the board is.
 */
@SuppressLint("ViewConstructor")
final class BlastSetupView extends FrameLayout {

    interface Listener {
        /** box = {left, top, right, bottom} in screen pixels, or null when cancelled. */
        void done(int[] box);

        /** The "Reset" button: forget what was saved and learned. */
        void reset();
    }

    private final Bitmap shot;
    private final RectF box = new RectF();
    private final Listener listener;

    BlastSetupView(Context c, Bitmap shot, int[] start, Listener l) {
        super(c);
        this.shot = shot;
        this.listener = l;
        int w = shot.getWidth(), h = shot.getHeight();
        if (start != null) box.set(start[0], start[1], start[2], start[3]);
        else {
            float side = w * 0.9f;
            box.set((w - side) / 2, h * 0.3f, (w + side) / 2, h * 0.3f + side);
        }
        addView(new Canvas2(c), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        int dp = Theme.dp(c, 1);
        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setGravity(Gravity.CENTER_HORIZONTAL);
        top.setPadding(16 * dp, 10 * dp, 16 * dp, 10 * dp);
        top.setBackground(Theme.panelFill(18 * dp, Math.max(1, dp), 0xF0));
        TextView t = Theme.text(c, "Line up the board", Theme.Type.CALLOUT);
        t.setTypeface(Fonts.weight(c, 600));
        TextView s = Theme.text(c, "Drag the frame onto the board, pull the corner until the lines match", Theme.Type.LABEL);
        s.setGravity(Gravity.CENTER);
        top.addView(t);
        top.addView(s);
        LayoutParams tlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tlp.leftMargin = tlp.rightMargin = 16 * dp;
        addView(top, tlp);

        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.addView(button("Cancel", false, () -> listener.done(null)));
        bar.addView(button("Reset", false, listener::reset));
        bar.addView(button("Find it", false, this::autoFind));
        bar.addView(button("Save", true, () -> listener.done(new int[]{
                Math.round(box.left), Math.round(box.top), Math.round(box.right), Math.round(box.bottom)})));
        addView(bar, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        setOnApplyWindowInsetsListener((v, ins) -> {
            int st = ins.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()).top;
            int sb = ins.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()).bottom;
            ((LayoutParams) top.getLayoutParams()).topMargin = st + 8 * dp;
            ((LayoutParams) bar.getLayoutParams()).bottomMargin = sb + 16 * dp;
            top.requestLayout();
            bar.requestLayout();
            return ins;
        });
    }

    private void autoFind() {
        int w = shot.getWidth(), h = shot.getHeight();
        int[] px = new int[w * h];
        shot.getPixels(px, 0, w, 0, 0, w, h);
        BlastVision.Grid g = new BlastVision(px, w, h).findBoard();
        if (g == null) {
            Theme.shake(this);
            return;
        }
        box.set(g.x0, g.y0, g.right(), g.bottom());
        invalidate();
        getChildAt(0).invalidate();
    }

    private TextView button(String label, boolean primary, Runnable action) {
        Context c = getContext();
        int dp = Theme.dp(c, 1);
        TextView b = Theme.text(c, label, Theme.Type.CALLOUT);
        b.setTypeface(Fonts.weight(c, 600));
        b.setTextColor(primary ? Theme.BLACK : Theme.TEXT);
        b.setGravity(Gravity.CENTER);
        b.setPadding(18 * dp, 0, 18 * dp, 0);
        b.setBackground(primary ? Theme.accentFill(22 * dp) : Theme.panelFill(22 * dp, Math.max(1, dp), 0xF0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 44 * dp);
        lp.leftMargin = lp.rightMargin = 4 * dp;
        b.setLayoutParams(lp);
        b.setClickable(true);
        b.setOnClickListener(v -> {
            Theme.tap(v);
            action.run();
        });
        Theme.pressable(b, 0.95f);
        return b;
    }

    /** Draws the frozen screen, the frame and its grid, and handles dragging. */
    private final class Canvas2 extends View {
        private final Paint dim = new Paint();
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int dragMode; // 0 none, 1 move, 2 resize
        private float lastX, lastY;

        Canvas2(Context c) {
            super(c);
            dim.setColor(0x99000000);
            line.setColor(0xCCFFFFFF);
            line.setStrokeWidth(Math.max(1f, Theme.dp(c, 1)));
            edge.setStyle(Paint.Style.STROKE);
            edge.setColor(Theme.ACCENT);
            edge.setStrokeWidth(Theme.dp(c, 2.5f));
            knob.setColor(Theme.ACCENT);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawBitmap(shot, 0, 0, null);
            path.reset();
            path.setFillType(Path.FillType.EVEN_ODD);
            path.addRect(0, 0, getWidth(), getHeight(), Path.Direction.CW);
            path.addRect(box, Path.Direction.CW);
            canvas.drawPath(path, dim);
            float cell = box.width() / 8f;
            for (int k = 1; k < 8; k++) {
                canvas.drawLine(box.left + k * cell, box.top, box.left + k * cell, box.bottom, line);
                canvas.drawLine(box.left, box.top + k * cell, box.right, box.top + k * cell, line);
            }
            canvas.drawRect(box, edge);
            canvas.drawCircle(box.right, box.bottom, Theme.dp(getContext(), 13), knob);
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    float grab = Theme.dp(getContext(), 36);
                    if (Math.hypot(x - box.right, y - box.bottom) < grab) dragMode = 2;
                    else if (box.contains(x, y)) dragMode = 1;
                    else dragMode = 0;
                    lastX = x;
                    lastY = y;
                    return dragMode != 0;
                case MotionEvent.ACTION_MOVE:
                    float dx = x - lastX, dy = y - lastY;
                    lastX = x;
                    lastY = y;
                    if (dragMode == 1) box.offset(dx, dy);
                    else if (dragMode == 2) {
                        // keep it square: grow by the bigger of the two moves
                        float d = Math.abs(dx) > Math.abs(dy) ? dx : dy;
                        float side = Math.max(Theme.dp(getContext(), 120), box.width() + d);
                        box.right = box.left + side;
                        box.bottom = box.top + side;
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragMode = 0;
                    return true;
            }
            return false;
        }
    }
}
