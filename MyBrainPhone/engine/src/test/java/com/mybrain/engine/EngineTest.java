package com.mybrain.engine;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** The phone engine's version of the PC tests (numbers match the PC test list). */
public class EngineTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void clearHooks() {
        Trainer.afterStepForTests = null;
        Trainer.beforeStepForTests = null;
    }

    static Config smallCfg(int vocab) { return new Config(32, 2, 4, vocab, 16, 10000.0, 1e-5); }

    static Model model(int vocab, long seed) {
        Model m = new Model(smallCfg(vocab));
        m.initRandom(seed);
        return m;
    }

    static int[] randomTokens(int n, int vocab, long seed) {
        Random r = new Random(seed);
        int[] t = new int[n];
        for (int i = 0; i < n; i++) t[i] = r.nextInt(vocab);
        return t;
    }

    // 1. Changing a future token does not change earlier outputs.
    @Test
    public void futureTokensDoNotChangeEarlierOutputs() {
        Model m = model(50, 1);
        int[] a = randomTokens(16, 50, 2), b = a.clone();
        b[10] = (b[10] + 7) % 50;
        float[] la = m.logits(a), lb = m.logits(b);
        for (int i = 0; i < 10 * 50; i++) assertEquals(la[i], lb[i], 0f);
        boolean changed = false;
        for (int i = 10 * 50; i < la.length; i++) changed |= la[i] != lb[i];
        assertTrue("the changed token must change its own output", changed);
    }

    // 2. Generation with and without the KV cache gives the same tokens at temperature 0.
    @Test
    public void kvCacheMatchesFullRecomputation() {
        Model m = model(50, 3);
        List<Integer> prompt = Arrays.asList(5, 9, 13);
        final List<Integer> cached = new ArrayList<>();
        new Generator(m, 1).generate(prompt, 12, 0, 1, 1.0, null, t -> { cached.add(t); return true; });
        List<Integer> seq = new ArrayList<>(prompt);
        List<Integer> full = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            int[] in = new int[seq.size()];
            for (int i = 0; i < in.length; i++) in[i] = seq.get(i);
            float[] lg = m.logits(in);
            int best = 0, off = (in.length - 1) * 50;
            for (int v = 1; v < 50; v++) if (lg[off + v] > lg[off + best]) best = v;
            full.add(best);
            seq.add(best);
        }
        assertEquals(full, cached);
    }

    // 3. A tiny model memorizes one batch.
    @Test
    public void memorizesOneBatch() {
        Model m = model(50, 4);
        int B = 4, T = 16;
        int[] x = randomTokens(B * T, 50, 5), y = randomTokens(B * T, 50, 6);
        double loss = 99;
        for (int s = 1; s <= 400 && loss > 0.05; s++) {
            m.zeroGrads();
            loss = m.lossAndGrad(x, y, B, T, 1f);
            m.clipGrads(1.0);
            m.adamw(3e-3, 0.0, 0.9, 0.95, 1e-8, s);
        }
        assertTrue("loss " + loss, loss < 0.1);
    }

    /** Own text of about 120k words: many different short stories, no download needed. */
    static File writeText(File dir) throws IOException { return writeText(dir, 1300); }

    static File writeText(File dir, int docs) throws IOException {
        dir.mkdirs();
        String[] names = {"Tom", "Mia", "Sam", "Lily", "Ben", "Zoe", "Max", "Ava"};
        String[] things = {"ball", "cat", "tree", "boat", "kite", "cake", "dog", "star", "hat", "box"};
        String[] verbs = {"liked", "found", "saw", "lost", "made", "wanted", "painted", "hid"};
        String[] moods = {"happy", "sad", "brave", "tired", "kind", "funny"};
        Random r = new Random(11);
        File f = new File(dir, "stories.txt");
        StringBuilder b = new StringBuilder();
        for (int d = 0; d < docs; d++) {
            for (int s = 0; s < 12; s++) {
                b.append(names[r.nextInt(names.length)]).append(' ').append(verbs[r.nextInt(verbs.length)])
                        .append(" a ").append(moods[r.nextInt(moods.length)]).append(' ').append(things[r.nextInt(things.length)])
                        .append(" near the ").append(things[r.nextInt(things.length)]).append(". ");
            }
            b.append("\n\n");
        }
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(b.toString().getBytes(StandardCharsets.UTF_8)); }
        return f;
    }

    static TrainJob job(Library lib, Controls c, File text, List<String> lines) {
        TrainJob j = new TrainJob(lib, c, lines::add);
        j.datasetUrl = "http://127.0.0.1:9/none";      // never used: own text is enough
        j.datasetApi = "http://127.0.0.1:9/none";
        j.ownFiles = Collections.singletonList(new TextStage.OwnFile() {
            public String name() { return text.getName(); }
            public byte[] read() throws IOException { return Files2.read(text); }
        });
        return j;
    }

    static List<String> losses(Library lib, String name, long from, long to) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files2.readText(new File(lib.runDir(name), "log.csv")).split("\n")) {
            String[] p = line.split(",");
            if (p.length < 5 || p[0].equals("step") || p[4].isEmpty()) continue;
            long s = Long.parseLong(p[0]);
            if (s >= from && s <= to) out.add(s + ":" + p[4]);
        }
        return out;
    }

    static long savedStep(Library lib, String name) {
        Map<String, Object> h = Checkpoint.header(new Checkpoint(new File(lib.runDir(name), "checkpoints")).latest());
        assertNotNull("a checkpoint must exist", h);
        return Json.toLong(((Map<?, ?>) h.get("state")).get("step"));
    }

    static TrainJob.Options opts(String name, boolean fresh) {
        TrainJob.Options o = new TrainJob.Options();
        o.size = "tiny";
        o.words = 100_000;
        o.name = name;
        o.startNew = fresh;
        return o;
    }

    // 4 and 9. Stop at step N and resume: the next losses match an uninterrupted run. A second stop
    // within 2 seconds is a fast stop that skips the export.
    @Test
    public void stopAndResumeMatchesUninterruptedRun() throws IOException {
        File text = writeText(tmp.newFolder("text"));
        // Uninterrupted: 12 steps.
        Library a = new Library(tmp.newFolder("a"));
        Controls ca = new Controls();
        Trainer.afterStepForTests = s -> { if (s == 12) ca.requestStop(); };
        List<String> la = new ArrayList<>();
        job(a, ca, text, la).run(opts("run", true));
        assertEquals(12, savedStep(a, "run"));
        assertTrue("a normal stop makes the brain file", a.zipFile("run").exists());

        // Interrupted at 6 with a fast stop (two stops), then continued to 12.
        Library b = new Library(tmp.newFolder("b"));
        Controls cb = new Controls();
        Trainer.afterStepForTests = s -> { if (s == 6) { cb.requestStop(); cb.requestStop(); } };
        List<String> lb = new ArrayList<>();
        job(b, cb, text, lb).run(opts("run", true));
        assertTrue(cb.fastStop);
        assertFalse("a fast stop skips the brain file", b.zipFile("run").exists());
        assertEquals(Boolean.TRUE, b.runInfo("run").get("export_pending"));
        assertEquals("it stopped right after the step", 6, savedStep(b, "run"));
        Controls cb2 = new Controls();
        Trainer.afterStepForTests = s -> { if (s == 12) cb2.requestStop(); };
        job(b, cb2, text, lb).run(opts("run", false));
        assertEquals(losses(a, "run", 7, 12), losses(b, "run", 7, 12));
        assertEquals(6, losses(b, "run", 7, 12).size());
    }

    // 5. Export and load at 8 and 4 bit, with the error within the expected limit.
    @Test
    public void exportAndLoadAt8And4Bit() throws IOException {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 200; i++) texts.add("story number " + i + " about a small fox and a big bear in the green wood.");
        Tokenizer tok = Tokenizer.train(texts, 300, null, () -> false);
        Model m = new Model(smallCfg(tok.vocabSize()));
        m.initRandom(9);
        int[] in = randomTokens(16, tok.vocabSize(), 10);
        float[] ref = m.logits(in);
        for (int bits : new int[]{8, 4}) {
            File f = new File(tmp.getRoot(), "b" + bits + ".brain.zip");
            BrainZip.write(f, m, tok.toJson(), new LinkedHashMap<String, Object>(), bits);
            BrainZip.Loaded l = BrainZip.read(f);
            assertEquals(bits, l.bits);
            float[] got = l.model.logits(in);
            double err = 0, mag = 0;
            for (int i = 0; i < ref.length; i++) { err = Math.max(err, Math.abs(ref[i] - got[i])); mag = Math.max(mag, Math.abs(ref[i])); }
            double limit = bits == 8 ? 0.02 : 0.15;
            assertTrue(bits + " bit relative error " + err / mag, err / mag < limit);
            assertEquals(tok.toJson(), l.tokenizerJson);
        }
    }

    // 6. A changed byte in a zip is detected. A zip with ../ in a file name is rejected.
    @Test
    public void damagedAndTrickZipsAreRejected() throws IOException {
        List<String> texts = Collections.nCopies(50, "a small test text with some words in it.");
        Tokenizer tok = Tokenizer.train(texts, 280, null, () -> false);
        Model m = new Model(smallCfg(tok.vocabSize()));
        m.initRandom(1);
        File f = new File(tmp.getRoot(), "x.brain.zip");
        BrainZip.write(f, m, tok.toJson(), new LinkedHashMap<String, Object>(), 8);
        byte[] raw = Files2.read(f);
        // Flip a byte inside the stored weights (the zip still opens; the checksum must catch it).
        File g = new File(tmp.getRoot(), "y.brain.zip");
        int at = raw.length / 3;
        raw[at] ^= 0x55;
        try (FileOutputStream o = new FileOutputStream(g)) { o.write(raw); }
        try {
            BrainZip.read(g);
            fail("a changed byte must be detected");
        } catch (UserError expected) {
            // fine
        }
        File h = new File(tmp.getRoot(), "z.brain.zip");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(h))) {
            z.putNextEntry(new ZipEntry("../evil.txt"));
            z.write("x".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        try {
            BrainZip.read(h);
            fail("../ must be rejected");
        } catch (UserError expected) {
            assertTrue(expected.getMessage(), expected.getMessage().toLowerCase(Locale.ROOT).contains("name"));
        }
    }

    // 7. A process killed during a save still leaves a loadable checkpoint.
    @Test
    public void damagedLatestCheckpointFallsBackToPrevious() throws IOException {
        Model m = model(50, 2);
        Checkpoint c = new Checkpoint(tmp.newFolder("ck"));
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("config", m.cfg.toMap());
        h.put("state", Collections.singletonMap("step", 1));
        c.saveFull(m, h);
        float first = m.params.get(0).w[0];
        m.params.get(0).w[0] += 1f;
        h.put("state", Collections.singletonMap("step", 2));
        c.saveFull(m, h);
        // The kill: latest is cut off in the middle and a half-written temporary file is left behind.
        try (RandomAccessFile r = new RandomAccessFile(c.latest(), "rw")) { r.setLength(r.length() / 2); }
        try (FileOutputStream o = new FileOutputStream(new File(c.latest().getPath() + ".tmp"))) { o.write(new byte[100]); }
        Model fresh = model(50, 99);
        List<String> said = new ArrayList<>();
        Map<String, Object> got = c.loadNewest(fresh, true, said::add);
        assertNotNull(got);
        assertEquals(1, Json.toInt(((Map<?, ?>) got.get("state")).get("step")));
        assertEquals(first, fresh.params.get(0).w[0], 0f);
        assertFalse(said.isEmpty());
    }

    // 8. Reading numbers: 50m, 1.5b, plain numbers, typos, empty input.
    @Test
    public void readsCounts() {
        assertEquals(50_000_000L, Fmt.parseCount("50m"));
        assertEquals(50_000_000L, Fmt.parseCount("50M"));
        assertEquals(50_000_000L, Fmt.parseCount(" 50000000 "));
        assertEquals(1_500_000_000L, Fmt.parseCount("1.5b"));
        assertEquals(500_000L, Fmt.parseCount("500k"));
        for (String bad : new String[]{"", "  ", "fifty", "5mm", "m"}) {
            try {
                Fmt.parseCount(bad);
                fail("should reject \"" + bad + "\"");
            } catch (UserError expected) {
                assertFalse(expected.getMessage().isEmpty());
            }
        }
    }

    // 10. Out of memory is simulated: the batch is halved and training continues.
    @Test
    public void outOfMemoryHalvesTheBatch() throws IOException {
        File text = writeText(tmp.newFolder("text"), 3500);    // enough text for 2 rows per step
        Library a = new Library(tmp.newFolder("oom"));
        Controls c = new Controls();
        final int[] calls = {0};
        final boolean[] training = {false};
        Trainer.afterStepForTests = s -> { training[0] = true; if (s == 4) c.requestStop(); };
        Trainer.beforeStepForTests = () -> { if (training[0] && ++calls[0] == 2) throw new OutOfMemoryError("simulated"); };
        List<String> lines = new ArrayList<>();
        job(a, c, text, lines).run(opts("oom", true));
        boolean halved = false;
        for (String l : lines) halved |= l.startsWith("Out of memory: batch halved");
        assertTrue(String.join("\n", lines), halved);
        assertEquals(4, losses(a, "oom", 1, 100).size());
    }

    // 11. Duplicates are removed, and no validation document is in the training set.
    @Test
    public void duplicatesRemovedAndValidationIsSeparate() throws IOException {
        File dir = tmp.newFolder("dup");
        StringBuilder b = new StringBuilder();                 // .jsonl: one document per line
        for (int i = 0; i < 300; i++) b.append("{\"text\": \"This is document number ").append(i).append(" with enough words to count as a real text here.\"}\n");
        for (int i = 0; i < 20; i++) b.append("{\"text\": \"This is document number 5 with enough words to count as a real text here.\"}\n");
        File f = new File(dir, "d.jsonl");
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(b.toString().getBytes(StandardCharsets.UTF_8)); }
        Controls c = new Controls();
        File work = tmp.newFolder("work");
        TextStage ts = new TextStage(work, c, Listener.SILENT);
        Map<String, Object> r = ts.run(1_000, Collections.singletonList(new TextStage.OwnFile() {
            public String name() { return "d.jsonl"; }
            public byte[] read() throws IOException { return Files2.read(f); }
        }));
        assertEquals(300L, Json.toLong(r.get("docs")));
        assertEquals(20L, Json.toLong(r.get("duplicates")));
        List<String> docs = new ArrayList<>();
        for (int i = 0; i < 300; i++) docs.add("doc " + i + " text");
        Set<Integer> val = TokenStage.chooseValidation(docs, 1234);
        assertEquals(3, val.size());
        assertEquals(val, TokenStage.chooseValidation(docs, 1234));
        Set<String> valText = new HashSet<>(), trainText = new HashSet<>();
        for (int i = 0; i < docs.size(); i++) (val.contains(i) ? valText : trainText).add(docs.get(i));
        valText.retainAll(trainText);
        assertTrue(valText.isEmpty());
    }

    // Android rejects regex flags such as UNICODE_CHARACTER_CLASS (the first phone run crashed on it).
    @Test
    public void patternsUseNoFlagsAndroidRejects() {
        for (java.util.regex.Pattern p : new java.util.regex.Pattern[]{Tokenizer.SPLIT, TextData.SPACES, TextData.PARAGRAPH,
                TextData.BROKEN, TextData.MOJIBAKE})
            assertEquals(p.pattern(), 0, p.flags());
        int[] ids = Tokenizer.train(Collections.nCopies(20, "a\u00a0b\u3000c  d\te"), 270, null, () -> false).encode("x\u00a0y\u3000z");
        assertTrue(ids.length > 0);
    }

    // 12. Teaching ignores the user's text in the loss.
    @Test
    public void teachIgnoresUserText() {
        List<String> texts = Collections.nCopies(30, "what is the sky? the sky is blue and big.");
        Tokenizer tok = Tokenizer.train(texts, 290, null, () -> false);
        int[][] p = Teach.encodePair(tok, "What is the sky?", "The sky is blue.", 64);
        int[] x = p[0], y = p[1];
        int answer = tok.encode("The sky is blue.").length;
        int counted = 0;
        for (int v : y) if (v != -100) counted++;
        assertEquals("only the answer and its end token count", answer + 1, counted);
        int firstCounted = -1;
        for (int i = 0; i < y.length; i++) if (y[i] != -100) { firstCounted = i; break; }
        assertEquals(Tokenizer.BRAIN, x[firstCounted]);
        assertEquals(Tokenizer.END, y[y.length - 1]);
        Teach.Pairs pairs = Teach.parse("t.txt", "User: hi\nBrain: hello\nnonsense line\nUser: bye\nBrain: see you\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(2, pairs.pairs.size());
        assertEquals(1, pairs.skipped.size());
    }
}
