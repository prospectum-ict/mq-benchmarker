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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class SweepOrchestrator {

    public interface WorkloadStepController {
        void applyStepScaling(int stepThreads, int targetConnections);
        int currentActiveThreads();
        int currentActiveConnections();
        boolean isCountTargetReached();
        void onStepTransitionLog(String message);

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

        String reportRunId = generateReportRunId();
        String startedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        List<TelemetryTick> timeline = new ArrayList<>();
        List<SweepStepSummary> stepSummaries = new ArrayList<>();
        boolean wallClockMs = workloadMeta != null && "ms".equalsIgnoreCase(workloadMeta.latencyUnit());

        int elapsedSec = 0;

        for (int stepIdx = 0; stepIdx < plan.threadSteps().size() && !stopRequested.get(); stepIdx++) {
            int targetThreads = plan.threadSteps().get(stepIdx);
            int targetConns = (plan.connectionScaling() == ConnectionScaling.SCALE_WITH_THREADS)
                    ? Math.min(targetThreads, plan.configuredMaxConnections())
                    : plan.configuredMaxConnections();

            controller.applyStepScaling(targetThreads, targetConns);

            if (plan.isStepped()) {
                int qCount = workloadMeta != null ? workloadMeta.queues() : 1;
                int actualConns = controller.currentActiveConnections();
                controller.onStepTransitionLog("[STEPPED] Step " + (stepIdx + 1) + "/"
                        + plan.threadSteps().size() + ": scaled to " + controller.describeActiveConcurrency()
                        + " (" + actualConns + " max conn(s)/side, "
                        + qCount + (qCount == 1 ? " queue)." : " queues)."));
            }

            // 1. Warmup / stabilization phase
            for (int w = 0; w < plan.warmupSecPerStep() && !stopRequested.get(); w++) {
                if (!awaitNextSecondOrStop(controller)) {
                    break;
                }
                elapsedSec++;
                TelemetryTick tick = telemetry.harvestTick(
                        elapsedSec, "WARMUP", stepIdx + 1,
                        controller.currentActiveThreads(), controller.currentActiveConnections());
                timeline.add(tick);
                tickListener.accept(tick);
            }

            if (stopRequested.get()) {
                break;
            }

            // 2. Measurement phase
            telemetry.beginStepMeasurement();
            if (plan.countBased()) {
                while (!stopRequested.get() && !controller.isCountTargetReached()) {
                    boolean fullSecond = awaitNextSecondOrStop(controller);
                    if (fullSecond || controller.isCountTargetReached()) {
                        elapsedSec++;
                        TelemetryTick tick = telemetry.harvestTick(
                                elapsedSec, "MEASURING", 1,
                                controller.currentActiveThreads(), controller.currentActiveConnections());
                        timeline.add(tick);
                        tickListener.accept(tick);
                    }
                    if (controller.isCountTargetReached()) {
                        controller.onStepTransitionLog("[LIMIT] Target count of "
                                + plan.targetMessageCount() + " messages reached. Initiating shutdown.");
                        break;
                    }
                }
            } else {
                for (int m = 0; m < plan.measureSecPerStep() && !stopRequested.get(); m++) {
                    if (!awaitNextSecondOrStop(controller)) {
                        break;
                    }
                    elapsedSec++;
                    TelemetryTick tick = telemetry.harvestTick(
                            elapsedSec, "MEASURING", stepIdx + 1,
                            controller.currentActiveThreads(), controller.currentActiveConnections());
                    timeline.add(tick);
                    tickListener.accept(tick);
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
                            stepIdx + 1,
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

    private boolean awaitNextSecondOrStop(WorkloadStepController controller) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!stopRequested.get() && !controller.isCountTargetReached()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return true;
            }
            long waitMs = Math.min(100L, TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1L);
            try {
                if (stopSignal.await(waitMs, TimeUnit.MILLISECONDS)) {
                    return !stopRequested.get() && controller.isCountTargetReached();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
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
        String ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now());
        return ts + "_" + UUID.randomUUID().toString().substring(0, 6);
    }
}
