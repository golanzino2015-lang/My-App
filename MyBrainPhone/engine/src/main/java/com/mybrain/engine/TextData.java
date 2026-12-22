package com.mybrain.engine;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reading, cleaning and cutting text. The same rules as the PC version. */
public final class TextData {
    private TextData() {}

    public static final int MAX_DOC_WORDS = 1000;
    public static final int MIN_DOC_WORDS = 5;
    public static final int MIN_DOC_CHARS = 20;
    public static final int MIN_OFFLINE_WORDS = 100_000;

    // ------------------------------------------------------------------ decoding files

    /** Decodes file bytes: BOM, then UTF-16 guess, UTF-8, Windows-1252. Returns {text, encoding name}. */
    public static String[] decode(byte[] raw) {
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF)
            return new String[]{new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8), "UTF-8 (with BOM)"};
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE)
            return new String[]{new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE), "UTF-16"};
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF)
            return new String[]{new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE), "UTF-16"};
        if (raw.length >= 4) {   // UTF-16 without BOM: many zero bytes in odd or even places
            int n = Math.min(raw.length, 4000) & ~1, zeroOdd = 0, zeroEven = 0;
            for (int i = 0; i < n; i += 2) { if (raw[i] == 0) zeroEven++; if (raw[i + 1] == 0) zeroOdd++; }
            if (zeroOdd > n / 2 * 0.4) return new String[]{new String(raw, StandardCharsets.UTF_16LE), "UTF-16"};
            if (zeroEven > n / 2 * 0.4) return new String[]{new String(raw, StandardCharsets.UTF_16BE), "UTF-16"};
        }
        try {
            String s = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
            return new String[]{s, "UTF-8"};
        } catch (CharacterCodingException e) {
            return new String[]{cp1252(raw), "Windows-1252"};
        }
    }

    private static final char[] CP1252_HIGH = {
            '\u20AC', '\u0081', '\u201A', '\u0192', '\u201E', '\u2026', '\u2020', '\u2021', '\u02C6', '\u2030', '\u0160', '\u2039', '\u0152', '\u008D', '\u017D', '\u008F',
            '\u0090', '\u2018', '\u2019', '\u201C', '\u201D', '\u2022', '\u2013', '\u2014', '\u02DC', '\u2122', '\u0161', '\u203A', '\u0153', '\u009D', '\u017E', '\u0178'};

    static String cp1252(byte[] raw) {
        char[] c = new char[raw.length];
        for (int i = 0; i < raw.length; i++) {
            int b = raw[i] & 0xFF;
            c[i] = (b >= 0x80 && b < 0xA0) ? CP1252_HIGH[b - 0x80] : (char) b;
        }
        return new String(c);
    }

    // ------------------------------------------------------------------ cleaning

    /** The Unicode White_Space characters, for use inside [...] in a pattern (same on desktop Java and Android). */
    static final String WS = "\\t\\n\\u000b\\f\\r \\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000";
    static final Pattern SPACES = Pattern.compile("[" + WS + "]+");
    static final Pattern PARAGRAPH = Pattern.compile("\n[" + WS + "]*\n");

    static final Pattern BROKEN = Pattern.compile("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f-\\x9f\\ufffd\\ufeff\\u200b\\u200e\\u200f\\u2028\\u2029]");
    static final Pattern MOJIBAKE = Pattern.compile("(\u00e2\u20ac|\u00c3[\\x80-\\xbf]|\u00c3\u00a9|\u00c3\u00a8|\u00c2 )");

    private static int count(Pattern p, String s) {
        Matcher m = p.matcher(s);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    /** Repairs the common 'UTF-8 read as Windows-1252' damage, like â€™ for ’. */
    public static String fixMojibake(String text) {
        if (!MOJIBAKE.matcher(text).find()) return text;
        byte[] raw = new byte[text.length()];
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            int b = -1;
            if (ch < 0x80 || (ch >= 0xA0 && ch < 0x100)) b = ch;
            else if (ch >= 0x80 && ch < 0xA0) b = ch;                 // bytes like 0x9D with no Windows-1252 character
            else for (int k = 0; k < 32; k++) if (CP1252_HIGH[k] == ch) { b = 0x80 + k; break; }
            if (b < 0) return text;                                    // real non-Western text: leave it alone
            raw[i] = (byte) b;
        }
        String fixed;
        try {
            fixed = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            return text;
        }
        return count(MOJIBAKE, fixed) < count(MOJIBAKE, text) ? fixed : text;
    }

    /** Normalizes Unicode, removes broken characters and special tokens, tidies spaces. */
    public static String clean(String text) {
        text = dropLoneSurrogates(text);
        text = fixMojibake(text);
        text = Normalizer.normalize(text, Normalizer.Form.NFKC);
        text = text.replace("\r\n", "\n").replace("\r", "\n").replace("\t", " ");
        text = BROKEN.matcher(text).replaceAll("");
        for (String t : Tokenizer.SPECIAL) text = text.replace(t, "");
        text = text.replaceAll("[ \u00a0]+\n", "\n");
        text = text.replaceAll("[ \u00a0]{2,}", " ");
        text = text.replaceAll("\n{3,}", "\n\n");
        return strip(text);
    }

    /** Removes whitespace at both ends (Unicode whitespace, like Python's str.strip). */
    public static String strip(String s) {
        int a = 0, b = s.length();
        while (a < b && Character.isWhitespace(s.charAt(a))) a++;
        while (b > a && Character.isWhitespace(s.charAt(b - 1))) b--;
        return s.substring(a, b);
    }

    private static String dropLoneSurrogates(String s) {
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean bad = false;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                    if (b != null) b.append(c).append(s.charAt(i + 1));
                    i++;
                    continue;
                }
                bad = true;
            } else if (Character.isLowSurrogate(c)) bad = true;
            if (bad && b == null) { b = new StringBuilder(s.length()); b.append(s, 0, i); }
            if (!bad && b != null) b.append(c);
        }
        return b == null ? s : b.toString();
    }

    public static int words(String text) {
        int n = 0;
        boolean in = false;
        for (int i = 0; i < text.length(); i++) {
            boolean ws = Character.isWhitespace(text.charAt(i));
            if (!ws && !in) n++;
            in = !ws;
        }
        return n;
    }

    public static boolean nearlyEmpty(String text) {
        return text.length() < MIN_DOC_CHARS || words(text) < MIN_DOC_WORDS;
    }

    /** First 16 bytes of SHA-256 of the UTF-8 text, as a hex string. */
    public static String hash(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 16; i++) b.append(String.format("%02x", d[i] & 0xFF));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ cutting into documents

    /** Cuts a long text into pieces of at most maxWords words, at paragraph (then line) borders. */
    public static List<String> split(String text, int maxWords) {
        List<String> pieces = new ArrayList<>();
        for (String para : PARAGRAPH.split(text)) {
            if (words(para) > maxWords) { for (String line : para.split("\n")) pieces.add(line); }
            else pieces.add(para);
        }
        List<String> docs = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int count = 0;
        for (String piece : pieces) {
            int w = words(piece);
            if (w == 0) continue;
            if (w > maxWords) {
                String[] ws = SPACES.split(strip(piece));
                for (int i = 0; i < ws.length; i += maxWords) {
                    if (!current.isEmpty()) { docs.add(String.join("\n\n", current)); current.clear(); count = 0; }
                    docs.add(String.join(" ", java.util.Arrays.copyOfRange(ws, i, Math.min(ws.length, i + maxWords))));
                }
                continue;
            }
            if (count + w > maxWords && !current.isEmpty()) {
                docs.add(String.join("\n\n", current));
                current.clear();
                count = 0;
            }
            current.add(piece.replaceAll("^\n+|\n+$", ""));
            count += w;
        }
        if (!current.isEmpty()) docs.add(String.join("\n\n", current));
        return docs;
    }

    /** Texts from a .jsonl file: the "text" field (or "content"/"body"), else all strings. Returns {texts, badLines}. */
    @SuppressWarnings("unchecked")
    public static Object[] jsonlTexts(String text) {
        List<String> out = new ArrayList<>();
        int bad = 0;
        for (String line : text.split("\n")) {
            line = strip(line);
            if (line.isEmpty()) continue;
            Object obj;
            try { obj = Json.parse(line); } catch (RuntimeException e) { bad++; continue; }
            if (obj instanceof String) { out.add((String) obj); continue; }
            if (!(obj instanceof Map)) { bad++; continue; }
            Map<String, Object> m = (Map<String, Object>) obj;
            String found = null;
            for (String k : new String[]{"text", "content", "body"}) if (m.get(k) instanceof String) { found = (String) m.get(k); break; }
            if (found == null) {
                List<String> strings = new ArrayList<>();
                for (Object v : m.values()) if (v instanceof String) strings.add((String) v);
                if (!strings.isEmpty()) found = String.join("\n", strings);
            }
            if (found == null) bad++; else out.add(found);
        }
        return new Object[]{out, bad};
    }

    /** Documents (before cleaning) from one of your files, by its name. */
    @SuppressWarnings("unchecked")
    public static List<String> documentsFromFile(String fileName, byte[] raw) {
        String text = decode(raw)[0];
        if (fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".jsonl")) {
            List<String> docs = new ArrayList<>();
            for (String t : (List<String>) jsonlTexts(text)[0]) {
                if (words(t) > MAX_DOC_WORDS) docs.addAll(split(t, MAX_DOC_WORDS)); else docs.add(t);
            }
            return docs;
        }
        return split(text, MAX_DOC_WORDS);
    }
}
