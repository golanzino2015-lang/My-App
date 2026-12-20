package com.mybrain.engine;

import java.util.*;

/** Chat and /write with a loaded brain. Text appears piece by piece while it is made. */
public final class Talk {
    public interface TextSink { boolean accept(String text); }   // return false to stop

    public final BrainZip.Loaded brain;
    public final String name;
    private final Generator gen;
    private final List<Object[]> history = new ArrayList<>();      // {role "user"/"brain", int[] ids}
    public double temperature = 0.8, topP = 0.95, repetitionPenalty = 1.1;
    public int maxTokens = 200;
    static final Set<Integer> STOP = new HashSet<>(Arrays.asList(Tokenizer.END, Tokenizer.USER, Tokenizer.BRAIN, Tokenizer.PAD));

    public Talk(String name, BrainZip.Loaded brain) {
        this.name = name;
        this.brain = brain;
        this.gen = new Generator(brain.model, System.nanoTime());
    }

    public void apply(Settings s) {
        temperature = s.get("temperature");
        topP = s.get("top_p");
        repetitionPenalty = s.get("repetition_penalty");
        maxTokens = s.getInt("max_tokens");
    }

    public boolean taught() { return Boolean.TRUE.equals(brain.stats.get("taught")); }

    public void reset() { history.clear(); }

    /** Continues text once: the prompt starts with <|end|>, like the start of a new document. */
    public String write(String text, TextSink sink) {
        List<Integer> prompt = new ArrayList<>();
        prompt.add(Tokenizer.END);
        for (int t : brain.tokenizer.encode(TextData.clean(text))) prompt.add(t);
        return run(prompt, sink, Collections.singleton(Tokenizer.END));
    }

    /** One chat turn: <|user|> question <|end|> <|brain|> ... answer ... <|end|>. */
    public String chat(String text, TextSink sink) {
        int[] ids = brain.tokenizer.encode(TextData.clean(text));
        history.add(new Object[]{"user", ids});
        int ctx = brain.model.cfg.context, room = Math.max(1, Math.min(maxTokens, ctx / 2));
        List<Integer> prompt = build();
        while (prompt.size() > ctx - room && history.size() > 1) {   // drop the oldest messages
            history.remove(0);
            prompt = build();
        }
        if (prompt.size() > ctx - room) prompt = new ArrayList<>(prompt.subList(prompt.size() - (ctx - room), prompt.size()));
        String answer = run(prompt, sink, STOP);
        history.add(new Object[]{"brain", brain.tokenizer.encode(answer)});
        return answer;
    }

    private List<Integer> build() {
        List<Integer> out = new ArrayList<>();
        for (Object[] m : history) {
            out.add("user".equals(m[0]) ? Tokenizer.USER : Tokenizer.BRAIN);
            for (int t : (int[]) m[1]) out.add(t);
            out.add(Tokenizer.END);
        }
        out.add(Tokenizer.BRAIN);
        return out;
    }

    private String run(List<Integer> prompt, TextSink sink, Set<Integer> stop) {
        Tokenizer.StreamDecoder dec = brain.tokenizer.streamDecoder();
        StringBuilder all = new StringBuilder();
        final boolean[] stopped = {false};
        gen.generate(prompt, maxTokens, temperature, topP, repetitionPenalty, stop, tok -> {
            String piece = dec.add(tok);
            if (!piece.isEmpty()) {
                all.append(piece);
                if (sink != null && !sink.accept(piece)) { stopped[0] = true; return false; }
            }
            return true;
        });
        if (!stopped[0]) {
            String rest = dec.flush().replace("\ufffd", "");
            if (!rest.isEmpty()) { all.append(rest); if (sink != null) sink.accept(rest); }
        }
        return all.toString();
    }

    /** A short sample for the training screen (no streaming). */
    public static String sample(Model m, Tokenizer tok, String start, int tokens) {
        Generator g = new Generator(m, 12345);
        List<Integer> prompt = new ArrayList<>();
        prompt.add(Tokenizer.END);
        for (int t : tok.encode(start)) prompt.add(t);
        IntList out = new IntList(tokens);
        g.generate(prompt, tokens, 0.8, 0.95, 1.1, Collections.singleton(Tokenizer.END), t -> { out.add(t); return true; });
        String s = start + tok.decode(out.toArray());
        return s.replace('\n', ' ').replace("\ufffd", "").trim() + " ...";
    }
}
