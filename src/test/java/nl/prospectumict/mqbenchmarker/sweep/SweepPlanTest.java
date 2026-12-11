/*
 * Copyright 2026 Prospectum-ICT B.V.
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

import nl.prospectumict.mqbenchmarker.sweep.SweepPlan.ConnectionScaling;
import nl.prospectumict.mqbenchmarker.sweep.SweepPlan.ConsumerSweepPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SweepPlanTest {

    @Test
    void parsesSteppedBenchmarkAndOverridesArchitectureSettings() {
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
}
