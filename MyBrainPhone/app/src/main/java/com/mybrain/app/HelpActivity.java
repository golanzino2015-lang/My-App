package com.mybrain.app;

import android.app.Activity;
import android.os.Bundle;
import android.widget.LinearLayout;

/** Plain explanations of everything in the app. */
public class HelpActivity extends Activity {
    private static final String[][] TOPICS = {
            {"What this is", "MyBrain trains a small language model (a \"brain\") from zero on this phone. It starts random and "
                    + "learns only from text: your own files and, if needed, simple public stories that it downloads. No AI "
                    + "service and no ready-made model is used."},
            {"Train a brain", "Tap Train a brain, then Start training. It checks the phone, gets the text, makes its own "
                    + "tokenizer, picks the size, measures the speed and trains, with live progress. Training goes on in the "
                    + "background with a notification, also when the screen is off. Keep the phone charging for long trainings."},
            {"Stop, pause, save", "Stop and save finishes the current step, saves, makes the brain file and ends. Tap it twice "
                    + "within 2 seconds for a fast stop: it only saves, and the brain file is made the next time you open the app. "
                    + "Pause makes the phone idle until you tap Continue. Save now writes a checkpoint and keeps training. "
                    + "Sample writes a short text with the brain as it is now. The same buttons are in the notification."},
            {"Continue later", "Tap Train a brain again and then Continue: it goes on exactly where it stopped. Checkpoints "
                    + "are saved every 5 minutes, on every new best result and when you stop. If the phone switches off or "
                    + "Android closes the app, you lose at most the time since the last save."},
            {"Sizes", "tiny (about 1.4M parameters) trains fastest. small (about 10M) learns more but is several times slower. "
                    + "auto picks small only when there is enough text and memory. Use the speed test in Settings to see real "
                    + "times on your phone. Bigger sizes are only on the PC version."},
            {"Chat and Write", "Write continues a text you start, like \"Once upon a time\". Chat talks with the brain. A brain "
                    + "trained only on text continues text and does not really answer questions; use Teach for that. Small "
                    + "brains repeat themselves and make mistakes: that is normal and not hidden."},
            {"Teach", "Teach trains a brain on question and answer pairs and saves it as a new brain <name>-chat. The built-in "
                    + "example has 50 pairs, which only teaches the format. Your own file: .jsonl with {\"user\": \"...\", "
                    + "\"brain\": \"...\"} per line, or .txt with lines starting User: and Brain:."},
            {"Brain files", "Each brain is saved as a .brain.zip with 8 bit weights (about 1 byte per parameter) or 4 bit "
                    + "(a little over half). In My brains you can save a copy, import one, export again with other bits and "
                    + "delete. Brain files work in both directions between the phone and MyBrain on a PC (copy them into the PC's "
                    + "brains folder, or import a PC brain here). Very old PC files need /export on the PC first."},
            {"Problems", "Out of memory: close other apps or choose tiny. No internet: add at least 100,000 words of your own "
                    + "text files. Training is slow: phones are much slower than a PC with a graphics card; use tiny, fewer "
                    + "words or a time limit. Anything else: Settings, Show the error log."},
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = Ui.page(this, "Help");
        for (String[] t : TOPICS) {
            LinearLayout c = Ui.card(this);
            c.addView(Ui.heading(this, t[0]));
            c.addView(Ui.body(this, t[1]));
            col.addView(c);
        }
    }
}
