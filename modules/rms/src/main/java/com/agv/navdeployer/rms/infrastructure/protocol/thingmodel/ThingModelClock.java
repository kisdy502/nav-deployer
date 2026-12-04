package com.agv.navdeployer.rms.infrastructure.protocol.thingmodel;

import java.util.ArrayDeque;
import java.util.Deque;

public class ThingModelClock {

    private static final int MAX_SAMPLES = 64;
    private static final long WINDOW_MS = 10 * 60_000L;
    private static final long STEP_MS = 2_000L;

    private record Sample(long offset, long wallAt) {
    }

    private final Deque<Sample> samples = new ArrayDeque<>();
    private long wallMinusNano;
    private boolean stepReferenceSet;

    public synchronized void sample(long cloudTimestamp) {
        long wall = System.currentTimeMillis();
        long nano = System.nanoTime();
        // 本机时钟跳变后旧偏差样本全部失效，清空重估
        if (stepReferenceSet && Math.abs((wall - nano / 1_000_000L) - wallMinusNano) > STEP_MS) {
            samples.clear();
        }
        wallMinusNano = wall - nano / 1_000_000L;
        stepReferenceSet = true;
        samples.addLast(new Sample(wall - cloudTimestamp, wall));
        while (samples.size() > MAX_SAMPLES) {
            samples.pollFirst();
        }
    }

    public synchronized boolean expired(long cloudTimestamp, Long ttlMs) {
        if (ttlMs == null || ttlMs <= 0 || samples.isEmpty()) {
            return false;
        }
        long now = System.currentTimeMillis();
        return now - offset(now) > cloudTimestamp + ttlMs;
    }

    public synchronized boolean hasEstimate() {
        return !samples.isEmpty();
    }

    private long offset(long now) {
        Long windowMin = null;
        long latest = samples.getLast().offset;
        for (Sample sample : samples) {
            if (now - sample.wallAt <= WINDOW_MS && (windowMin == null || sample.offset < windowMin)) {
                windowMin = sample.offset;
            }
        }
        return windowMin != null ? windowMin : latest;
    }
}
