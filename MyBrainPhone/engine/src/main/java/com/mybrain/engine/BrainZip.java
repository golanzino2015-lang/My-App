package com.mybrain.engine;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/**
 * The small brain file: brains/<name>.brain.zip, the same format as the PC version.
 *
 * weights.bin   "MYBRAINW" | uint32 version | uint64 index length | index JSON | blocks (64-byte aligned)
 *               2-D weights: int8 per output row (8 bit) or int4 in groups of 32 (4 bit);
 *               1-D norm weights in float16. The output layer is the embedding, stored once.
 * config.json, tokenizer.json, stats.json, checksum.txt (SHA-256 of every file), format_version.
 *
 * The phone writes it with the strongest zip compression Java has (deflate, level 9).
 * Opening checks file names, sizes and checksums before the weights are used.
 */
public final class BrainZip {
    static final byte[] MAGIC = "MYBRAINW".getBytes(StandardCharsets.US_ASCII);
    public static final int FORMAT_VERSION = 1;
    static final int ALIGN = 64, GROUP = 32;
    static final String[] MEMBERS = {"weights.bin", "config.json", "tokenizer.json", "stats.json", "checksum.txt", "format_version"};

    private BrainZip() {}

    /** An opened brain: the model, its tokenizer and its stats. */
    public static final class Loaded {
        public final Model model;
        public final Tokenizer tokenizer;
        public final String tokenizerJson;
        public final Map<String, Object> stats;
        public final int bits;

        Loaded(Model model, Tokenizer tok, String tokJson, Map<String, Object> stats, int bits) {
            this.model = model; this.tokenizer = tok; this.tokenizerJson = tokJson; this.stats = stats; this.bits = bits;
        }
    }

    // ------------------------------------------------------------------ quantization

    /** int8, one float32 scale per row: scale = max|row| / 127. */
    static void quantInt8(float[] w, int rows, int cols, byte[] q, float[] scale) {
        for (int r = 0; r < rows; r++) {
            float max = 0;
            for (int c = 0; c < cols; c++) max = Math.max(max, Math.abs(w[r * cols + c]));
            float s = Math.max(max, 1e-12f) / 127f;
            scale[r] = s;
            for (int c = 0; c < cols; c++) {
                float v = (float) Math.rint(w[r * cols + c] / s);
                q[r * cols + c] = (byte) Math.max(-127, Math.min(127, v));
            }
        }
    }

    /** int4 -7..7 in groups of 32 values, each with a float16 scale; two values per byte. */
    static void quantInt4(float[] w, int rows, int cols, byte[] packed, short[] scale16) {
        int padded = (cols + GROUP - 1) / GROUP * GROUP, groups = padded / GROUP, pc = padded / 2;
        float[] row = new float[padded];
        for (int r = 0; r < rows; r++) {
            Arrays.fill(row, 0f);
            System.arraycopy(w, r * cols, row, 0, cols);
            int[] q = new int[padded];
            for (int g = 0; g < groups; g++) {
                float max = 0;
                for (int i = 0; i < GROUP; i++) max = Math.max(max, Math.abs(row[g * GROUP + i]));
                short h = Half.fromFloat(Math.max(max, 1e-12f) / 7f);
                scale16[r * groups + g] = h;
                float s = Math.max(Half.toFloat(h), 1e-12f);       // quantize with the stored (rounded) scale
                for (int i = 0; i < GROUP; i++) {
                    float v = (float) Math.rint(row[g * GROUP + i] / s);
                    q[g * GROUP + i] = (int) Math.max(-7, Math.min(7, v)) + 8;   // 1..15
                }
            }
            for (int k = 0; k < pc; k++) packed[r * pc + k] = (byte) (q[2 * k] | (q[2 * k + 1] << 4));
        }
    }

    // ------------------------------------------------------------------ weights.bin

    static byte[] buildWeights(Model m, int bits) throws IOException {
        if (bits != 8 && bits != 4) throw new UserError("bits must be 8 or 4.");
        List<Model.Param> ps = new ArrayList<>(m.params);
        ps.sort(Comparator.comparing(p -> p.name));     // the same order as the PC version
        List<Object> entries = new ArrayList<>();
        ByteArrayOutputStream blobs = new ByteArrayOutputStream();
        for (Model.Param p : ps) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("name", p.name);
            e.put("shape", p.shape);
            if (p.shape.length == 1) {
                byte[] raw = new byte[p.size() * 2];
                for (int i = 0; i < p.size(); i++) { short h = Half.fromFloat(p.w[i]); raw[2 * i] = (byte) h; raw[2 * i + 1] = (byte) (h >>> 8); }
                long[] at = addBlob(blobs, raw);
                e.put("kind", "f16"); e.put("offset", at[0]); e.put("nbytes", at[1]);
            } else {
                int rows = p.shape[0], cols = p.size() / rows;
                if (bits == 8) {
                    byte[] q = new byte[p.size()];
                    float[] s = new float[rows];
                    quantInt8(p.w, rows, cols, q, s);
                    long[] at = addBlob(blobs, q);
                    ByteBuffer sb = ByteBuffer.allocate(rows * 4).order(ByteOrder.LITTLE_ENDIAN);
                    for (float f : s) sb.putFloat(f);
                    long[] st = addBlob(blobs, sb.array());
                    e.put("kind", "int8_row"); e.put("offset", at[0]); e.put("nbytes", at[1]);
                    e.put("scale_offset", st[0]); e.put("scale_nbytes", st[1]);
                } else {
                    int padded = (cols + GROUP - 1) / GROUP * GROUP, groups = padded / GROUP;
                    byte[] packed = new byte[rows * padded / 2];
                    short[] sc = new short[rows * groups];
                    quantInt4(p.w, rows, cols, packed, sc);
                    long[] at = addBlob(blobs, packed);
                    ByteBuffer sb = ByteBuffer.allocate(sc.length * 2).order(ByteOrder.LITTLE_ENDIAN);
                    for (short h : sc) sb.putShort(h);
                    long[] st = addBlob(blobs, sb.array());
                    e.put("kind", "int4_g32"); e.put("offset", at[0]); e.put("nbytes", at[1]);
                    e.put("scale_offset", st[0]); e.put("scale_nbytes", st[1]);
                    e.put("cols", cols); e.put("packed_cols", padded / 2); e.put("groups", groups);
                }
            }
            entries.add(e);
        }
        Map<String, Object> idx = new LinkedHashMap<>();
        idx.put("bits", bits);
        idx.put("tensors", entries);
        byte[] index = Json.write(idx).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MAGIC);
        ByteBuffer hb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(FORMAT_VERSION).putLong(index.length);
        out.write(hb.array());
        out.write(index);
        int pad = (int) ((ALIGN - (out.size() % ALIGN)) % ALIGN);
        out.write(new byte[pad]);
        blobs.writeTo(out);
        return out.toByteArray();
    }

    private static long[] addBlob(ByteArrayOutputStream blobs, byte[] raw) throws IOException {
        int pad = (ALIGN - (blobs.size() % ALIGN)) % ALIGN;
        blobs.write(new byte[pad]);
        long start = blobs.size();
        blobs.write(raw);
        return new long[]{start, raw.length};
    }

    @SuppressWarnings("unchecked")
    static void parseWeights(byte[] data, Model m) {
        if (data.length < 20 || !Arrays.equals(Arrays.copyOf(data, 8), MAGIC))
            throw new UserError("weights.bin in this brain file is not a MyBrain weights file.");
        ByteBuffer hb = ByteBuffer.wrap(data, 8, 12).order(ByteOrder.LITTLE_ENDIAN);
        int version = hb.getInt();
        long nIndex = hb.getLong();
        if (version > FORMAT_VERSION) throw new UserError("This brain was made by a newer MyBrain; update the app to open it.");
        if (nIndex < 0 || nIndex > data.length - 20) throw new UserError("weights.bin in this brain file is damaged.");
        Map<String, Object> idx = Json.parseObject(new String(data, 20, (int) nIndex, StandardCharsets.UTF_8));
        int base = 20 + (int) nIndex;
        base += (ALIGN - base % ALIGN) % ALIGN;
        Set<String> seen = new HashSet<>();
        for (Object o : (List<Object>) idx.get("tensors")) {
            Map<String, Object> e = (Map<String, Object>) o;
            String name = (String) e.get("name");
            Model.Param p = m.param(name);
            if (p == null) continue;                     // unknown extra tensor: ignore
            List<Object> shape = (List<Object>) e.get("shape");
            int n = 1;
            for (Object s : shape) n *= Json.toInt(s);
            if (n != p.size() || shape.size() != p.shape.length) throw new UserError("weights.bin in this brain file does not match its config.");
            String kind = (String) e.get("kind");
            if ("f16".equals(kind)) {
                ByteBuffer b = blob(data, base, e, "offset", "nbytes", n * 2);
                for (int i = 0; i < n; i++) p.w[i] = Half.toFloat(b.getShort());
            } else if ("int8_row".equals(kind)) {
                int rows = p.shape[0], cols = n / rows;
                ByteBuffer q = blob(data, base, e, "offset", "nbytes", n);
                ByteBuffer s = blob(data, base, e, "scale_offset", "scale_nbytes", rows * 4);
                for (int r = 0; r < rows; r++) {
                    float sc = s.getFloat();
                    for (int c = 0; c < cols; c++) p.w[r * cols + c] = q.get() * sc;
                }
            } else if ("int4_g32".equals(kind)) {
                int rows = p.shape[0], cols = Json.toInt(e.get("cols")), pc = Json.toInt(e.get("packed_cols")), groups = Json.toInt(e.get("groups"));
                if (rows * cols != n || pc * 2 != groups * GROUP || cols > pc * 2) throw new UserError("weights.bin in this brain file is damaged (wrong size).");
                ByteBuffer q = blob(data, base, e, "offset", "nbytes", rows * pc);
                ByteBuffer s = blob(data, base, e, "scale_offset", "scale_nbytes", rows * groups * 2);
                float[] scales = new float[rows * groups];
                for (int i = 0; i < scales.length; i++) scales[i] = Half.toFloat(s.getShort());
                for (int r = 0; r < rows; r++) {
                    for (int k = 0; k < pc; k++) {
                        int b = q.get() & 0xFF;
                        int c0 = 2 * k, c1 = 2 * k + 1;
                        if (c0 < cols) p.w[r * cols + c0] = ((b & 0x0F) - 8) * scales[r * groups + c0 / GROUP];
                        if (c1 < cols) p.w[r * cols + c1] = ((b >>> 4) - 8) * scales[r * groups + c1 / GROUP];
                    }
                }
            } else {
                throw new UserError("weights.bin uses an unknown storage type '" + kind + "'; update the app.");
            }
            seen.add(name);
        }
        for (Model.Param p : m.params) if (!seen.contains(p.name)) throw new UserError("This brain file is missing the weights " + p.name + ".");
    }

    private static ByteBuffer blob(byte[] data, int base, Map<String, Object> e, String offKey, String lenKey, long expect) {
        long off = Json.toLong(e.get(offKey)), len = Json.toLong(e.get(lenKey));
        if (len != expect) throw new UserError("weights.bin in this brain file is damaged (wrong size).");
        long start = base + off, end = start + len;
        if (off < 0 || start < base || end > data.length) throw new UserError("weights.bin in this brain file is damaged (a block points outside the file).");
        return ByteBuffer.wrap(data, (int) start, (int) len).order(ByteOrder.LITTLE_ENDIAN);
    }

    // ------------------------------------------------------------------ the zip

    public static String sha256(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder s = new StringBuilder();
            for (byte x : d) s.append(String.format("%02x", x & 0xFF));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes the brain zip (temporary file, flushed, then renamed). Returns its size in bytes. */
    public static long write(File target, Model m, String tokenizerJson, Map<String, Object> stats, int bits) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("weights.bin", buildWeights(m, bits));
        files.put("config.json", Json.pretty(m.cfg.toMap()).getBytes(StandardCharsets.UTF_8));
        files.put("tokenizer.json", tokenizerJson.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> st = new LinkedHashMap<>(stats);
        st.put("bits", bits);
        files.put("stats.json", Json.pretty(st).getBytes(StandardCharsets.UTF_8));
        files.put("format_version", (FORMAT_VERSION + "\n").getBytes(StandardCharsets.US_ASCII));
        StringBuilder sums = new StringBuilder();
        for (Map.Entry<String, byte[]> e : files.entrySet()) sums.append(sha256(e.getValue())).append("  ").append(e.getKey()).append('\n');
        files.put("checksum.txt", sums.toString().getBytes(StandardCharsets.US_ASCII));
        target.getParentFile().mkdirs();
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
            ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(fo, 1 << 16));
            z.setLevel(Deflater.BEST_COMPRESSION);
            for (String name : MEMBERS) {
                z.putNextEntry(new ZipEntry(name));
                z.write(files.get(name));
                z.closeEntry();
            }
            z.finish();
            z.flush();
            fo.getFD().sync();
            z.close();
        }
        Files2.move(tmp, target);
        return target.length();
    }

    static void checkName(String name) {
        boolean bad = name.startsWith("/") || name.startsWith("\\") || name.contains("\\") || name.contains(":")
                || Arrays.asList(name.split("/")).contains("..") || !Arrays.asList(MEMBERS).contains(name);
        if (bad) throw new UserError("This brain file contains a file with an unsafe or unknown name ('" + name + "'), so it was not opened.");
    }

    static final long SMALL_LIMIT = 32L << 20;   // config, tokenizer, stats, checksums

    static final String OLD_PC = "This brain file was made by an older MyBrain on a PC with a compression the phone cannot open; "
            + "load it on the PC and type /export to rewrite it.";

    /** True if the zip's central directory names a method other than stored or deflate (like LZMA). */
    static boolean usesOtherCompression(File f) {
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            long n = r.length();
            int tail = (int) Math.min(n, 1 << 20);
            byte[] b = new byte[tail];
            r.seek(n - tail);
            r.readFully(b);
            for (int i = 0; i + 12 <= b.length; i++) {
                if (b[i] == 'P' && b[i + 1] == 'K' && b[i + 2] == 1 && b[i + 3] == 2) {
                    int method = (b[i + 10] & 0xff) | (b[i + 11] & 0xff) << 8;
                    if (method != 0 && method != 8) return true;
                }
            }
        } catch (IOException ignored) {
            // treated as damaged
        }
        return false;
    }

    /** Opens a brain zip safely. */
    @SuppressWarnings("unchecked")
    public static Loaded read(File f) throws IOException {
        if (!f.exists()) throw new UserError("The brain file " + f.getName() + " does not exist.");
        Map<String, byte[]> files = new HashMap<>();
        try (ZipFile z = new ZipFile(f)) {
            List<ZipEntry> entries = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                checkName(e.getName());
                if (e.getMethod() != ZipEntry.DEFLATED && e.getMethod() != ZipEntry.STORED)
                    throw new UserError(OLD_PC);
                entries.add(e);
            }
            for (String name : MEMBERS) {
                boolean found = false;
                for (ZipEntry e : entries) if (e.getName().equals(name)) found = true;
                if (!found) throw new UserError(f.getName() + " is not a complete brain file (" + name + " is missing).");
            }
            // Read the small files first, then limit weights.bin by what the config says.
            for (String name : MEMBERS) if (!name.equals("weights.bin")) files.put(name, readLimited(z, z.getEntry(name), SMALL_LIMIT));
            Config cfg;
            try {
                cfg = Config.fromMap(Json.parseObject(new String(files.get("config.json"), StandardCharsets.UTF_8)));
            } catch (IllegalArgumentException e) {
                throw new UserError(f.getName() + " is damaged: its config.json cannot be read.");
            }
            long limit = (long) (cfg.parameters() * 1.25) + (1 << 20);
            files.put("weights.bin", readLimited(z, z.getEntry("weights.bin"), limit));
        } catch (ZipException e) {
            if (usesOtherCompression(f)) throw new UserError(OLD_PC);
            throw new UserError(f.getName() + " is not a valid brain file (the zip is damaged).");
        }
        Map<String, String> sums = new HashMap<>();
        for (String line : new String(files.get("checksum.txt"), StandardCharsets.US_ASCII).split("\n")) {
            String[] parts = line.trim().split("[ \\t]+", 2);
            if (parts.length == 2) sums.put(parts[1], parts[0]);
        }
        for (String name : MEMBERS) {
            if (name.equals("checksum.txt")) continue;
            if (!sha256(files.get(name)).equals(sums.get(name)))
                throw new UserError(f.getName() + " is damaged: the checksum of " + name + " does not match; export it again.");
        }
        int version = Integer.parseInt(new String(files.get("format_version"), StandardCharsets.US_ASCII).trim());
        if (version > FORMAT_VERSION) throw new UserError("This brain was made by a newer MyBrain; update the app to open it.");
        Config cfg = Config.fromMap(Json.parseObject(new String(files.get("config.json"), StandardCharsets.UTF_8)));
        Model m = new Model(cfg);
        parseWeights(files.get("weights.bin"), m);
        String tokJson = new String(files.get("tokenizer.json"), StandardCharsets.UTF_8);
        Tokenizer tok = Tokenizer.fromJson(tokJson);
        if (tok.vocabSize() != cfg.vocabSize) throw new UserError(f.getName() + " is damaged: the tokenizer does not match the brain.");
        Map<String, Object> stats = Json.parseObject(new String(files.get("stats.json"), StandardCharsets.UTF_8));
        int bits = stats.get("bits") instanceof Number ? Json.toInt(stats.get("bits")) : 8;
        return new Loaded(m, tok, tokJson, stats, bits);
    }

    private static byte[] readLimited(ZipFile z, ZipEntry e, long limit) throws IOException {
        if (e.getSize() > limit) throw new UserError("A file inside this brain zip is far bigger than its config allows, so it was not opened.");
        try (InputStream in = z.getInputStream(e)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) throw new UserError("A file inside this brain zip is far bigger than its config allows, so it was not opened.");
                b.write(buf, 0, n);
            }
            return b.toByteArray();
        }
    }

    /** Only the stats of a brain zip (for the list of brains), or null if it cannot be read. */
    public static Map<String, Object> peekStats(File f) {
        try (ZipFile z = new ZipFile(f)) {
            ZipEntry e = z.getEntry("stats.json");
            if (e == null) return null;
            return Json.parseObject(new String(readLimited(z, e, SMALL_LIMIT), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
