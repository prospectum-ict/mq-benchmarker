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
import java.util.concurrent.atomic.LongAdder;

public final class RunTelemetryCollector {

    private static final long MAX_COORDINATED_OMISSION_BACKFILL_SAMPLES = 10_000L;

    private final String role;
    private final Recorder latencyRecorder = new Recorder(3);
    private Histogram intervalHistogram = null;
    private final Histogram stepHistogram = new Histogram(3);

    private volatile long expectedIntervalMicros = 0L;

    private final LongAdder tickSent = new LongAdder();
    private final LongAdder tickRecv = new LongAdder();
    private final LongAdder tickSentBytes = new LongAdder();
    private final LongAdder tickRecvBytes = new LongAdder();
    private final LongAdder tickErrors = new LongAdder();
    private final LongAdder tickReconnects = new LongAdder();
    private final LongAdder clockSkewSamples = new LongAdder();

    private long stepDurationMillis = 0;
    private int stepTickCount = 0;
    private long stepSentTotal = 0;
    private long stepRecvTotal = 0;
    private long stepPrimaryBytesTotal = 0;
    private long stepErrorsTotal = 0;
    private long stepReconnectsTotal = 0;
    private double stepCpuSum = 0.0;
    private long stepPhaseStartNanos = System.nanoTime();

    public RunTelemetryCollector(String role) {
        this.role = role != null ? role : "BOTH";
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
        long quantizedMicros = Math.min(Long.MAX_VALUE / 2L, transitMillis * 1_000L);
        recordLatencySample(quantizedMicros);
    }

    public long getClockSkewSampleCount() {
        return clockSkewSamples.sum();
    }

    private void recordLatencySample(long latencyMicros) {
        long expected = this.expectedIntervalMicros;
        if (expected > 0L && latencyMicros > expected) {
            long minSafeInterval = Math.max(1L, latencyMicros / MAX_COORDINATED_OMISSION_BACKFILL_SAMPLES);
            long effectiveExpected = Math.max(expected, minSafeInterval);
            latencyRecorder.recordValueWithExpectedInterval(latencyMicros, effectiveExpected);
        } else {
            latencyRecorder.recordValue(latencyMicros);
        }
    }

    public void recordError() {
        tickErrors.increment();
    }

    public void recordReconnect() {
        tickReconnects.increment();
    }

    /**
     * Resets all step accumulators on the exact transition from WARMUP to MEASURING.
     */
    public synchronized void beginStepMeasurement() {
        intervalHistogram = latencyRecorder.getIntervalHistogram(intervalHistogram);
        stepHistogram.reset();
        tickSent.reset();
        tickRecv.reset();
        tickSentBytes.reset();
        tickRecvBytes.reset();
        tickErrors.reset();
        tickReconnects.reset();

        stepDurationMillis = 0;
        stepTickCount = 0;
        stepSentTotal = 0;
        stepRecvTotal = 0;
        stepPrimaryBytesTotal = 0;
        stepErrorsTotal = 0;
        stepReconnectsTotal = 0;
        stepCpuSum = 0.0;
        stepPhaseStartNanos = System.nanoTime();
    }

    public synchronized TelemetryTick harvestTick(
            int elapsedSec,
            String phase,
            int stepIndex,
            int activeThreads,
            int activeConnections) {

        long sent = tickSent.sumThenReset();
        long recv = tickRecv.sumThenReset();
        long sBytes = tickSentBytes.sumThenReset();
        long rBytes = tickRecvBytes.sumThenReset();
        long errors = tickErrors.sumThenReset();
        long reconnects = tickReconnects.sumThenReset();

        long primaryBytes = isConsumerPrimaryRole() ? rBytes : sBytes;
        intervalHistogram = latencyRecorder.getIntervalHistogram(intervalHistogram);
        boolean hasSamples = intervalHistogram.getTotalCount() > 0;

        double cpuPct = readContainerCpuPercent();
        Runtime rt = Runtime.getRuntime();
        long heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);

        if ("MEASURING".equals(phase)) {
            stepHistogram.add(intervalHistogram);
            stepTickCount++;
            stepDurationMillis = Math.max(1L, (System.nanoTime() - stepPhaseStartNanos) / 1_000_000L);
            stepSentTotal += sent;
            stepRecvTotal += recv;
            stepPrimaryBytesTotal += primaryBytes;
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
                sent,
                recv,
                primaryBytes,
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

    public synchronized boolean hasMeasuredTraffic() {
        return stepTickCount > 0 && (stepSentTotal > 0 || stepRecvTotal > 0);
    }

    private boolean isConsumerPrimaryRole() {
        return "RECEIVER".equals(role) || "RESPONDER".equals(role);
    }

    private double resolvePrimaryRate(double avgSent, double avgRecv) {
        if (isConsumerPrimaryRole()) {
            return avgRecv;
        }
        if ("REQUESTER".equals(role) && avgRecv > 0.0) {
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
