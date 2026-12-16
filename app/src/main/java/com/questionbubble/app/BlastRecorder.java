package com.questionbubble.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Bug-report recorder for auto-play. When it's on (Settings → "Record auto-play"), every drag saves
 * the screenshots the app looked at, with what it found drawn on top, plus a log of each decision,
 * to Downloads/BlastBot/<time>/. Only the first MAX_MOVES moves of each run are kept.
 *
 * Marks on the pictures: blue = the board it found, green = where the piece should go,
 * yellow ring = where it expected the held piece, red = where it actually saw it, white = the finger.
 */
final class BlastRecorder {

    static final int MAX_MOVES = 12;

    private final Context c;
    private final String folder;
    private final StringBuilder log = new StringBuilder();
    private int moves;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    BlastRecorder(Context c) {
        this.c = c.getApplicationContext();
        folder = Environment.DIRECTORY_DOWNLOADS + "/BlastBot/"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }

    /** Is there room for another move in this run? */
    boolean wanted() {
        return moves < MAX_MOVES;
    }

    synchronized void startMove(String what) {
        moves++;
        line("");
        line("=== move " + moves + ": " + what);
    }

    int move() {
        return moves;
    }

    synchronized void line(String s) {
        log.append(s).append('\n');
    }

    /** Save the log so far. */
    synchronized void flush() {
        save("log.txt", "text/plain", log.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Save a screenshot with marks: target cells (row, col, shape), where the held piece was expected
     * and seen (centre of mass, in board cells), and the finger (screen pixels). NaN skips a mark.
     */
    void frame(String name, int[] px, int w, int h, BlastVision.Grid g, BlastEngine.Move m,
               float expRow, float expCol, float seenRow, float seenCol, float fingerX, float fingerY) {
        try {
            Bitmap full = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
            float k = 0.5f;
            Bitmap b = Bitmap.createScaledBitmap(full, Math.round(w * k), Math.round(h * k), true);
            full.recycle();
            Bitmap mb = b.copy(Bitmap.Config.ARGB_8888, true);
            b.recycle();
            Canvas cv = new Canvas(mb);
            cv.scale(k, k);
            paint.setStyle(Paint.Style.STROKE);
            if (g != null) {
                paint.setStrokeWidth(4);
                paint.setColor(0xFF3B82F6);
                cv.drawRect(g.x0, g.y0, g.right(), g.bottom(), paint);
                if (m != null) {
                    paint.setColor(0xFF22C55E);
                    paint.setStrokeWidth(6);
                    for (int r = 0; r < m.piece.h; r++)
                        for (int cc = 0; cc < m.piece.w; cc++)
                            if (m.piece.filled(r, cc))
                                cv.drawRect(g.cx(m.col + cc) + 6, g.cy(m.row + r) + 6, g.cx(m.col + cc + 1) - 6, g.cy(m.row + r + 1) - 6, paint);
                }
                if (!Float.isNaN(expRow)) {
                    paint.setColor(0xFFFACC15);
                    paint.setStrokeWidth(6);
                    cv.drawCircle(g.cx(expCol), g.cy(expRow), g.cell * BlastVision.HELD_RADIUS, paint);
                    cv.drawCircle(g.cx(expCol), g.cy(expRow), 14, paint);
                }
                if (!Float.isNaN(seenRow)) {
                    paint.setColor(0xFFEF4444);
                    paint.setStrokeWidth(8);
                    float x = g.cx(seenCol), y = g.cy(seenRow), s = g.cell * 0.4f;
                    cv.drawLine(x - s, y, x + s, y, paint);
                    cv.drawLine(x, y - s, x, y + s, paint);
                    cv.drawCircle(x, y, s, paint);
                }
            }
            if (!Float.isNaN(fingerX)) {
                paint.setColor(0xFFFFFFFF);
                paint.setStrokeWidth(8);
                cv.drawCircle(fingerX, fingerY, 34, paint);
                paint.setColor(0xFF000000);
                paint.setStrokeWidth(3);
                cv.drawCircle(fingerX, fingerY, 40, paint);
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            mb.compress(Bitmap.CompressFormat.JPEG, 80, out);
            mb.recycle();
            save(name, "image/jpeg", out.toByteArray());
        } catch (Throwable e) {
            line("could not save " + name + ": " + e);
        }
    }

    private void save(String name, String mime, byte[] data) {
        try {
            ContentResolver cr = c.getContentResolver();
            Uri coll = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            // replace an earlier copy of the same file (the log is saved again and again)
            String sel = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?";
            String[] args = {folder + "/", name};
            cr.delete(coll, sel, args);
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
            Uri uri = cr.insert(coll, v);
            if (uri == null) return;
            try (OutputStream os = cr.openOutputStream(uri)) {
                if (os != null) os.write(data);
            }
        } catch (Throwable ignored) {
        }
    }
}
