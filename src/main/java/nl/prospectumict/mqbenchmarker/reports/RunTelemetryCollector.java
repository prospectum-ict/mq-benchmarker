/*
 * Copyright 2026 Prospectum ICT B.V.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nl.prospectumict.mqbenchmarker.reports;

import com.sun.management.OperatingSystemMXBean;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunReport.TelemetryTick;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

public final class RunTelemetryCollector {

    public record StepRateSnapshot(int stepIndex, int threads, double sentPerSec, double recvPerSec) {}

    private static final long MAX_COORDINATED_OMISSION_BACKFILL_SAMPLES = 10_000L;
    private static final long MAX_RECORDABLE_LATENCY_MICROS = Long.MAX_VALUE / 2L;
    private static final long MAX_SAFE_TRANSIT_MILLIS = MAX_RECORDABLE_LATENCY_MICROS / 1_000L;
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final String role;
    private final Recorder latencyRecorder = new Recorder(3);
    private Histogram intervalHistogram = null;
    private final Histogram stepHistogram = new Histogram(3);
    private final List<StepRateSnapshot> stepRateSnapshots = new ArrayList<>();

    private volatile long expectedIntervalMicros = 0L;

    private final LongAdder tickSent = new LongAdder();
    private final LongAdder tickRecv = new LongAdder();
    private final LongAdder tickSentBytes = new LongAdder();
    private final LongAdder tickRecvBytes = new LongAdder();
    private final LongAdder tickErrors = new LongAdder();
    private final LongAdder tickReconnects = new LongAdder();
    private final LongAdder clockSkewSamples = new LongAdder();

    private long stepDurationMillis = 0L;
    private int stepTickCount = 0;
    private long stepSentTotal = 0L;
    private long stepRecvTotal = 0L;
    private long stepPrimaryBytesTotal = 0L;
    private long stepErrorsTotal = 0L;
    private long stepReconnectsTotal = 0L;
    private double stepCpuSum = 0.0;
    private long stepPhaseStartNanos;
    private long lastTickNanos;

    public RunTelemetryCollector(String role) {
        this.role = role != null ? role : "BOTH";
        long now = System.nanoTime();
        this.stepPhaseStartNanos = now;
        this.lastTickNanos = now;
    }

    /**
     * Configures the expected inter-message interval per producer/requester worker in microseconds
     * for HdrHistogram Coordinated Omission correction ({@code <= 0} disables open-loop correction).
     */
    public void setExpectedIntervalMicros(long expectedIntervalMicros) {
        this.expectedIntervalMicros = Math.max(0L, expectedIntervalMicros);
    }

    public long getExpectedIntervalMicros() {
        return expectedIntervalMicros;
    }

    public void recordProduced(int payloadBytes, long latencyMicros) {
        tickSent.increment();
        tickSentBytes.add(Math.max(0, payloadBytes));
        if (latencyMicros > 0L) {
            recordLatencySample(latencyMicros);
        }
    }

    public void recordConsumed(int payloadBytes, long latencyMicros) {
        tickRecv.increment();
        tickRecvBytes.add(Math.max(0, payloadBytes));
        if (latencyMicros > 0L) {
            recordLatencySample(latencyMicros);
        }
    }

    /**
     * Records a wall-clock {@code JMSTimestamp} transit measurement in whole milliseconds
     * without fabricating 1-microsecond precision for sub-millisecond arrivals or silently
     * discarding negative NTP clock-skew samples.
     */
    public void recordConsumedWallClockMillis(int payloadBytes, long transitMillis) {
        tickRecv.increment();
        tickRecvBytes.add(Math.max(0, payloadBytes));
        if (transitMillis < 0L) {
            clockSkewSamples.increment();
            latencyRecorder.recordValue(0L);
            return;
        }
        long quantizedMicros = (transitMillis >= MAX_SAFE_TRANSIT_MILLIS)
                ? MAX_RECORDABLE_LATENCY_MICROS
                : transitMillis * 1_000L;
        recordLatencySample(quantizedMicros);
    }

    public long getClockSkewSampleCount() {
        return clockSkewSamples.sum();
    }

    private void recordLatencySample(long latencyMicros) {
        long safeMicros = Math.clamp(latencyMicros, 0L, MAX_RECORDABLE_LATENCY_MICROS);
        long expected = this.expectedIntervalMicros;
        if (expected > 0L && safeMicros > expected) {
            long minSafeInterval = Math.max(1L, safeMicros / MAX_COORDINATED_OMISSION_BACKFILL_SAMPLES);
            long effectiveExpected = Math.max(expected, minSafeInterval);
            latencyRecorder.recordValueWithExpectedInterval(safeMicros, effectiveExpected);
        } else {
            latencyRecorder.recordValue(safeMicros);
        }
    }

    public void recordError() {
        tickErrors.increment();
    }

    public void recordReconnect() {
        tickReconnects.increment();
    }

    /**
     * Discards traffic, errors, and latency samples accumulated during connection or thread
     * scaling transitions and anchors the monotonic clock for the first warmup tick.
     */
    public synchronized void beginStepWarmup() {
        resetTickWindow(System.nanoTime());
    }

    /**
     * Resets all step accumulators on the exact transition from WARMUP to MEASURING.
     */
    public synchronized void beginStepMeasurement() {
        long nowNanos = System.nanoTime();
        resetTickWindow(nowNanos);
        stepHistogram.reset();

        stepDurationMillis = 0L;
        stepTickCount = 0;
        stepSentTotal = 0L;
        stepRecvTotal = 0L;
        stepPrimaryBytesTotal = 0L;
        stepErrorsTotal = 0L;
        stepReconnectsTotal = 0L;
        stepCpuSum = 0.0;
        stepPhaseStartNanos = nowNanos;
    }

    private void resetTickWindow(long anchorNanos) {
        intervalHistogram = latencyRecorder.getIntervalHistogram(intervalHistogram);
        tickSent.reset();
        tickRecv.reset();
        tickSentBytes.reset();
        tickRecvBytes.reset();
        tickErrors.reset();
        tickReconnects.reset();
        lastTickNanos = anchorNanos;
    }

    public synchronized TelemetryTick harvestTick(
            int elapsedSec,
            String phase,
            int stepIndex,
            int activeThreads,
            int activeConnections) {

        long nowNanos = System.nanoTime();
        long tickElapsedNanos = Math.max(1L, nowNanos - lastTickNanos);
        lastTickNanos = nowNanos;
        double rateWindowSec = Math.max(1.0, tickElapsedNanos / NANOS_PER_SECOND);

        long rawSent = tickSent.sumThenReset();
        long rawRecv = tickRecv.sumThenReset();
        long rawSentBytes = tickSentBytes.sumThenReset();
        long rawRecvBytes = tickRecvBytes.sumThenReset();
        long errors = tickErrors.sumThenReset();
        long reconnects = tickReconnects.sumThenReset();

        long rawPrimaryBytes = resolvePrimaryBytes(rawSentBytes, rawRecvBytes, rawRecv);
        long sentPerSec = Math.round(rawSent / rateWindowSec);
        long recvPerSec = Math.round(rawRecv / rateWindowSec);
        long bytesPerSec = Math.round(rawPrimaryBytes / rateWindowSec);

        intervalHistogram = latencyRecorder.getIntervalHistogram(intervalHistogram);
        boolean hasSamples = intervalHistogram.getTotalCount() > 0;

        double cpuPct = readContainerCpuPercent();
        Runtime rt = Runtime.getRuntime();
        long heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);

        if ("MEASURING".equals(phase)) {
            stepHistogram.add(intervalHistogram);
            stepTickCount++;
            stepDurationMillis = Math.max(1L, (nowNanos - stepPhaseStartNanos) / 1_000_000L);
            stepSentTotal += rawSent;
            stepRecvTotal += rawRecv;
            stepPrimaryBytesTotal += rawPrimaryBytes;
            stepErrorsTotal += errors;
            stepReconnectsTotal += reconnects;
            stepCpuSum += cpuPct;
        }

        return new TelemetryTick(
                elapsedSec,
                phase,
                stepIndex,
                activeThreads,
                activeConnections,
                sentPerSec,
                recvPerSec,
                bytesPerSec,
                hasSamples ? intervalHistogram.getValueAtPercentile(50.0) : 0.0,
                hasSamples ? intervalHistogram.getValueAtPercentile(95.0) : 0.0,
                hasSamples ? intervalHistogram.getValueAtPercentile(99.0) : 0.0,
                hasSamples ? intervalHistogram.getValueAtPercentile(99.9) : 0.0,
                errors,
                reconnects,
                cpuPct,
                heapMb
        );
    }

    public synchronized SweepStepSummary summarizeStep(int stepIndex, int threads, int connections) {
        double exactSec = Math.max(0.1, stepDurationMillis / 1000.0);
        double avgSent = round1(stepSentTotal / exactSec);
        double avgRecv = round1(stepRecvTotal / exactSec);
        double primaryRate = resolvePrimaryRate(avgSent, avgRecv);
        double avgCpu = stepTickCount > 0 ? round1(stepCpuSum / stepTickCount) : 0.0;
        boolean hasSamples = stepHistogram.getTotalCount() > 0;

        stepRateSnapshots.add(new StepRateSnapshot(stepIndex, threads, avgSent, avgRecv));

        return new SweepStepSummary(
                stepIndex,
                threads,
                connections,
                Math.max(1, (int) Math.round(exactSec)),
                primaryRate,
                avgSent,
                avgRecv,
                round2((stepPrimaryBytesTotal / exactSec) / (1024.0 * 1024.0)),
                hasSamples ? stepHistogram.getValueAtPercentile(50.0) : 0.0,
                hasSamples ? stepHistogram.getValueAtPercentile(95.0) : 0.0,
                hasSamples ? stepHistogram.getValueAtPercentile(99.0) : 0.0,
                hasSamples ? stepHistogram.getValueAtPercentile(99.9) : 0.0,
                hasSamples ? stepHistogram.getMaxValue() : 0.0,
                stepErrorsTotal,
                stepReconnectsTotal,
                avgCpu,
                avgCpu >= 80.0
        );
    }

    public synchronized List<StepRateSnapshot> getStepRateSnapshots() {
        return List.copyOf(stepRateSnapshots);
    }

    public synchronized long getStepPrimaryBytesTotal() {
        return stepPrimaryBytesTotal;
    }

    public synchronized boolean hasMeasuredTraffic() {
        return stepTickCount > 0 && (stepSentTotal > 0L || stepRecvTotal > 0L);
    }

    private boolean isConsumerPrimaryRole() {
        return "RECEIVER".equals(role) || "RESPONDER".equals(role);
    }

    private boolean isReplyDrivenRole() {
        return "REQUESTER".equals(role) || "ROUNDTRIP".equals(role);
    }

    private long resolvePrimaryBytes(long rawSentBytes, long rawRecvBytes, long rawRecv) {
        if (isConsumerPrimaryRole()) {
            return rawRecvBytes;
        }
        if (isReplyDrivenRole()) {
            return rawRecv > 0L ? rawSentBytes : 0L;
        }
        return rawSentBytes;
    }

    private double resolvePrimaryRate(double avgSent, double avgRecv) {
        if (isConsumerPrimaryRole() || isReplyDrivenRole()) {
            return avgRecv;
        }
        return avgSent;
    }

    private static double readContainerCpuPercent() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean osBean) {
            double load = osBean.getProcessCpuLoad();
            return load >= 0.0 ? round1(load * 100.0) : 0.0;
        }
        return 0.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
