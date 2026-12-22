package com.mybrain.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Small helpers that build the screens in code, in one dark style. */
public final class Ui {
    public static final int BG = 0xFF0F1115, CARD = 0xFF1A1D24, ACCENT = 0xFF7C6CF2, TEXT = 0xFFE8E8EE, DIM = 0xFF9AA0AA,
            RED = 0xFFE5645C, GREEN = 0xFF4CC38A;

    private Ui() {}

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    /** A scrolling page with a vertical column. Returns the column. */
    public static LinearLayout page(Activity a, String title) {
        ScrollView sv = new ScrollView(a);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout col = column(a);
        int p = dp(a, 16);
        col.setPadding(p, p, p, p);
        sv.addView(col);
        a.setContentView(sv);
        if (title != null) col.addView(title(a, title));
        return col;
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static TextView title(Context c, String s) {
        TextView t = text(c, s, 26, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, dp(c, 12));
        return t;
    }

    public static TextView heading(Context c, String s) {
        TextView t = text(c, s, 17, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(c, 14), 0, dp(c, 6));
        return t;
    }

    public static TextView text(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    public static TextView body(Context c, String s) { return text(c, s, 15, TEXT); }

    public static TextView dim(Context c, String s) { return text(c, s, 13, DIM); }

    public static TextView mono(Context c, String s) {
        TextView t = text(c, s, 12.5f, TEXT);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        return t;
    }

    public static GradientDrawable rounded(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    public static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(rounded(CARD, dp(c, 14)));
        int p = dp(c, 14);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 10);
        l.setLayoutParams(lp);
        return l;
    }

    public static Button button(Context c, String s, boolean primary, View.OnClickListener click) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTextColor(primary ? Color.WHITE : TEXT);
        b.setBackground(rounded(primary ? ACCENT : 0xFF262A33, dp(c, 12)));
        b.setOnClickListener(click);
        b.setMinHeight(dp(c, 48));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 8);
        b.setLayoutParams(lp);
        return b;
    }

    /** Buttons side by side, sharing the width. */
    public static LinearLayout buttonRow(Context c, Button... buttons) {
        LinearLayout r = row(c);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) lp.leftMargin = dp(c, 8);
            lp.bottomMargin = dp(c, 8);
            buttons[i].setLayoutParams(lp);
            r.addView(buttons[i]);
        }
        return r;
    }

    public static EditText input(Context c, String hint, String value, boolean number) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setText(value);
        e.setTextColor(TEXT);
        e.setHintTextColor(DIM);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        e.setBackground(rounded(0xFF262A33, dp(c, 10)));
        int p = dp(c, 12);
        e.setPadding(p, p, p, p);
        e.setSingleLine(true);
        if (number) e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 8);
        e.setLayoutParams(lp);
        return e;
    }

    public static void toast(Context c, String s) { Toast.makeText(c, s, Toast.LENGTH_LONG).show(); }

    public static void message(Activity a, String title, String msg) {
        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert).setTitle(title).setMessage(msg)
                .setPositiveButton("OK", null).show();
    }

    /** The one-sentence text of an error for the screen; other errors are logged in full. */
    public static String explain(Throwable e) {
        if (e instanceof com.mybrain.engine.UserError) return e.getMessage();
        if (e instanceof OutOfMemoryError) return "The phone ran out of memory; close other apps or use a smaller brain.";
        App.logError("error", e);
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String why = root.getClass().getSimpleName() + (root.getMessage() != null ? ": " + root.getMessage() : "");
        if (why.length() > 160) why = why.substring(0, 160) + "...";
        return "Something went wrong inside MyBrain (" + why + "); the details were written to logs/error.log.";
    }
}
