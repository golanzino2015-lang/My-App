package com.mybrain.engine;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Stage 3: keep 1% of the documents aside for checking (fixed seed), learn the tokenizer from
 * the training text, check that it gives back the same text, then turn all text into tokens.
 *
 * Output in work/: tokenizer.json, train.bin and val.bin (uint16 token ids, little-endian),
 * train_docs.bin (int32 start of each training document, plus the end), token_manifest.json.
 * Every document ends with <|end|>.
 */
public final class TokenStage {
    public static final long TOKENIZER_SAMPLE_CHARS = 10_000_000L;
    static final int COMMIT_DOCS = 2000;

    private final File work;
    private final Controls controls;
    private final Listener say;

    public TokenStage(File work, Controls controls, Listener say) {
        this.work = work;
        this.controls = controls;
        this.say = say;
    }

    public File manifestFile() { return new File(work, "token_manifest.json"); }

    public Map<String, Object> manifest() throws IOException { return Files2.readJson(manifestFile()); }

    /** About 1% of documents, chosen by a fixed seed: the same seed and documents give the same choice. */
    public static Set<Integer> chooseValidation(List<String> docs, long seed) {
        int n = docs.size();
        if (n < 2) throw new UserError("There is only one document of text, so none can be kept aside for checking; add more text.");
        int nVal = (int) Math.min(n - 1, Math.max(1, Math.round(n * 0.01)));
        final byte[][] keys = new byte[n][];
        try {
            for (int i = 0; i < n; i++) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                keys[i] = md.digest((seed + ":" + TextData.hash(docs.get(i))).getBytes(StandardCharsets.UTF_8));
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            byte[] x = keys[a], y = keys[b];
            for (int k = 0; k < x.length; k++) {
                int c = Integer.compare(x[k] & 0xFF, y[k] & 0xFF);
                if (c != 0) return c;
            }
            return 0;
        });
        Set<Integer> val = new HashSet<>();
        for (int i = 0; i < nVal; i++) val.add(order[i]);
        return val;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> run(int vocabSize, long seed) throws IOException {
        Map<String, Object> man = manifest();
        if (man != null && Boolean.TRUE.equals(man.get("finished"))) {
            say.line("  The tokens were already made earlier.");
            return man;
        }
        List<String> docs = TextStage.readDocs(new File(work, "docs.bin"));
        Set<Integer> val = chooseValidation(docs, seed);
        List<String> train = new ArrayList<>(), valDocs = new ArrayList<>();
        long trainWords = 0;
        for (int i = 0; i < docs.size(); i++) {
            if (val.contains(i)) valDocs.add(docs.get(i));
            else { train.add(docs.get(i)); trainWords += TextData.words(docs.get(i)); }
        }
        docs = null;

        File tokFile = new File(work, "tokenizer.json");
        Tokenizer tok;
        if (tokFile.exists()) {
            tok = Tokenizer.fromJson(Files2.readText(tokFile));
        } else {
            say.line(String.format(Locale.US, "  Learning a %,d-piece vocabulary from your text ...", vocabSize));
            long total = 0;
            for (String d : train) total += d.length();
            int stride = (int) Math.max(1, total / TOKENIZER_SAMPLE_CHARS);
            List<String> sample = new ArrayList<>();
            for (int i = 0; i < train.size(); i += stride) sample.add(train.get(i));
            tok = Tokenizer.train(sample, vocabSize, (done, target) -> {
                TrainStatus s = new TrainStatus();
                s.phase = String.format(Locale.US, "Learning word pieces: %,d of %,d", done, target);
                say.status(s);
            }, () -> controls.stop);
            int checked = 0;
            for (int i = 0; i < train.size() && checked < 200; i += Math.max(1, train.size() / 200), checked++) {
                String d = train.get(i);
                if (!tok.decode(tok.encode(d)).equals(d))
                    throw new IllegalStateException("The tokenizer did not give back the same text for a sample document.");
            }
            Files2.writeAtomic(tokFile, tok.toJson().getBytes(StandardCharsets.UTF_8));
        }
        controls.checkStop();

        // Encoding, resumable: progress tells how many training documents are already written.
        File progFile = new File(work, "token_progress.json");
        Map<String, Object> prog = Files2.readJson(progFile);
        int doneDocs = prog == null ? 0 : Json.toInt(prog.get("docs"));
        long trainBytes = prog == null ? 0 : Json.toLong(prog.get("train_bytes"));
        long offsBytes = prog == null ? 0 : Json.toLong(prog.get("offsets_bytes"));
        File trainBin = new File(work, "train.bin"), offsBin = new File(work, "train_docs.bin");
        truncate(trainBin, trainBytes);
        truncate(offsBin, offsBytes);
        say.line(String.format(Locale.US, "  Turning %,d documents into tokens ...", train.size()));
        try (FileOutputStream tf = new FileOutputStream(trainBin, true); FileOutputStream of = new FileOutputStream(offsBin, true)) {
            BufferedOutputStream tb = new BufferedOutputStream(tf, 1 << 16), ob = new BufferedOutputStream(of, 1 << 14);
            long pos = trainBytes / 2;
            for (int i = doneDocs; i < train.size(); i++) {
                writeInt(ob, (int) pos);
                int[] ids = tok.encode(train.get(i));
                writeTokens(tb, ids);
                writeTokens(tb, new int[]{Tokenizer.END});
                pos += ids.length + 1;
                if ((i + 1) % COMMIT_DOCS == 0 || i + 1 == train.size()) {
                    tb.flush(); ob.flush(); tf.getFD().sync(); of.getFD().sync();
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("docs", i + 1); p.put("train_bytes", trainBin.length()); p.put("offsets_bytes", offsBin.length());
                    Files2.writeJson(progFile, p);
                    TrainStatus s = new TrainStatus();
                    s.phase = String.format(Locale.US, "Turning text into tokens: %,d of %,d documents", i + 1, train.size());
                    say.status(s);
                    if (controls.stop) { controls.checkStop(); }
                }
            }
            writeInt(ob, (int) pos);   // end of the last document
            ob.flush();
            of.getFD().sync();
            if (pos > Integer.MAX_VALUE) throw new UserError("There is too much text for the phone (over 2 billion tokens); use fewer words.");
        }
        long valTokens = 0;
        try (BufferedOutputStream vb = new BufferedOutputStream(new FileOutputStream(new File(work, "val.bin")), 1 << 16)) {
            for (String d : valDocs) {
                int[] ids = tok.encode(d);
                writeTokens(vb, ids);
                writeTokens(vb, new int[]{Tokenizer.END});
                valTokens += ids.length + 1;
            }
        }
        long trainTokens = trainBin.length() / 2;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("finished", true);
        m.put("train_tokens", trainTokens);
        m.put("val_tokens", valTokens);
        m.put("train_docs", train.size());
        m.put("val_docs", valDocs.size());
        m.put("train_words", trainWords);
        m.put("tokens_per_word", trainWords > 0 ? (double) trainTokens / trainWords : 1.3);
        m.put("vocab_size", tok.vocabSize());
        Files2.writeJson(manifestFile(), m);
        return m;
    }

    private static void truncate(File f, long len) throws IOException {
        if (!f.exists()) return;
        try (RandomAccessFile r = new RandomAccessFile(f, "rw")) { r.setLength(Math.min(len, r.length())); }
    }

    static void writeTokens(OutputStream out, int[] ids) throws IOException {
        byte[] b = new byte[ids.length * 2];
        for (int i = 0; i < ids.length; i++) { b[2 * i] = (byte) ids[i]; b[2 * i + 1] = (byte) (ids[i] >>> 8); }
        out.write(b);
    }

    static void writeInt(OutputStream out, int v) throws IOException {
        out.write(v); out.write(v >>> 8); out.write(v >>> 16); out.write(v >>> 24);
    }

    /** Reads a whole uint16 token file into a char array (chars are unsigned 16-bit). */
    public static char[] readTokens(File f) throws IOException {
        byte[] b = Files2.read(f);
        char[] t = new char[b.length / 2];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().get(t);
        return t;
    }

    public static int[] readInts(File f) throws IOException {
        byte[] b = Files2.read(f);
        int[] t = new int[b.length / 4];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(t);
        return t;
    }
}
