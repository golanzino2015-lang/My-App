package com.mybrain.engine;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Checkpoints to continue training: weights, optimizer state (optional), and a JSON header with
 * the config, step, data position, random state and best loss. Plain binary, no Java
 * serialization. A CRC32 at the end detects damaged files.
 *
 * Layout: "MYBRAINC" | int version | int full (1 = with optimizer) | int headerBytes | header JSON | for each param: weights,
 * then (if full) m and v, all float32 little-endian | long CRC32 of everything before.
 *
 * In runs/<name>/checkpoints/: latest.ckpt, previous.ckpt, best.ckpt (weights only).
 * Writes go to a temporary file that is flushed to disk and then renamed.
 */
public final class Checkpoint {
    static final byte[] MAGIC = "MYBRAINC".getBytes(StandardCharsets.US_ASCII);
    static final int VERSION = 1;

    private final File dir;

    public Checkpoint(File dir) { this.dir = dir; }

    public File latest() { return new File(dir, "latest.ckpt"); }
    public File previous() { return new File(dir, "previous.ckpt"); }
    public File best() { return new File(dir, "best.ckpt"); }

    public boolean any() { return latest().exists() || previous().exists() || new File(dir, "latest.ckpt.new").exists(); }

    /** Full checkpoint: the current latest becomes previous. */
    public void saveFull(Model m, Map<String, Object> header) throws IOException {
        dir.mkdirs();
        File tmp = new File(dir, "latest.ckpt.new");
        write(tmp, m, header, true);
        if (latest().exists()) Files2.move(latest(), previous());
        Files2.move(tmp, latest());
    }

    /** Weights of the best validation result so far. */
    public void saveBest(Model m, Map<String, Object> header) throws IOException {
        dir.mkdirs();
        File tmp = new File(dir, "best.ckpt.new");
        write(tmp, m, header, false);
        Files2.move(tmp, best());
    }

    private static void write(File f, Model m, Map<String, Object> header, boolean full) throws IOException {
        byte[] head = Json.write(header).getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        try (FileOutputStream fo = new FileOutputStream(f)) {
            OutputStream out = new CheckedOut(new BufferedOutputStream(fo, 1 << 16), crc);
            out.write(MAGIC);
            out.write(le(VERSION, 4));
            out.write(le(full ? 1 : 0, 4));
            out.write(le(head.length, 4));
            out.write(head);
            byte[] buf = new byte[1 << 16];
            for (Model.Param p : m.params) {
                writeFloats(out, p.w, buf);
                if (full) { writeFloats(out, p.m, buf); writeFloats(out, p.v, buf); }
            }
            out.flush();
            ByteBuffer c = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(crc.getValue());
            fo.write(c.array());
            fo.flush();
            fo.getFD().sync();
        }
    }

    private static byte[] le(int v, int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (v >>> (8 * i));
        return b;
    }

    private static void writeFloats(OutputStream out, float[] a, byte[] buf) throws IOException {
        int per = buf.length / 4;
        for (int s = 0; s < a.length; s += per) {
            int n = Math.min(per, a.length - s);
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < n; i++) bb.putFloat(a[s + i]);
            out.write(buf, 0, n * 4);
        }
    }

    /** The JSON header of a checkpoint, or null if it is missing or damaged. */
    public static Map<String, Object> header(File f) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f)))) {
            byte[] magic = new byte[8];
            in.readFully(magic);
            if (!java.util.Arrays.equals(magic, MAGIC)) return null;
            ByteBuffer b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            in.readFully(b.array());
            b.getInt(); b.getInt();
            int n = b.getInt();
            if (n < 0 || n > (16 << 20)) return null;
            byte[] head = new byte[n];
            in.readFully(head);
            return Json.parseObject(new String(head, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Loads a checkpoint into m (which must have the matching config). Returns the header. */
    public static Map<String, Object> load(File f, Model m, boolean wantOptimizer) throws IOException {
        long len = f.length();
        if (len < 32) throw new IOException("checkpoint too short");
        CRC32 crc = new CRC32();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 1 << 16))) {
            CheckedIn cin = new CheckedIn(in, crc, len - 8);
            byte[] magic = cin.read(8);
            if (!java.util.Arrays.equals(magic, MAGIC)) throw new IOException("not a MyBrain checkpoint");
            ByteBuffer b = ByteBuffer.wrap(cin.read(12)).order(ByteOrder.LITTLE_ENDIAN);
            int version = b.getInt(), full = b.getInt(), n = b.getInt();
            if (version > VERSION) throw new UserError("This checkpoint was made by a newer MyBrain; update the app.");
            if (n < 0 || n > (16 << 20)) throw new IOException("damaged header");
            Map<String, Object> header = Json.parseObject(new String(cin.read(n), StandardCharsets.UTF_8));
            @SuppressWarnings("unchecked")
            Config cfg = Config.fromMap((Map<String, Object>) header.get("config"));
            if (cfg.dim != m.cfg.dim || cfg.nLayers != m.cfg.nLayers || cfg.vocabSize != m.cfg.vocabSize || cfg.nHeads != m.cfg.nHeads)
                throw new IOException("checkpoint is for a different brain size");
            long expect = 8 + 12 + n + 8;
            for (Model.Param p : m.params) expect += 4L * p.size() * (full == 1 ? 3 : 1);
            if (expect != len) throw new IOException("checkpoint has the wrong length");
            for (Model.Param p : m.params) {
                readFloats(cin, p.w);
                if (full == 1) {
                    if (wantOptimizer) { readFloats(cin, p.m); readFloats(cin, p.v); }
                    else { cin.skip(8L * p.size()); }
                } else if (wantOptimizer) {
                    java.util.Arrays.fill(p.m, 0f);
                    java.util.Arrays.fill(p.v, 0f);
                }
            }
            byte[] tail = new byte[8];
            in.readFully(tail);
            long stored = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (stored != crc.getValue()) throw new IOException("checkpoint checksum does not match");
            header.put("_full", full == 1);
            return header;
        }
    }

    private static void readFloats(CheckedIn in, float[] a) throws IOException {
        int per = 1 << 14;
        for (int s = 0; s < a.length; s += per) {
            int n = Math.min(per, a.length - s);
            ByteBuffer bb = ByteBuffer.wrap(in.read(n * 4)).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < n; i++) a[s + i] = bb.getFloat();
        }
    }

    /**
     * Loads the newest checkpoint that is not damaged: latest, then an unfinished latest.ckpt.new,
     * then previous. Returns the header, or null if none can be read.
     */
    public Map<String, Object> loadNewest(Model m, boolean wantOptimizer, Listener say) {
        File[] order = {latest(), new File(dir, "latest.ckpt.new"), previous()};
        for (File f : order) {
            if (!f.exists()) continue;
            try {
                Map<String, Object> h = load(f, m, wantOptimizer);
                if (f != order[0] && say != null) say.line("  The newest checkpoint was damaged, so the one before it was used (" + f.getName() + ").");
                return h;
            } catch (IOException | RuntimeException e) {
                if (e instanceof UserError) throw (UserError) e;
            }
        }
        return null;
    }

    private static final class CheckedOut extends FilterOutputStream {
        private final CRC32 crc;
        CheckedOut(OutputStream out, CRC32 crc) { super(out); this.crc = crc; }
        @Override public void write(int b) throws IOException { crc.update(b); out.write(b); }
        @Override public void write(byte[] b, int off, int len) throws IOException { crc.update(b, off, len); out.write(b, off, len); }
    }

    private static final class CheckedIn {
        private final DataInputStream in;
        private final CRC32 crc;
        private long left;
        CheckedIn(DataInputStream in, CRC32 crc, long limit) { this.in = in; this.crc = crc; this.left = limit; }
        byte[] read(int n) throws IOException {
            if (n > left) throw new IOException("checkpoint too short");
            byte[] b = new byte[n];
            in.readFully(b);
            crc.update(b, 0, n);
            left -= n;
            return b;
        }
        void skip(long n) throws IOException {
            while (n > 0) { int k = (int) Math.min(n, 1 << 16); read(k); n -= k; }
        }
    }
}
