package com.mybrain.engine;

/** What the training job reports to the screen. Called from the training thread. */
public interface Listener {
    /** One line of text, like "[2/6] Getting the text ...". */
    void line(String text);

    /** A fresh snapshot of the live numbers (at most a few times per second). */
    default void status(TrainStatus s) {}

    Listener SILENT = text -> {};
}
