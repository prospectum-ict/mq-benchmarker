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
import nl.prospectumict.mqbenchmarker.reports.RunReport.RunHighlights;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunReport.TelemetryTick;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector;
import nl.prospectumict.mqbenchmarker.sweep.SweepPlan.ConnectionScaling;
import nl.prospectumict.mqbenchmarker.sweep.SweepPlan.ConsumerSweepPolicy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SweepPlanTest {

    @Test
    void parsesSteppedBenchmarkAndDefaultsToHundredConnectionsWhenOmitted() {
        Map<String, String> config = Map.of(
                "stopCondition", "sweep",
                "testSetName", "Order Ramp-Up",
                "sweepSteps", "32, 4, 1, 4, -5, invalid, 16, 2000",
                "sweepWarmupSec", "3",
                "sweepMeasureSec", "15"
        );

        SweepPlan plan = SweepPlan.fromConfig(
                config, "CORE", "BOTH", 4, 5, 10, 20, 4096, true);

        assertEquals("THREAD_SWEEP", plan.mode());
        assertTrue(plan.isStepped());
        assertFalse(plan.countBased());
        assertEquals(1, plan.effectiveQueues(4));
        assertEquals(100, plan.configuredMaxConnections());
        assertEquals("Order Ramp-Up · CORE", plan.label());
        assertEquals(List.of(1, 4, 16, 32), plan.threadSteps());
        assertEquals(32, plan.maxThreadsInPlan());
        assertEquals(3, plan.warmupSecPerStep());
        assertEquals(15, plan.measureSecPerStep());
        assertEquals(72, plan.totalPlannedDurationSec());
        assertEquals(ConnectionScaling.SCALE_WITH_THREADS, plan.connectionScaling());
        assertEquals(ConsumerSweepPolicy.MATCH_STEPS, plan.consumerSweepPolicy());
    }

    @Test
    void parsesCustomConfigurableMaxConnectionsForSteppedBenchmark() {
        Map<String, String> viaMaxConnections = Map.of(
                "stopCondition", "sweep",
                "maxConnections", "500",
                "sweepMeasureSec", "1" // Clamped to minimum 5s by fromConfig
        );
        SweepPlan plan500 = SweepPlan.fromConfig(
                viaMaxConnections, "CORE", "BOTH", 2, 5, 10, 500, 2048, false);
        assertEquals(500, plan500.configuredMaxConnections());
        assertEquals(5, plan500.measureSecPerStep());

        Map<String, String> viaSweepOverride = Map.of(
                "stopCondition", "sweep",
                "maxConnections", "100",
                "sweepMaxConnections", "250"
        );
        SweepPlan plan250 = SweepPlan.fromConfig(
                viaSweepOverride, "AMQP", "BOTH", 2, 5, 10, 100, 2048, false);
        assertEquals(250, plan250.configuredMaxConnections());

        Map<String, String> clampedHigh = Map.of(
                "stopCondition", "sweep",
                "maxConnections", "99999"
        );
        SweepPlan planClamped = SweepPlan.fromConfig(
                clampedHigh, "CORE", "BOTH", 1, 1, 1, 99999, 1024, false);
        assertEquals(SweepPlan.MAX_CONFIGURED_CONNECTIONS, planClamped.configuredMaxConnections());
    }

    @Test
    void fallsBackToDefaultSteppedSeriesAndThirtySecondDuration() {
        Map<String, String> config = Map.of(
                "stopCondition", "sweep",
                "sweepSteps", "   "
        );

        SweepPlan plan = SweepPlan.fromConfig(
                config, "AMQP", "SENDER", 1, 1, 1, 20, 2048, false);

        assertEquals(List.of(1, 5, 10, 20, 50, 100, 250, 500), plan.threadSteps());
        assertEquals(5, plan.warmupSecPerStep());
        assertEquals(30, plan.measureSecPerStep());
        assertEquals(280, plan.totalPlannedDurationSec());
        assertEquals("AMQP · SENDER · 2KB (Stepped)", plan.label());
    }

    @Test
    void buildsTimeBasedSingleRunUsingArchitectureSettings() {
        Map<String, String> config = Map.of(
                "stopCondition", "time",
                "duration", "45"
        );

        SweepPlan producerPlan = SweepPlan.fromConfig(
                config, "CORE", "BOTH", 2, 6, 10, 20, 4096, false);
        assertEquals("SINGLE_RUN", producerPlan.mode());
        assertFalse(producerPlan.isStepped());
        assertEquals(2, producerPlan.effectiveQueues(2));
        assertEquals(20, producerPlan.configuredMaxConnections());
        assertEquals(List.of(12), producerPlan.threadSteps());
        assertEquals(45, producerPlan.totalPlannedDurationSec());
        assertEquals(ConnectionScaling.FIXED_POOL, producerPlan.connectionScaling());

        SweepPlan receiverPlan = SweepPlan.fromConfig(
                config, "CORE", "RECEIVER", 2, 6, 10, 20, 4096, false);
        assertEquals(List.of(20), receiverPlan.threadSteps());
    }

    @Test
    void recognizesMessagesStopConditionForCountBasedSingleRun() {
        Map<String, String> config = Map.of(
                "stopCondition", "messages",
                "totalMessages", "250000"
        );

        SweepPlan plan = SweepPlan.fromConfig(
                config, "CORE", "SENDER", 2, 4, 4, 20, 1024, true);

        assertEquals("SINGLE_RUN", plan.mode());
        assertTrue(plan.countBased());
        assertEquals(250_000L, plan.targetMessageCount());
        assertEquals(0, plan.totalPlannedDurationSec());
        assertEquals("CORE · SENDER · 1KB XSD", plan.label());
    }

    @Test
    void stepScalingTrafficIsClearedAndLifecycleHooksTrackExactCountdown() {
        // Instantiate SweepPlan directly with 1s warmup + 1s measure (fromConfig enforces min 5s for UI inputs)
        SweepPlan plan = new SweepPlan(
                "THREAD_SWEEP",
                "CORE · BOTH · 2KB (Stepped)",
                false,
                0L,
                List.of(2, 4),
                1,
                1,
                250,
                ConnectionScaling.SCALE_WITH_THREADS,
                ConsumerSweepPolicy.MATCH_STEPS
        );

        RunTelemetryCollector telemetry = new RunTelemetryCollector("BOTH");
        SweepOrchestrator orchestrator = new SweepOrchestrator();
        List<String> phaseEvents = new ArrayList<>();

        SweepOrchestrator.WorkloadStepController controller = new SweepOrchestrator.WorkloadStepController() {
            private int threads;
            private int conns;

            @Override
            public void onBeforeStepScaling(int stepNumber, int totalSteps, int targetThreads, int targetConnections) {
                phaseEvents.add("SCALING:" + stepNumber + "/" + totalSteps);
            }

            @Override
            public void onPhaseEntered(int stepNumber, int totalSteps, String phase, int plannedSec, int elapsedSec) {
                phaseEvents.add(phase + ":" + stepNumber + "@elapsed=" + elapsedSec + ",dur=" + plannedSec);
            }

            @Override
            public void applyStepScaling(int stepThreads, int targetConnections) {
                this.threads = stepThreads;
                this.conns = targetConnections;
                // Simulate burst traffic recorded while scaling connections/threads
                for (int i = 0; i < 100_000; i++) {
                    telemetry.recordProduced(2048, 1_500L);
                }
            }

            @Override
            public int currentActiveThreads() {
                return threads;
            }

            @Override
            public int currentActiveConnections() {
                return conns;
            }

            @Override
            public boolean isCountTargetReached() {
                return false;
            }

            @Override
            public void onStepTransitionLog(String message) {
                // no-op
            }
        };

        RunReport report = orchestrator.execute(
                plan,
                null,
                null,
                telemetry,
                controller,
                tick -> {
                    if (tick.stepIndex() == 2 && "WARMUP".equals(tick.phase())) {
                        orchestrator.requestStop();
                    }
                }
        );

        assertEquals(List.of(
                "SCALING:1/2",
                "WARMUP:1@elapsed=0,dur=1",
                "MEASURING:1@elapsed=1,dur=1",
                "SCALING:2/2",
                "WARMUP:2@elapsed=2,dur=1"
        ), phaseEvents);

        assertFalse(report.timeline().isEmpty());
        assertTrue(report.timeline().stream().anyMatch(t -> t.stepIndex() == 2 && "WARMUP".equals(t.phase())));
        for (TelemetryTick tick : report.timeline()) {
            assertEquals(0L, tick.sentPerSec(),
                    "Scaling burst must not leak into timeline tick at elapsedSec=" + tick.elapsedSec());
        }
    }

    @Test
    void countBasedRunDiscardsScalingTrafficAndStopsOnTargetSignal() {
        Map<String, String> config = Map.of(
                "stopCondition", "messages",
                "totalMessages", "50"
        );
        SweepPlan plan = SweepPlan.fromConfig(
                config, "CORE", "SENDER", 1, 2, 1, 10, 1024, false);

        RunTelemetryCollector telemetry = new RunTelemetryCollector("SENDER");
        SweepOrchestrator orchestrator = new SweepOrchestrator();
        AtomicBoolean targetReached = new AtomicBoolean(false);

        SweepOrchestrator.WorkloadStepController controller = new SweepOrchestrator.WorkloadStepController() {
            private int threads;
            private int conns;

            @Override
            public void applyStepScaling(int stepThreads, int targetConnections) {
                this.threads = stepThreads;
                this.conns = targetConnections;
                telemetry.recordProduced(1024, 900L);
            }

            @Override
            public int currentActiveThreads() {
                return threads;
            }

            @Override
            public int currentActiveConnections() {
                return conns;
            }

            @Override
            public boolean isCountTargetReached() {
                if (targetReached.compareAndSet(false, true)) {
                    for (int i = 0; i < 50; i++) {
                        telemetry.recordProduced(1024, 1_200L);
                    }
                    orchestrator.notifyTargetReached();
                }
                return targetReached.get();
            }

            @Override
            public void onStepTransitionLog(String message) {
                // no-op
            }
        };

        RunReport report = orchestrator.execute(plan, null, null, telemetry, controller, null);

        assertEquals(1, report.timeline().size());
        assertEquals(50L, report.timeline().getFirst().sentPerSec());
        assertEquals(1, report.stepSummaries().size());
    }

    @Test
    void telemetryNormalizesDelayedTicksAndProtectsWallClockOverflow() throws InterruptedException {
        RunTelemetryCollector telemetry = new RunTelemetryCollector("RECEIVER");
        telemetry.recordConsumed(2048, 1_000L);

        telemetry.beginStepWarmup();
        TelemetryTick cleanWarmupTick = telemetry.harvestTick(1, "WARMUP", 1, 10, 10);
        assertEquals(0L, cleanWarmupTick.recvPerSec());

        telemetry.beginStepMeasurement();
        for (int i = 0; i < 1_250; i++) {
            telemetry.recordConsumedWallClockMillis(1024, 5L);
        }
        telemetry.recordConsumedWallClockMillis(1024, -3L);
        telemetry.recordConsumedWallClockMillis(1024, Long.MAX_VALUE);
        Thread.sleep(1_200L);

        TelemetryTick delayedTick = telemetry.harvestTick(2, "MEASURING", 1, 10, 10);
        assertTrue(delayedTick.recvPerSec() < 1_200L,
                "Multi-second tick rate should be time-normalized instead of spiking raw count");
        assertEquals(1L, telemetry.getClockSkewSampleCount());
        assertTrue(telemetry.hasMeasuredTraffic());
    }

    @Test
    void computeHighlightsSelectsMonotonicSaturationKnee() {
        List<SweepStepSummary> steps = List.of(
                new SweepStepSummary(0, 10, 10, 30, 4500.0, 4500.0, 4500.0, 8.8,
                        2000.0, 3100.0, 4300.0, 10000.0, 15000.0, 0L, 0L, 6.0, false),
                new SweepStepSummary(1, 50, 50, 30, 6930.0, 6930.0, 6918.0, 13.5,
                        4500.0, 9650.0, 18190.0, 60000.0, 90000.0, 0L, 0L, 10.4, false),
                new SweepStepSummary(2, 100, 100, 30, 7250.0, 7250.0, 7210.0, 14.1,
                        5500.0, 11750.0, 395520.0, 900000.0, 1100000.0, 0L, 0L, 10.8, false),
                new SweepStepSummary(3, 500, 100, 30, 10338.5, 10338.5, 10060.8, 20.2,
                        9820.0, 383230.0, 779770.0, 1604610.0, 2000000.0, 0L, 0L, 12.7, false)
        );

        RunHighlights highlights = SweepOrchestrator.computeHighlights(steps);
        assertEquals(50, highlights.optimalThreads());
        assertEquals(10338.5, highlights.peakMsgPerSec());
        assertEquals(9650.0, highlights.p95AtOptimalMicros());
        assertEquals(18190.0, highlights.p99AtOptimalMicros());
        assertTrue(highlights.saturationDetected());
    }
}
