package com.mybrain.engine;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Our own byte-level BPE tokenizer: text -> UTF-8 bytes -> word pieces.
 *
 * It works like the PC version (byte-level pre-tokenization with the GPT-2 split rule, then
 * merges) and reads and writes the same tokenizer.json layout, so brains move between the
 * phone and the PC. The merges are learned from your own text; nothing is downloaded.
 */
public final class Tokenizer {
    public static final String[] SPECIAL = {"<|end|>", "<|user|>", "<|brain|>", "<|pad|>"};
    public static final int END = 0, USER = 1, BRAIN = 2, PAD = 3;

    /** The GPT-2 / ByteLevel split rule: contractions, letters, numbers, other symbols, spaces. */
    // Whitespace is spelled out (the Unicode White_Space characters) instead of using \\s with
    // Pattern.UNICODE_CHARACTER_CLASS: Android does not support that flag, and plain \\s means
    // different things on desktop Java and Android. \\p{L} and \\p{N} are Unicode on both.
    static final Pattern SPLIT = Pattern.compile(
            "'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^" + TextData.WS + "\\p{L}\\p{N}]+|[" + TextData.WS + "]+(?![^"
                    + TextData.WS + "])|[" + TextData.WS + "]+");

    static final char[] BYTE_CHAR = new char[256];       // byte -> printable char
    static final int[] CHAR_BYTE = new int[512];          // printable char -> byte (or -1)

    static {
        boolean[] direct = new boolean[256];
        for (int b = '!'; b <= '~'; b++) direct[b] = true;
        for (int b = 0xA1; b <= 0xAC; b++) direct[b] = true;
        for (int b = 0xAE; b <= 0xFF; b++) direct[b] = true;
        int n = 0;
        for (int b = 0; b < 256; b++) BYTE_CHAR[b] = direct[b] ? (char) b : (char) (256 + n++);
        Arrays.fill(CHAR_BYTE, -1);
        for (int b = 0; b < 256; b++) CHAR_BYTE[BYTE_CHAR[b]] = b;
    }

    private final List<String> idToToken;
    private final Map<String, Integer> tokenToId;
    private final Map<Long, Integer> mergeRank = new HashMap<>();   // (left id, right id) -> rank
    private final Map<Long, Integer> mergeResult = new HashMap<>(); // (left id, right id) -> merged id
    private final List<int[]> merges;                               // in order: {left, right}
    private final Map<String, int[]> cache = new HashMap<>();

    private Tokenizer(List<String> idToToken, List<int[]> merges) {
        this.idToToken = idToToken;
        this.tokenToId = new HashMap<>();
        for (int i = 0; i < idToToken.size(); i++) tokenToId.put(idToToken.get(i), i);
        for (int i = 0; i < SPECIAL.length; i++) {
            Integer id = tokenToId.get(SPECIAL[i]);
            if (id == null || id != i) throw new UserError("The tokenizer is damaged (special tokens are missing); train a new brain.");
        }
        this.merges = merges;
        for (int r = 0; r < merges.size(); r++) {
            int[] mg = merges.get(r);
            String joined = idToToken.get(mg[0]) + idToToken.get(mg[1]);
            Integer res = tokenToId.get(joined);
            if (res == null) throw new UserError("The tokenizer is damaged (a merge makes an unknown piece); train a new brain.");
            long key = key(mg[0], mg[1]);
            if (!mergeRank.containsKey(key)) {
                mergeRank.put(key, r);
                mergeResult.put(key, res);
            }
        }
        for (int b = 0; b < 256; b++) {
            if (!tokenToId.containsKey(String.valueOf(BYTE_CHAR[b])))
                throw new UserError("The tokenizer is damaged (a byte piece is missing); train a new brain.");
        }
    }

    private static long key(int a, int b) { return ((long) a << 32) | (b & 0xFFFFFFFFL); }

    public int vocabSize() { return idToToken.size(); }

    // ------------------------------------------------------------------ pre-tokenization

    /** Splits text into pre-tokens and maps their UTF-8 bytes to printable chars. */
    static List<String> pretokenize(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = SPLIT.matcher(text);
        while (m.find()) out.add(toByteChars(m.group()));
        return out;
    }

    static String toByteChars(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        char[] c = new char[b.length];
        for (int i = 0; i < b.length; i++) c[i] = BYTE_CHAR[b[i] & 0xFF];
        return new String(c);
    }

    // ------------------------------------------------------------------ encode / decode

    public int[] encode(String text) {
        IntList out = new IntList(text.length() / 3 + 4);
        Matcher m = SPLIT.matcher(text);
        while (m.find()) {
            String w = toByteChars(m.group());
            int[] ids = cache.get(w);
            if (ids == null) {
                ids = encodeWord(w);
                if (cache.size() > 200_000) cache.clear();
                cache.put(w, ids);
            }
            out.addAll(ids);
        }
        return out.toArray();
    }

    private int[] encodeWord(String w) {
        int n = w.length();
        int[] sym = new int[n];
        for (int i = 0; i < n; i++) sym[i] = tokenToId.get(String.valueOf(w.charAt(i)));
        while (n > 1) {
            int bestRank = Integer.MAX_VALUE;
            long bestKey = 0;
            for (int i = 0; i + 1 < n; i++) {
                Integer r = mergeRank.get(key(sym[i], sym[i + 1]));
                if (r != null && r < bestRank) { bestRank = r; bestKey = key(sym[i], sym[i + 1]); }
            }
            if (bestRank == Integer.MAX_VALUE) break;
            int a = (int) (bestKey >>> 32), b = (int) bestKey, res = mergeResult.get(bestKey);
            int o = 0;
            for (int i = 0; i < n; i++) {
                if (i + 1 < n && sym[i] == a && sym[i + 1] == b) { sym[o++] = res; i++; }
                else sym[o++] = sym[i];
            }
            n = o;
        }
        return Arrays.copyOf(sym, n);
    }

    /** Bytes of the pieces (special tokens are skipped). */
    public byte[] bytes(int[] ids, int from, int to) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        for (int k = from; k < to; k++) {
            int id = ids[k];
            if (id < SPECIAL.length || id >= idToToken.size()) continue;
            String t = idToToken.get(id);
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                int v = c < CHAR_BYTE.length ? CHAR_BYTE[c] : -1;
                if (v >= 0) b.write(v);
            }
        }
        return b.toByteArray();
    }

    public String decode(int[] ids) { return utf8(bytes(ids, 0, ids.length)); }

    public static String utf8(byte[] b) {
        CharsetDecoder d = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        try {
            CharBuffer cb = d.decode(ByteBuffer.wrap(b));
            return cb.toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    /** Turns tokens into text as they arrive, holding back a character that is not complete yet. */
    public final class StreamDecoder {
        private final IntList ids = new IntList(64);
        private int shown;

        public String add(int id) {
            ids.add(id);
            String all = decode(ids.toArray());
            int end = all.length();
            while (end > shown && all.charAt(end - 1) == '\ufffd') end--;
            if (end <= shown) return "";
            String out = all.substring(shown, end);
            shown = end;
            return out;
        }

        public String flush() {
            String all = decode(ids.toArray());
            String out = all.length() > shown ? all.substring(shown) : "";
            shown = all.length();
            return out;
        }
    }

    public StreamDecoder streamDecoder() { return new StreamDecoder(); }

    // ------------------------------------------------------------------ training

    public interface Progress { void update(int merges, int target); }

    /**
     * Learns a vocabulary of vocabSize pieces from texts: 4 special tokens, the 256 byte pieces,
     * then the most frequent neighbour pairs, merged one at a time (pairs seen fewer than 2 times are not merged).
     */
    public static Tokenizer train(Iterable<String> texts, int vocabSize, Progress progress, java.util.function.BooleanSupplier stop) {
        Map<String, Integer> wordCounts = new HashMap<>();
        for (String t : texts) {
            Matcher m = SPLIT.matcher(t);
            while (m.find()) wordCounts.merge(toByteChars(m.group()), 1, Integer::sum);
            if (stop != null && stop.getAsBoolean()) throw new StopRequested();
        }
        List<String> vocab = new ArrayList<>(Arrays.asList(SPECIAL));
        List<Character> alphabet = new ArrayList<>();
        for (int b = 0; b < 256; b++) alphabet.add(BYTE_CHAR[b]);
        Collections.sort(alphabet);
        Map<String, Integer> ids = new HashMap<>();
        for (String s : SPECIAL) ids.put(s, ids.size());
        for (char c : alphabet) { ids.put(String.valueOf(c), vocab.size()); vocab.add(String.valueOf(c)); }

        // Words as id sequences, with their counts. Sorted for a fixed result.
        List<String> keys = new ArrayList<>(wordCounts.keySet());
        Collections.sort(keys);
        int W = keys.size();
        int[][] words = new int[W][];
        long[] counts = new long[W];
        for (int w = 0; w < W; w++) {
            String s = keys.get(w);
            int[] sym = new int[s.length()];
            for (int i = 0; i < sym.length; i++) sym[i] = ids.get(String.valueOf(s.charAt(i)));
            words[w] = sym;
            counts[w] = wordCounts.get(s);
        }
        wordCounts = null;

        Map<Long, Long> pairCount = new HashMap<>();
        Map<Long, Set<Integer>> where = new HashMap<>();
        for (int w = 0; w < W; w++) addPairs(words[w], counts[w], w, pairCount, where);
        // Max-heap of (count, pair); entries go stale and are checked when popped.
        PriorityQueue<long[]> heap = new PriorityQueue<>((x, y) -> x[0] != y[0] ? Long.compare(y[0], x[0]) : Long.compare(x[1], y[1]));
        for (Map.Entry<Long, Long> e : pairCount.entrySet()) heap.add(new long[]{e.getValue(), e.getKey()});

        List<int[]> merges = new ArrayList<>();
        int target = vocabSize - vocab.size();
        while (vocab.size() < vocabSize && !heap.isEmpty()) {
            long[] top = heap.poll();
            Long cur = pairCount.get(top[1]);
            if (cur == null || cur != top[0]) continue;    // stale
            if (cur < 2) break;
            int a = (int) (top[1] >>> 32), b = (int) (long) top[1];
            String merged = vocab.get(a) + vocab.get(b);
            int newId;
            if (ids.containsKey(merged)) newId = ids.get(merged);
            else { newId = vocab.size(); vocab.add(merged); ids.put(merged, newId); }
            merges.add(new int[]{a, b});
            Set<Integer> affected = where.remove(top[1]);
            pairCount.remove(top[1]);
            Set<Long> touched = new HashSet<>();
            if (affected != null) {
                for (int w : affected) {
                    int[] sym = words[w];
                    removePairs(sym, counts[w], w, pairCount, where, touched);
                    int[] out = new int[sym.length];
                    int o = 0;
                    for (int i = 0; i < sym.length; i++) {
                        if (i + 1 < sym.length && sym[i] == a && sym[i + 1] == b) { out[o++] = newId; i++; }
                        else out[o++] = sym[i];
                    }
                    words[w] = Arrays.copyOf(out, o);
                    addPairs(words[w], counts[w], w, pairCount, where);
                    for (int i = 0; i + 1 < words[w].length; i++) touched.add(key(words[w][i], words[w][i + 1]));
                }
            }
            for (long k : touched) {
                Long c = pairCount.get(k);
                if (c != null && c > 0) heap.add(new long[]{c, k});
            }
            if (progress != null && merges.size() % 64 == 0) progress.update(merges.size(), target);
            if (stop != null && merges.size() % 64 == 0 && stop.getAsBoolean()) throw new StopRequested();
        }
        if (progress != null) progress.update(merges.size(), target);
        return new Tokenizer(vocab, merges);
    }

    private static void addPairs(int[] sym, long count, int w, Map<Long, Long> pc, Map<Long, Set<Integer>> where) {
        for (int i = 0; i + 1 < sym.length; i++) {
            long k = key(sym[i], sym[i + 1]);
            pc.merge(k, count, Long::sum);
            where.computeIfAbsent(k, x -> new HashSet<>()).add(w);
        }
    }

    private static void removePairs(int[] sym, long count, int w, Map<Long, Long> pc, Map<Long, Set<Integer>> where, Set<Long> touched) {
        for (int i = 0; i + 1 < sym.length; i++) {
            long k = key(sym[i], sym[i + 1]);
            Long c = pc.get(k);
            if (c != null) {
                long nc = c - count;
                if (nc <= 0) pc.remove(k); else pc.put(k, nc);
            }
            Set<Integer> s = where.get(k);
            if (s != null) { s.remove(w); if (s.isEmpty()) where.remove(k); }
            touched.add(k);
        }
    }

    /** Thrown when the user asked to stop while a long step was running. */
    public static final class StopRequested extends RuntimeException {
        public StopRequested() { super("stopped"); }
    }

    // ------------------------------------------------------------------ tokenizer.json

    /** The same layout as the PC version (Hugging Face tokenizers format). */
    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", "1.0");
        root.put("truncation", null);
        root.put("padding", null);
        List<Object> added = new ArrayList<>();
        for (int i = 0; i < SPECIAL.length; i++) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", i); t.put("content", SPECIAL[i]); t.put("single_word", false); t.put("lstrip", false);
            t.put("rstrip", false); t.put("normalized", false); t.put("special", true);
            added.add(t);
        }
        root.put("added_tokens", added);
        root.put("normalizer", null);
        Map<String, Object> pre = new LinkedHashMap<>();
        pre.put("type", "ByteLevel"); pre.put("add_prefix_space", false); pre.put("trim_offsets", true); pre.put("use_regex", true);
        root.put("pre_tokenizer", pre);
        root.put("post_processor", null);
        Map<String, Object> dec = new LinkedHashMap<>();
        dec.put("type", "ByteLevel"); dec.put("add_prefix_space", true); dec.put("trim_offsets", true); dec.put("use_regex", true);
        root.put("decoder", dec);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("type", "BPE"); model.put("dropout", null); model.put("unk_token", null);
        model.put("continuing_subword_prefix", null); model.put("end_of_word_suffix", null);
        model.put("fuse_unk", false); model.put("byte_fallback", false); model.put("ignore_merges", false);
        Map<String, Object> vocab = new LinkedHashMap<>();
        for (int i = 0; i < idToToken.size(); i++) vocab.put(idToToken.get(i), i);
        model.put("vocab", vocab);
        List<Object> ms = new ArrayList<>();
        for (int[] mg : merges) ms.add(Arrays.asList(idToToken.get(mg[0]), idToToken.get(mg[1])));
        model.put("merges", ms);
        root.put("model", model);
        return Json.pretty(root);
    }

    @SuppressWarnings("unchecked")
    public static Tokenizer fromJson(String text) {
        try {
            Map<String, Object> root = Json.parseObject(text);
            Map<String, Object> model = (Map<String, Object>) root.get("model");
            Map<String, Object> pre = (Map<String, Object>) root.get("pre_tokenizer");
            if (model == null || !"BPE".equals(model.get("type")) || pre == null || !"ByteLevel".equals(pre.get("type")))
                throw new UserError("This brain uses a kind of tokenizer MyBrain cannot read.");
            Map<String, Object> vocab = (Map<String, Object>) model.get("vocab");
            String[] arr = new String[vocab.size()];
            for (Map.Entry<String, Object> e : vocab.entrySet()) {
                int id = Json.toInt(e.getValue());
                if (id < 0 || id >= arr.length || arr[id] != null) throw new UserError("The tokenizer is damaged (bad piece numbers); train a new brain.");
                arr[id] = e.getKey();
            }
            Map<String, Integer> ids = new HashMap<>();
            for (int i = 0; i < arr.length; i++) ids.put(arr[i], i);
            List<int[]> merges = new ArrayList<>();
            for (Object o : (List<Object>) model.get("merges")) {
                String a, b;
                if (o instanceof List) { a = (String) ((List<Object>) o).get(0); b = (String) ((List<Object>) o).get(1); }
                else { String s = (String) o; int sp = s.indexOf(' '); a = s.substring(0, sp); b = s.substring(sp + 1); }
                Integer ia = ids.get(a), ib = ids.get(b);
                if (ia == null || ib == null) throw new UserError("The tokenizer is damaged (a merge uses an unknown piece); train a new brain.");
                merges.add(new int[]{ia, ib});
            }
            return new Tokenizer(new ArrayList<>(Arrays.asList(arr)), merges);
        } catch (UserError e) {
            throw e;
        } catch (RuntimeException e) {
            throw new UserError("The tokenizer file is damaged; train a new brain.", e);
        }
    }
}
