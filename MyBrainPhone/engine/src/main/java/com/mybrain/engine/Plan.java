package com.mybrain.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/** How a brain is trained: batch, steps, learning rate. Saved in every checkpoint. */
public final class Plan {
    public int microBatch, accum, seqLen, maxPasses, patience = 5;
    public long totalSteps, stepsPerPass, warmupSteps, valInterval;
    public double peakLr, minLrRatio = 0.1, gradClip = 1.0, weightDecay = 0.1;

    public long tokensPerStep() { return (long) microBatch * accum * seqLen; }

    public static double peakLr(String size) {
        switch (size) {
            case "tiny": return 1e-3;
            case "small": return 8e-4;
            case "medium": return 6e-4;
            default: return 4e-4;
        }
    }

    /** Linear warm-up, then cosine from the peak down to minLrRatio of the peak (same as the PC version). */
    public double lrFactor(long step) {
        if (warmupSteps > 0 && step < warmupSteps) return (double) (step + 1) / warmupSteps;
        if (totalSteps <= warmupSteps) return 1.0;
        double progress = Math.min(1.0, (double) (step - warmupSteps) / Math.max(1, totalSteps - warmupSteps));
        return minLrRatio + (1.0 - minLrRatio) * 0.5 * (1.0 + Math.cos(Math.PI * progress));
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("micro_batch", microBatch); m.put("accum", accum); m.put("seq_len", seqLen);
        m.put("total_steps", totalSteps); m.put("steps_per_pass", stepsPerPass); m.put("max_passes", maxPasses);
        m.put("peak_lr", peakLr); m.put("warmup_steps", warmupSteps); m.put("val_interval", valInterval);
        m.put("patience", patience); m.put("min_lr_ratio", minLrRatio); m.put("grad_clip", gradClip);
        m.put("weight_decay", weightDecay);
        return m;
    }

    public static Plan fromMap(Map<String, Object> m) {
        Plan p = new Plan();
        p.microBatch = Json.toInt(m.get("micro_batch")); p.accum = Json.toInt(m.get("accum")); p.seqLen = Json.toInt(m.get("seq_len"));
        p.totalSteps = Json.toLong(m.get("total_steps")); p.stepsPerPass = Json.toLong(m.get("steps_per_pass"));
        p.maxPasses = Json.toInt(m.get("max_passes")); p.peakLr = Json.toDouble(m.get("peak_lr"));
        p.warmupSteps = Json.toLong(m.get("warmup_steps")); p.valInterval = Json.toLong(m.get("val_interval"));
        p.patience = Json.toInt(m.get("patience")); p.minLrRatio = Json.toDouble(m.get("min_lr_ratio"));
        p.gradClip = Json.toDouble(m.get("grad_clip")); p.weightDecay = Json.toDouble(m.get("weight_decay"));
        return p;
    }
}
