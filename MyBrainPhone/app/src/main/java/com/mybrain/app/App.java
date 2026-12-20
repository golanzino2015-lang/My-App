package com.mybrain.app;

import android.app.Application;

import com.mybrain.engine.Library;
import com.mybrain.engine.Talk;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Holds the folders and the loaded brain for all screens. */
public class App extends Application {
    private static App instance;
    private Library lib;
    /** The brain loaded for chat and write, or null. Only used from one screen at a time. */
    public static volatile Talk loaded;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            logError("crash in " + t.getName(), e);
            if (old != null) old.uncaughtException(t, e);
        });
    }

    public static App get() { return instance; }

    public synchronized Library lib() {
        if (lib == null) lib = new Library(getFilesDir());
        return lib;
    }

    /** Folder for your own text files (like data/ on the PC). */
    public File dataDir() {
        File d = new File(getFilesDir(), "data");
        d.mkdirs();
        return d;
    }

    /** Writes the full error to logs/error.log; the screen only shows one clear sentence. */
    public static void logError(String what, Throwable e) {
        try {
            File dir = new File(instance.getFilesDir(), "logs");
            dir.mkdirs();
            try (PrintWriter w = new PrintWriter(new FileWriter(new File(dir, "error.log"), true))) {
                w.println("---- " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + " " + what);
                e.printStackTrace(w);
            }
        } catch (Exception ignored) {
            // nothing else we can do
        }
    }
}
