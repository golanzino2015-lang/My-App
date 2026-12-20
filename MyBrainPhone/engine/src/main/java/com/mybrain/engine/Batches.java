package com.mybrain.engine;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.LinkedHashMap;
import java.util.Map;

/** Where training rows come from. The position is part of the checkpoint, so training continues exactly. */
public interface Batches {
    /** Fills x and y ([rows * T]) with the next rows; y = -100 means "not counted in the loss". */
    void next(int[] x, int[] y, int rows, int T);

    /** Which pass over the data we are in (0-based). */
    int pass();

    Map<String, Object> state();

    void setState(Map<String, Object> s);

    /**
     * Pre-training text: the training documents in a new fixed random order for every pass,
     * one after the other; each row is the next T+1 tokens (the last one only as a target).
     */
    final class Stream implements Batches {
        private final CharBuffer tokens;
        private final int[] docStart;      // start of each document, plus the end
        private final int nDocs;
        private final long seed;
        private int pass, cursor, offset;  // pass, index in this pass's order, token inside that document
        private int[] order;

        public Stream(File trainBin, File docsBin, long seed) throws IOException {
            try (RandomAccessFile r = new RandomAccessFile(trainBin, "r"); FileChannel ch = r.getChannel()) {
                MappedByteBuffer mb = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
                mb.order(ByteOrder.LITTLE_ENDIAN);
                tokens = mb.asCharBuffer();
            }
            docStart = TokenStage.readInts(docsBin);
            nDocs = docStart.length - 1;
            if (nDocs < 1) throw new UserError("There are no training documents; train a new brain with more text.");
            this.seed = seed;
            order = Rng.permutation(nDocs, seed * 1_000_003L + pass);
        }

        public long totalTokens() { return docStart[nDocs]; }

        private int token(int doc, int off) { return tokens.get(docStart[doc] + off); }

        private int docLen(int doc) { return docStart[doc + 1] - docStart[doc]; }

        private int nextToken() {
            while (true) {
                int d = order[cursor];
                if (offset < docLen(d)) return token(d, offset++);
                offset = 0;
                cursor++;
                if (cursor >= nDocs) { pass++; cursor = 0; order = Rng.permutation(nDocs, seed * 1_000_003L + pass); }
            }
        }

        private int peekToken() {
            int c = cursor, o = offset, p = pass;
            int[] ord = order;
            while (true) {
                int d = ord[c];
                if (o < docLen(d)) return token(d, o);
                o = 0;
                c++;
                if (c >= nDocs) { p++; c = 0; ord = Rng.permutation(nDocs, seed * 1_000_003L + p); }
            }
        }

        @Override
        public void next(int[] x, int[] y, int rows, int T) {
            for (int r = 0; r < rows; r++) {
                int base = r * T;
                for (int t = 0; t < T; t++) x[base + t] = nextToken();
                for (int t = 0; t < T - 1; t++) y[base + t] = x[base + t + 1];
                y[base + T - 1] = peekToken();
            }
        }

        @Override public int pass() { return pass; }

        @Override
        public Map<String, Object> state() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pass", pass); m.put("cursor", cursor); m.put("offset", offset);
            return m;
        }

        @Override
        public void setState(Map<String, Object> s) {
            pass = Json.toInt(s.get("pass"));
            cursor = Json.toInt(s.get("cursor"));
            offset = Json.toInt(s.get("offset"));
            order = Rng.permutation(nDocs, seed * 1_000_003L + pass);
        }
    }
}
