package com.mybrain.engine;

/**
 * Flags set by the screen or the notification, read by the trainer between steps.
 * Nothing else touches the brain while it trains.
 */
public final class Controls {
    public volatile boolean stop, fastStop, pause, saveNow, sampleNow;
    private volatile long lastStop;

    /** Stop: finish the step, save and export. A second stop within 2 seconds skips the export. */
    public synchronized void requestStop() {
        long now = System.currentTimeMillis();
        if (stop && now - lastStop <= 2000) fastStop = true;
        stop = true;
        lastStop = now;
        pause = false;
    }

    public void reset() { stop = fastStop = pause = saveNow = sampleNow = false; lastStop = 0; }

    public void checkStop() { if (stop) throw new Tokenizer.StopRequested(); }
}
