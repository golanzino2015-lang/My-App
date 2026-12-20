package com.mybrain.engine;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Stage 2: get the text. First your own files, then (if that is not enough) short simple
 * stories from a public dataset, read as a stream and stopped as soon as the target is reached.
 * Cleans the text and removes exact duplicates. Can stop and continue without repeating work.
 *
 * Output: work/docs.bin, a list of documents: [int length][UTF-8 bytes] ...
 */
public final class TextStage {
    /** One of your own files. */
    public interface OwnFile {
        String name();
        byte[] read() throws IOException;
    }

    public static final String DATASET = "roneneldan/TinyStories";
    public static final String DATASET_FILE = "TinyStories-train.txt";
    public static final String DATASET_URL = "https://huggingface.co/datasets/" + DATASET + "/resolve/main/" + DATASET_FILE;
    public static final String DATASET_API = "https://huggingface.co/api/datasets/" + DATASET;
    static final byte[] SEPARATOR = "<|endoftext|>".getBytes(StandardCharsets.UTF_8);

    private final File work, docsFile, progressFile;
    private final Controls controls;
    private final Listener say;
    public String datasetUrl = DATASET_URL, datasetApi = DATASET_API;   // replaceable for tests

    private final Set<String> hashes = new HashSet<>();
    private Map<String, Object> prog;
    private DataOutputStream out;
    private FileOutputStream fout;

    public TextStage(File work, Controls controls, Listener say) {
        this.work = work;
        this.docsFile = new File(work, "docs.bin");
        this.progressFile = new File(work, "text_progress.json");
        this.controls = controls;
        this.say = say;
    }

    public boolean done() throws IOException {
        Map<String, Object> p = Files2.readJson(progressFile);
        return p != null && Boolean.TRUE.equals(p.get("finished"));
    }

    public Map<String, Object> summary() throws IOException { return Files2.readJson(progressFile); }

    @SuppressWarnings("unchecked")
    public Map<String, Object> run(long targetWords, List<OwnFile> ownFiles) throws IOException {
        work.mkdirs();
        prog = Files2.readJson(progressFile);
        if (prog != null && Boolean.TRUE.equals(prog.get("finished"))) {
            say.line("  The text was already prepared earlier.");
            return prog;
        }
        if (prog == null) {
            prog = new LinkedHashMap<>();
            prog.put("own_done", new ArrayList<>());
            prog.put("own_words", 0L); prog.put("download_words", 0L); prog.put("download_offset", 0L);
            prog.put("docs", 0L); prog.put("words", 0L); prog.put("duplicates", 0L); prog.put("empty", 0L);
            prog.put("docs_bytes", 0L); prog.put("license", null); prog.put("sources", new ArrayList<>());
            prog.put("finished", false);
        }
        openDocs();
        try {
            // Your own files first.
            List<Object> doneNames = (List<Object>) prog.get("own_done");
            for (OwnFile f : ownFiles) {
                if (doneNames.contains(f.name())) continue;
                controls.checkStop();
                if (words() >= targetWords) break;
                byte[] raw = f.read();
                String enc = TextData.decode(raw)[1];
                long before = words();
                for (String d : TextData.documentsFromFile(f.name(), raw)) addDoc(d);
                long got = words() - before;
                prog.put("own_words", num("own_words") + got);
                doneNames.add(f.name());
                addSource("Your file " + f.name(), "yours", got, enc);
                commit();
                say.line(String.format(Locale.US, "  %s: %,d words (%s)", f.name(), got, enc));
            }
            if (words() < targetWords) download(targetWords);
            if (num("docs") < 2) throw new UserError("There is not enough text: at least 2 documents are needed; add more text files.");
            prog.put("finished", true);
            commit();
        } finally {
            closeDocs();
        }
        return prog;
    }

    private long words() { return num("words"); }

    private long num(String k) { return Json.toLong(prog.get(k)); }

    @SuppressWarnings("unchecked")
    private void addSource(String name, String license, long words, String note) {
        List<Object> sources = (List<Object>) prog.get("sources");
        for (Object o : sources) {
            Map<String, Object> s = (Map<String, Object>) o;
            if (name.equals(s.get("name"))) { s.put("words", Json.toLong(s.get("words")) + words); return; }
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", name); s.put("license", license); s.put("words", words); s.put("note", note);
        sources.add(s);
    }

    /** Cleans one document and keeps it unless it is nearly empty or an exact duplicate. */
    private void addDoc(String raw) throws IOException {
        String t = TextData.clean(raw);
        if (TextData.nearlyEmpty(t)) { prog.put("empty", num("empty") + 1); return; }
        if (!hashes.add(TextData.hash(t))) { prog.put("duplicates", num("duplicates") + 1); return; }
        byte[] b = t.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
        prog.put("docs", num("docs") + 1);
        prog.put("words", num("words") + TextData.words(t));
    }

    private void openDocs() throws IOException {
        long keep = Json.toLong(prog.get("docs_bytes"));
        if (docsFile.exists() && docsFile.length() > keep) {
            try (RandomAccessFile r = new RandomAccessFile(docsFile, "rw")) { r.setLength(keep); }   // drop unsaved tail
        }
        hashes.clear();
        if (docsFile.exists()) for (String d : readDocs(docsFile)) hashes.add(TextData.hash(d));
        fout = new FileOutputStream(docsFile, true);
        out = new DataOutputStream(new BufferedOutputStream(fout, 1 << 16));
    }

    private void closeDocs() throws IOException {
        if (out != null) { out.close(); out = null; }
    }

    private void commit() throws IOException {
        out.flush();
        fout.getFD().sync();
        prog.put("docs_bytes", docsFile.length());
        Files2.writeJson(progressFile, prog);
    }

    // ------------------------------------------------------------------ download

    private void download(long targetWords) throws IOException {
        long need = targetWords - words();
        String license;
        try {
            license = checkDataset();
        } catch (IOException e) {
            if (words() >= TextData.MIN_OFFLINE_WORDS) {
                say.line(String.format(Locale.US, "  No internet: continuing with the %,d words of your own text.", words()));
                return;
            }
            throw new UserError(String.format(Locale.US,
                    "No internet and only %,d words of your own text (at least %,d are needed); connect to the internet or add more text files.",
                    words(), TextData.MIN_OFFLINE_WORDS));
        }
        prog.put("license", license);
        say.line(String.format(Locale.US, "  Downloading about %,d more words of short simple stories from %s (license: %s), stopping at the target.",
                need, DATASET, license));
        long offset = num("download_offset");
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) URI.create(datasetUrl).toURL().openConnection();
            con.setConnectTimeout(20000);
            con.setReadTimeout(30000);
            con.setInstanceFollowRedirects(true);
            if (offset > 0) con.setRequestProperty("Range", "bytes=" + offset + "-");
            int code = con.getResponseCode();
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            if (offset > 0 && code == 200) offset = 0;    // the server ignored the range: start over in the file
            InputStream in = new BufferedInputStream(con.getInputStream(), 1 << 16);
            ByteArrayOutputStream doc = new ByteArrayOutputStream();
            int matched = 0;
            long pos = offset, lastCommit = System.currentTimeMillis();
            long before = words();
            byte[] buf = new byte[1 << 16];
            int n;
            outer:
            while ((n = in.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    pos++;
                    if (b == SEPARATOR[matched]) {
                        matched++;
                        if (matched == SEPARATOR.length) {
                            matched = 0;
                            addDoc(new String(doc.toByteArray(), StandardCharsets.UTF_8));
                            doc.reset();
                            prog.put("download_offset", pos);
                            if (words() >= targetWords) break outer;
                        }
                        continue;
                    }
                    if (matched > 0) { doc.write(SEPARATOR, 0, matched); matched = 0; if (b == SEPARATOR[0]) { matched = 1; continue; } }
                    doc.write(b);
                }
                long now = System.currentTimeMillis();
                if (now - lastCommit > 2000) {
                    prog.put("download_words", num("download_words") + (words() - before));
                    addSource("Short simple stories (" + DATASET + ")", license, words() - before, datasetUrl);
                    before = words();
                    commit();
                    lastCommit = now;
                    TrainStatus s = new TrainStatus();
                    s.phase = String.format(Locale.US, "Downloading text: %,d of %,d words", words(), targetWords);
                    say.status(s);
                }
                if (controls.stop) break;
            }
            prog.put("download_words", num("download_words") + (words() - before));
            addSource("Short simple stories (" + DATASET + ")", license, words() - before, datasetUrl);
            commit();
            controls.checkStop();
        } catch (IOException e) {
            commit();
            if (words() >= TextData.MIN_OFFLINE_WORDS) {
                say.line(String.format(Locale.US, "  The download stopped (%s); continuing with the %,d words that arrived.", e.getMessage(), words()));
                return;
            }
            throw new UserError("The download of the text failed; check your internet connection and start training again.", e);
        } finally {
            if (con != null) con.disconnect();
        }
    }

    /** Checks that the dataset exists online and reads its license. Throws IOException when offline. */
    @SuppressWarnings("unchecked")
    String checkDataset() throws IOException {
        HttpURLConnection con = (HttpURLConnection) URI.create(datasetApi).toURL().openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(20000);
        try {
            int code = con.getResponseCode();
            if (code == 404) throw new UserError("The public dataset " + DATASET + " no longer exists online; add your own text files instead.");
            if (code != 200) throw new IOException("HTTP " + code);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (InputStream in = con.getInputStream()) { copy(in, b); }
            Map<String, Object> info = Json.parseObject(new String(b.toByteArray(), StandardCharsets.UTF_8));
            Object card = info.get("cardData");
            if (card instanceof Map && ((Map<String, Object>) card).get("license") != null) {
                Object l = ((Map<String, Object>) card).get("license");
                return l instanceof List ? String.join(", ", (List<String>) l) : l.toString();
            }
            Object tags = info.get("tags");
            if (tags instanceof List) for (Object t : (List<Object>) tags) if (t instanceof String && ((String) t).startsWith("license:")) return ((String) t).substring(8);
            return "unknown";
        } catch (IllegalArgumentException e) {
            throw new IOException("bad answer from the dataset site");
        } finally {
            con.disconnect();
        }
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 14];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    // ------------------------------------------------------------------ reading back

    public static List<String> readDocs(File f) throws IOException {
        List<String> docs = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 1 << 16))) {
            while (true) {
                int len;
                try { len = in.readInt(); } catch (EOFException e) { break; }
                if (len < 0 || len > (64 << 20)) throw new IOException("damaged text file");
                byte[] b = new byte[len];
                in.readFully(b);
                docs.add(new String(b, StandardCharsets.UTF_8));
            }
        }
        return docs;
    }

    @SuppressWarnings("unchecked")
    public static String dataSourcesMarkdown(Map<String, Object> prog) {
        StringBuilder b = new StringBuilder("# Where the text came from\n\n| Source | License | Words |\n|---|---|---|\n");
        for (Object o : (List<Object>) prog.get("sources")) {
            Map<String, Object> s = (Map<String, Object>) o;
            b.append(String.format(Locale.US, "| %s | %s | %,d |\n", s.get("name"), s.get("license"), Json.toLong(s.get("words"))));
        }
        b.append(String.format(Locale.US, "\nDocuments kept: %,d. Exact duplicates removed: %,d. Nearly empty documents removed: %,d.\n",
                Json.toLong(prog.get("docs")), Json.toLong(prog.get("duplicates")), Json.toLong(prog.get("empty"))));
        return b.toString();
    }
}
