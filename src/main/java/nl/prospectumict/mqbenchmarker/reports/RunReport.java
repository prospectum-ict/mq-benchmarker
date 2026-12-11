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
package nl.prospectumict.mqbenchmarker.reports;

import java.util.List;

public record RunReport(
        int reportSchemaVersion,
        String runId,
        String startedAt,
        String startedBy,
        int nodeCount,
        String mode,
        String label,
        BrokerMetadata broker,
        WorkloadMetadata workload,
        RunHighlights highlights,
        List<SweepStepSummary> stepSummaries,
        List<TelemetryTick> timeline
) {
    public record BrokerMetadata(
            String profileName,
            String brokerType,
            String protocol,
            String maskedEffectiveUri
    ) {}

    public record WorkloadMetadata(
            String role,
            int queues,
            int payloadBytes,
            boolean xsdEnabled,
            int customHeaderCount,
            boolean persistent,
            boolean transacted,
            String connectionScaling,
            List<Integer> steps,
            int warmupSecPerStep,
            int measureSecPerStep
    ) {}

    public record RunHighlights(
            int optimalThreads,
            double peakMsgPerSec,
            double p99AtOptimalMicros,
            boolean saturationDetected
    ) {}

    public record SweepStepSummary(
            int stepIndex,
            int threads,
            int connections,
            int durationSec,
            double primaryMsgPerSec,
            double avgSentPerSec,
            double avgRecvPerSec,
            double avgMbPerSec,
            double p50Micros,
            double p95Micros,
            double p99Micros,
            double p999Micros,
            double maxMicros,
            long totalErrors,
            long reconnectCount,
            double avgClientCpuPct,
            boolean clientBottleneck
    ) {}

    public record TelemetryTick(
            int elapsedSec,
            String phase,
            int stepIndex,
            int activeThreads,
            int activeConnections,
            long sentPerSec,
            long recvPerSec,
            long bytesPerSec,
            double p50Micros,
            double p95Micros,
            double p99Micros,
            double p999Micros,
            long errors,
            long reconnectEvents,
            double clientCpuPct,
            long heapUsedMb
    ) {}

    public record RunIndexEntry(
            String runId,
            String startedAt,
            String startedBy,
            String mode,
            String label,
            String profileName,
            String protocol,
            String role,
            int payloadBytes,
            int stepCount,
            int optimalThreads,
            double peakMsgPerSec,
            double p99AtOptimalMicros
    ) {}
}
