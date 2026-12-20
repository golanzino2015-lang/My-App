package com.mybrain.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/** The shape of a brain. Same fields and meaning as ModelConfig in the PC version. */
public final class Config {
    public final int dim, nLayers, nHeads, vocabSize, context;
    public final double ropeBase, normEps;

    public Config(int dim, int nLayers, int nHeads, int vocabSize, int context, double ropeBase, double normEps) {
        if (dim <= 0 || nLayers <= 0 || nHeads <= 0 || vocabSize <= 4 || context <= 1 || dim % nHeads != 0
                || (dim / nHeads) % 2 != 0 || vocabSize > 65535) {
            throw new UserError("The brain settings are not valid (width, layers, heads, vocabulary or context).");
        }
        this.dim = dim; this.nLayers = nLayers; this.nHeads = nHeads;
        this.vocabSize = vocabSize; this.context = context;
        this.ropeBase = ropeBase; this.normEps = normEps;
    }

    public static final String[] SIZES = {"tiny", "small", "medium"};

    public static Config forSize(String size) {
        switch (size) {
            case "tiny": return new Config(128, 4, 4, 4096, 256, 10000.0, 1e-5);
            case "small": return new Config(320, 6, 5, 8192, 512, 10000.0, 1e-5);
            case "medium": return new Config(512, 8, 8, 16384, 512, 10000.0, 1e-5);
            default: throw new UserError("Unknown brain size '" + size + "'; use tiny, small or medium.");
        }
    }

    public int headDim() { return dim / nHeads; }

    /** About 8/3 of the width, rounded up to a multiple of 64. */
    public int ffnHidden() {
        int hidden = (8 * dim + 2) / 3;
        return ((hidden + 63) / 64) * 64;
    }

    /** Exact parameter count (the output layer shares the embedding). */
    public long parameters() {
        long c = dim, f = ffnHidden();
        long perLayer = 4 * c * c + 3 * c * f + 2 * c;
        return (long) vocabSize * c + nLayers * perLayer + c;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dim", dim); m.put("n_layers", nLayers); m.put("n_heads", nHeads);
        m.put("vocab_size", vocabSize); m.put("context", context); m.put("dropout", 0.0);
        m.put("rope_base", ropeBase); m.put("norm_eps", normEps);
        return m;
    }

    public static Config fromMap(Map<String, Object> m) {
        try {
            return new Config(Json.toInt(m.get("dim")), Json.toInt(m.get("n_layers")), Json.toInt(m.get("n_heads")),
                    Json.toInt(m.get("vocab_size")), Json.toInt(m.get("context")),
                    m.containsKey("rope_base") ? Json.toDouble(m.get("rope_base")) : 10000.0,
                    m.containsKey("norm_eps") ? Json.toDouble(m.get("norm_eps")) : 1e-5);
        } catch (RuntimeException e) {
            if (e instanceof UserError) throw e;
            throw new UserError("The brain's config.json is damaged.");
        }
    }

    /** The size name for this config, or "custom". */
    public String sizeName() {
        for (String s : SIZES) {
            Config c = forSize(s);
            if (c.dim == dim && c.nLayers == nLayers && c.nHeads == nHeads && c.vocabSize == vocabSize && c.context == context) return s;
        }
        return "custom";
    }
}
