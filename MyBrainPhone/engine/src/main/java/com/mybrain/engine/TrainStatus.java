package com.mybrain.engine;

/** The numbers of the live training screen. All measured or calculated from measurements. */
public final class TrainStatus {
    public String name = "", size = "", phase = "";
    public long params, step, totalSteps, wordsLearned, wordsPlanned, textWords;
    public int pass, maxPasses;
    public double runSeconds, secondsLeft = -1, tokensPerSecond, wordsPerSecond;
    public double trainLoss = Double.NaN, valLoss = Double.NaN, bestVal = Double.NaN;
    public long bestStep, lastSaveMillis;
    public String trend = "", sample = "";
    public long memoryUsed, memoryMax;
    public boolean paused;
}
