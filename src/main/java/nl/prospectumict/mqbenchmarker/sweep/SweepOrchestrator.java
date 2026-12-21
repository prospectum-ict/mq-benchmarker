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
package nl.prospectumict.mqbenchmarker.sweep;

import nl.prospectumict.mqbenchmarker.reports.RunReport;
import nl.prospectumict.mqbenchmarker.reports.RunReport.BrokerMetadata;
import nl.prospectumict.mqbenchmarker.reports.RunReport.RunHighlights;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunReport.TelemetryTick;
import nl.prospectumict.mqbenchmarker.reports.RunReport.WorkloadMetadata;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector;
import nl.prospectumict.mqbenchmarker.sweep.SweepPlan.ConnectionScaling;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class SweepOrchestrator {

    private static final DateTimeFormatter RUN_ID_TIMESTAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    public interface WorkloadStepController {
        void applyStepScaling(int stepThreads, int targetConnections);
        int currentActiveThreads();
        int currentActiveConnections();
        boolean isCountTargetReached();
        void onStepTransitionLog(String message);

        default void onBeforeStepScaling(
                int stepNumber,
                int totalSteps,
                int targetThreads,
                int targetConnections) {
            // Optional hook for live status / countdown synchronization
        }

        default void onPhaseEntered(
                int stepNumber,
                int totalSteps,
                String phase,
                int plannedPhaseDurationSec,
                int completedElapsedSec) {
            // Optional hook for live status / countdown synchronization
        }

        default String describeActiveConcurrency() {
            int t = currentActiveThreads();
            return t + (t == 1 ? " thread" : " threads");
        }
    }

    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);

    public void requestStop() {
        if (stopRequested.compareAndSet(false, true)) {
            stopSignal.countDown();
        }
    }

    public void notifyTargetReached() {
        stopSignal.countDown();
    }

    public RunReport execute(
            SweepPlan plan,
            BrokerMetadata brokerMeta,
            WorkloadMetadata workloadMeta,
            RunTelemetryCollector telemetry,
            WorkloadStepController controller,
            Consumer<TelemetryTick> tickListener) {

        Objects.requireNonNull(plan, "plan must not be null");
        Objects.requireNonNull(telemetry, "telemetry must not be null");
        Objects.requireNonNull(controller, "controller must not be null");
        Consumer<TelemetryTick> safeTickListener = tickListener != null ? tickListener : tick -> {};

        String reportRunId = generateReportRunId();
        String startedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        List<TelemetryTick> timeline = new ArrayList<>();
        List<SweepStepSummary> stepSummaries = new ArrayList<>();
        boolean wallClockMs = workloadMeta != null && "ms".equalsIgnoreCase(workloadMeta.latencyUnit());
        int totalSteps = plan.threadSteps().size();

        int elapsedSec = 0;

        for (int stepIdx = 0; stepIdx < totalSteps && !stopRequested.get(); stepIdx++) {
            int stepNumber = stepIdx + 1;
            int targetThreads = plan.threadSteps().get(stepIdx);
            int targetConns = (plan.connectionScaling() == ConnectionScaling.SCALE_WITH_THREADS)
                    ? Math.min(targetThreads, plan.configuredMaxConnections())
                    : plan.configuredMaxConnections();

            controller.onBeforeStepScaling(stepNumber, totalSteps, targetThreads, targetConns);
            controller.applyStepScaling(targetThreads, targetConns);

            if (stopRequested.get()) {
                break;
            }

            if (plan.isStepped()) {
                int qCount = workloadMeta != null ? workloadMeta.queues() : 1;
                int actualConns = controller.currentActiveConnections();
                controller.onStepTransitionLog("[STEPPED] Step " + stepNumber + "/"
                        + totalSteps + ": scaled to " + controller.describeActiveConcurrency()
                        + " (" + actualConns + " max conn(s)/side, "
                        + qCount + (qCount == 1 ? " queue)." : " queues)."));
            }

            // Discard traffic and latency accumulated while connections/threads were scaling
            telemetry.beginStepWarmup();

            // 1. Warmup / stabilization phase (monotonic grid prevents cumulative tick sleep drift)
            if (plan.warmupSecPerStep() > 0 && !stopRequested.get()) {
                controller.onPhaseEntered(stepNumber, totalSteps, "WARMUP", plan.warmupSecPerStep(), elapsedSec);
                long warmupAnchorNanos = System.nanoTime();
                for (int w = 0; w < plan.warmupSecPerStep() && !stopRequested.get(); w++) {
                    long tickDeadlineNanos = warmupAnchorNanos + (w + 1L) * TimeUnit.SECONDS.toNanos(1);
                    if (!awaitDeadlineOrStop(tickDeadlineNanos, controller, false)) {
                        break;
                    }
                    elapsedSec++;
                    TelemetryTick tick = telemetry.harvestTick(
                            elapsedSec, "WARMUP", stepNumber,
                            controller.currentActiveThreads(), controller.currentActiveConnections());
                    timeline.add(tick);
                    safeTickListener.accept(tick);
                }
            }

            if (stopRequested.get()) {
                break;
            }

            // 2. Measurement phase (reset accumulators before opening any count-based producer gate)
            telemetry.beginStepMeasurement();
            int plannedMeasureSec = plan.countBased() ? 0 : plan.measureSecPerStep();
            controller.onPhaseEntered(stepNumber, totalSteps, "MEASURING", plannedMeasureSec, elapsedSec);

            long measureAnchorNanos = System.nanoTime();
            if (plan.countBased()) {
                long countTickSeq = 0L;
                do {
                    countTickSeq++;
                    long tickDeadlineNanos = measureAnchorNanos + countTickSeq * TimeUnit.SECONDS.toNanos(1);
                    boolean fullSecond = awaitDeadlineOrStop(tickDeadlineNanos, controller, true);
                    if (!stopRequested.get() && (fullSecond || controller.isCountTargetReached())) {
                        elapsedSec++;
                        TelemetryTick tick = telemetry.harvestTick(
                                elapsedSec, "MEASURING", stepNumber,
                                controller.currentActiveThreads(), controller.currentActiveConnections());
                        timeline.add(tick);
                        safeTickListener.accept(tick);
                    }
                    if (controller.isCountTargetReached()) {
                        controller.onStepTransitionLog("[LIMIT] Target count of "
                                + plan.targetMessageCount() + " messages reached. Initiating shutdown.");
                        break;
                    }
                } while (!stopRequested.get() && !controller.isCountTargetReached());
            } else {
                for (int m = 0; m < plan.measureSecPerStep() && !stopRequested.get(); m++) {
                    long tickDeadlineNanos = measureAnchorNanos + (m + 1L) * TimeUnit.SECONDS.toNanos(1);
                    if (!awaitDeadlineOrStop(tickDeadlineNanos, controller, false)) {
                        break;
                    }
                    elapsedSec++;
                    TelemetryTick tick = telemetry.harvestTick(
                            elapsedSec, "MEASURING", stepNumber,
                            controller.currentActiveThreads(), controller.currentActiveConnections());
                    timeline.add(tick);
                    safeTickListener.accept(tick);
                }
            }

            if (telemetry.hasMeasuredTraffic() || (!stopRequested.get() && stepIdx == 0)) {
                SweepStepSummary summary = telemetry.summarizeStep(
                        stepIdx, controller.currentActiveThreads(), controller.currentActiveConnections());
                stepSummaries.add(summary);

                if (plan.isStepped() && !stopRequested.get()) {
                    controller.onStepTransitionLog(String.format(
                            Locale.ROOT,
                            "[STEPPED] Step %d result (%s): %.1f msg/s | p95=%s | p99=%s | CPU=%.1f%%",
                            stepNumber,
                            controller.describeActiveConcurrency(),
                            summary.primaryMsgPerSec(),
                            formatStepLatencyMs(summary.p95Micros(), wallClockMs),
                            formatStepLatencyMs(summary.p99Micros(), wallClockMs),
                            summary.avgClientCpuPct()));
                }
            }
        }

        if (!plan.countBased() && !stopRequested.get() && !plan.isStepped()) {
            controller.onStepTransitionLog("[LIMIT] Time limit of "
                    + plan.measureSecPerStep() + "s reached. Initiating shutdown.");
        }

        RunHighlights highlights = computeHighlights(stepSummaries);
        return new RunReport(
                2,
                reportRunId,
                startedAt,
                "local",
                1,
                plan.mode(),
                plan.label(),
                brokerMeta,
                workloadMeta,
                highlights,
                stepSummaries,
                timeline
        );
    }

    private boolean awaitDeadlineOrStop(
            long deadlineNanos,
            WorkloadStepController controller,
            boolean checkCountTarget) {
        while (!stopRequested.get() && !(checkCountTarget && controller.isCountTargetReached())) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return true;
            }
            long waitMs = Math.min(100L, TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1L);
            try {
                if (stopSignal.await(waitMs, TimeUnit.MILLISECONDS)) {
                    return !stopRequested.get() && checkCountTarget && controller.isCountTargetReached();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopRequested.set(true);
                return false;
            }
        }
        return !stopRequested.get();
    }

    /**
     * Evaluates throughput scaling and tail-latency growth against the best optimal step
     * achieved so far, preventing post-dip partial recoveries from selecting a worse optimum.
     */
    public static RunHighlights computeHighlights(List<SweepStepSummary> steps) {
        if (steps == null || steps.isEmpty()) {
            return new RunHighlights(0, 0.0, 0.0, 0.0, false);
        }

        SweepStepSummary peakStep = steps.getFirst();
        for (SweepStepSummary step : steps) {
            if (step.primaryMsgPerSec() > peakStep.primaryMsgPerSec()) {
                peakStep = step;
            }
        }

        SweepStepSummary optimal = steps.getFirst();
        boolean saturated = false;

        for (int i = 1; i < steps.size(); i++) {
            SweepStepSummary curr = steps.get(i);

            double bestRateSoFar = optimal.primaryMsgPerSec();
            double gainRatio = bestRateSoFar > 0.0
                    ? (curr.primaryMsgPerSec() - bestRateSoFar) / bestRateSoFar
                    : (curr.primaryMsgPerSec() > 0.0 ? 1.0 : 0.0);

            double baselineP99 = optimal.p99Micros();
            double p99JumpRatio = baselineP99 > 0.0
                    ? (curr.p99Micros() - baselineP99) / baselineP99
                    : (curr.p99Micros() > 0.0 ? 1.0 : 0.0);

            if (gainRatio < 0.05 && p99JumpRatio > 0.25 && curr.reconnectCount() == 0L) {
                saturated = true;
                break;
            }
            if (gainRatio >= 0.05) {
                optimal = curr;
            }
        }

        return new RunHighlights(
                optimal.threads(),
                peakStep.primaryMsgPerSec(),
                optimal.p95Micros(),
                optimal.p99Micros(),
                saturated
        );
    }

    private static String formatStepLatencyMs(double micros, boolean wallClockMs) {
        double ms = micros / 1000.0;
        return wallClockMs
                ? String.format(Locale.ROOT, "%.0f ms", ms)
                : String.format(Locale.ROOT, "%.2f ms", ms);
    }

    private static String generateReportRunId() {
        String ts = RUN_ID_TIMESTAMP_FORMATTER.format(Instant.now());
        return ts + "_" + UUID.randomUUID().toString().substring(0, 6);
    }
}
