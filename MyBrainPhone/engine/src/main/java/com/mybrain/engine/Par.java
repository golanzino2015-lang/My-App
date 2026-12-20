package com.mybrain.engine;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import java.util.List;

/** Splits loops over the CPU cores. */
public final class Par {
    public interface Body { void run(int start, int end); }

    private static volatile ExecutorService pool;
    private static volatile int threads = Math.max(1, Runtime.getRuntime().availableProcessors());

    private Par() {}

    public static int threads() { return threads; }

    /** Changes how many threads are used (for example to leave a core free on a phone). */
    public static synchronized void setThreads(int n) {
        n = Math.max(1, n);
        if (n == threads && pool != null) return;
        if (pool != null) pool.shutdown();
        pool = null;
        threads = n;
    }

    private static ExecutorService pool() {
        ExecutorService p = pool;
        if (p == null) {
            synchronized (Par.class) {
                if (pool == null) {
                    pool = Executors.newFixedThreadPool(threads, r -> {
                        Thread t = new Thread(r, "mybrain-math");
                        t.setDaemon(true);
                        return t;
                    });
                }
                p = pool;
            }
        }
        return p;
    }

    /** Runs body over [0, n) in about `threads` pieces. Small loops run on the calling thread. */
    public static void forRange(int n, int minPerTask, Body body) {
        int t = threads;
        if (n <= 0) return;
        // More pieces than threads, so fast cores take more of them (phones mix fast and slow cores).
        int pieces = Math.min(t == 1 ? 1 : 4 * t, Math.max(1, n / Math.max(1, minPerTask)));
        if (pieces <= 1) { body.run(0, n); return; }
        int step = (n + pieces - 1) / pieces;
        List<Future<?>> fs = new ArrayList<>(pieces);
        ExecutorService p = pool();
        for (int s = step; s < n; s += step) {
            final int a = s, b = Math.min(n, s + step);
            fs.add(p.submit(() -> body.run(a, b)));
        }
        body.run(0, Math.min(n, step));
        for (Future<?> f : fs) {
            try {
                f.get();
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable c = e.getCause();
                if (c instanceof RuntimeException) throw (RuntimeException) c;
                if (c instanceof Error) throw (Error) c;
                throw new RuntimeException(c);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
    }
}
