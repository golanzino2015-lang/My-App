package com.mybrain.app;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.mybrain.engine.Library;
import com.mybrain.engine.Talk;

import java.util.Locale;

/**
 * Chat with the loaded brain, or let it continue a text once (Write). Answers appear piece by
 * piece while they are made. Type /reset, /temp 0.7 or /menu, or use the buttons.
 */
public class ChatActivity extends Activity {
    private LinearLayout messages;
    private ScrollView scroll;
    private EditText input;
    private Button send;
    private boolean write;
    private volatile boolean busy, stopAnswer;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        write = getIntent().getBooleanExtra("write", false);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        Talk t = App.loaded;
        if (t == null) { finish(); return; }
        t.apply(App.get().lib().settings);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        int p = Ui.dp(this, 12);
        root.setPadding(p, p, p, p);
        TextView head = Ui.text(this, (write ? "Write with " : "Chat with ") + t.name, 20, Ui.TEXT);
        head.setPadding(0, 0, 0, Ui.dp(this, 6));
        root.addView(head);
        root.addView(Ui.dim(this, write
                ? "Type the start of a text; the brain continues it."
                : "Commands: /reset clears the chat, /temp 0.7 changes the temperature, /menu goes back."));

        scroll = new ScrollView(this);
        messages = Ui.column(this);
        messages.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        scroll.addView(messages);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bar = Ui.row(this);
        input = Ui.input(this, write ? "Once upon a time" : "Say something", "", false);
        input.setSingleLine(false);
        input.setMaxLines(4);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        ip.bottomMargin = 0;
        bar.addView(input, ip);
        send = Ui.button(this, "Send", true, v -> onSend());
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(Ui.dp(this, 88), ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.leftMargin = Ui.dp(this, 8);
        sp.bottomMargin = 0;
        bar.addView(send, sp);
        root.addView(bar);
        if (!write) root.addView(Ui.buttonRow(this, Ui.button(this, "New chat", false, v -> command("/reset"))));
        setContentView(root);

        if (!write && !t.taught()) {
            Library lib = App.get().lib();
            String key = "warned_" + t.name;
            if (!Boolean.TRUE.equals(lib.settings.state().get(key))) {
                bubble("This brain was only trained on text, so it continues text and does not truly answer questions. "
                        + "Use Teach to train it on question and answer pairs.", false, true);
                lib.settings.state().put(key, true);
                try { lib.settings.save(); } catch (Exception ignored) { /* only a reminder */ }
            }
        }
    }

    private TextView bubble(String text, boolean mine, boolean note) {
        TextView v = Ui.text(this, text, note ? 13 : 15, note ? Ui.DIM : Ui.TEXT);
        int p = Ui.dp(this, 10);
        v.setPadding(p, p, p, p);
        v.setTextIsSelectable(true);
        if (!note) v.setBackground(Ui.rounded(mine ? 0xFF3A3170 : Ui.CARD, Ui.dp(this, 12)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = mine ? Gravity.END : Gravity.START;
        lp.bottomMargin = Ui.dp(this, 8);
        if (mine) lp.leftMargin = Ui.dp(this, 40); else lp.rightMargin = Ui.dp(this, 40);
        messages.addView(v, lp);
        scrollDown();
        return v;
    }

    private void scrollDown() { scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN)); }

    private void onSend() {
        if (busy) { stopAnswer = true; return; }
        String text = input.getText().toString();
        if (text.trim().isEmpty()) return;
        input.setText("");
        if (text.trim().startsWith("/")) { command(text.trim()); return; }
        Talk t = App.loaded;
        if (t == null) { finish(); return; }
        bubble(text, true, false);
        final TextView answer = bubble(write ? text : "…", false, false);
        final StringBuilder shown = new StringBuilder(write ? text : "");
        busy = true;
        stopAnswer = false;
        send.setText("Stop");
        new Thread(() -> {
            String err = null;
            try {
                Talk.TextSink sink = piece -> {
                    synchronized (shown) { shown.append(piece); }
                    main.post(() -> { synchronized (shown) { answer.setText(shown.toString()); } scrollDown(); });
                    return !stopAnswer;
                };
                if (write) t.write(text, sink); else t.chat(text, sink);
            } catch (Throwable e) {
                err = Ui.explain(e);
            }
            final String e2 = err;
            main.post(() -> {
                busy = false;
                send.setText("Send");
                synchronized (shown) {
                    if (!write && shown.length() == 0) answer.setText("(no answer: the brain ended right away)");
                }
                if (stopAnswer) bubble("Stopped.", false, true);
                if (e2 != null) bubble(e2, false, true);
            });
        }, "mybrain-talk").start();
    }

    private void command(String c) {
        String[] parts = c.trim().split("\\s+");
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        Talk t = App.loaded;
        if (cmd.equals("/menu")) { finish(); return; }
        if (busy) { bubble("Wait until the answer is finished, or tap Stop.", false, true); return; }
        if (cmd.equals("/reset")) {
            if (t != null) t.reset();
            messages.removeAllViews();
            bubble("The conversation was cleared.", false, true);
        } else if (cmd.equals("/temp")) {
            try {
                double v = Double.parseDouble(parts[1]);
                if (v < 0 || v > 2) throw new NumberFormatException();
                if (t != null) t.temperature = v;
                bubble(String.format(Locale.US, "Temperature is now %.2f for this chat (Settings changes it for good).", v), false, true);
            } catch (RuntimeException e) {
                bubble("Write the temperature as a number from 0 to 2, like /temp 0.7.", false, true);
            }
        } else {
            bubble("Unknown command " + parts[0] + ". Use /reset, /temp 0.7 or /menu.", false, true);
        }
    }

    @Override
    protected void onDestroy() {
        stopAnswer = true;
        super.onDestroy();
    }
}
