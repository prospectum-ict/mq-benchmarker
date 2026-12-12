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

import nl.prospectumict.mqbenchmarker.reports.RunReport.BrokerMetadata;
import nl.prospectumict.mqbenchmarker.reports.RunReport.RunHighlights;
import nl.prospectumict.mqbenchmarker.reports.RunReport.RunIndexEntry;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunReport.TelemetryTick;
import nl.prospectumict.mqbenchmarker.reports.RunReport.WorkloadMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunReportRepositoryTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void savesLoadsFormatsCsvAndDeletesReports(@TempDir Path tempDir) {
        RunReportRepository repo = new RunReportRepository(mapper, tempDir.toString(), 20);

        RunReport older = sampleReport("20261211-100000_aaaaaa", "2026-12-11T10:00:00Z", 12_500.0);
        RunReport newer = sampleReport("20261211-110000_bbbbbb", "2026-12-11T11:00:00Z", 24_800.0);

        repo.save(older);
        repo.save(newer);

        List<RunIndexEntry> index = repo.findAllIndexEntries();
        assertEquals(2, index.size());
        assertEquals("20261211-110000_bbbbbb", index.get(0).runId());
        assertEquals("20261211-100000_aaaaaa", index.get(1).runId());

        Optional<RunReport> loaded = repo.findById("20261211-110000_bbbbbb");
        assertTrue(loaded.isPresent());
        assertEquals(24_800.0, loaded.get().highlights().peakMsgPerSec());

        String csv = repo.formatStepsAsCsv(loaded.get());
        assertTrue(csv.startsWith("step,threads,connections,durationSec,primaryMsgPerSec,"));
        assertTrue(csv.contains("2.450")); // 2450.0 micros formatted as 2.450 ms

        assertTrue(repo.deleteById("20261211-100000_aaaaaa"));
        assertFalse(Files.exists(tempDir.resolve("runs").resolve("20261211-100000_aaaaaa.json")));
        assertEquals(1, repo.findAllIndexEntries().size());
    }

    @Test
    void enforcesMaxRetainedRunsAndBlocksPathTraversal(@TempDir Path tempDir) {
        // Repository enforces a minimum retention floor of 10 runs
        RunReportRepository repo = new RunReportRepository(mapper, tempDir.toString(), 10);

        for (int i = 1; i <= 12; i++) {
            String suffix = String.format("%02d", i);
            String runId = "20261211-1200" + suffix + "_abc" + suffix + "0";
            String startedAt = "2026-12-11T12:00:" + suffix + "Z";
            repo.save(sampleReport(runId, startedAt, 10_000.0 + i));
        }

        List<RunIndexEntry> retained = repo.findAllIndexEntries();
        assertEquals(10, retained.size());
        assertEquals("20261211-120012_abc120", retained.getFirst().runId());
        assertEquals("20261211-120003_abc030", retained.getLast().runId());
        assertFalse(Files.exists(tempDir.resolve("runs").resolve("20261211-120001_abc010.json")));
        assertFalse(Files.exists(tempDir.resolve("runs").resolve("20261211-120002_abc020.json")));

        assertThrows(IllegalArgumentException.class, () -> repo.findById("../benchmarker-config"));
        assertThrows(IllegalArgumentException.class, () -> repo.deleteById("invalid_id"));
    }

    private static RunReport sampleReport(String runId, String startedAt, double peakRate) {
        BrokerMetadata broker = new BrokerMetadata(
                "Local Artemis", "ARTEMIS", "CORE", "tcp://localhost:61616");
        WorkloadMetadata workload = new WorkloadMetadata(
                "BOTH", 2, 4096, false, 0, true, false,
                "SCALE_WITH_THREADS", List.of(1, 4), 5, 20);
        RunHighlights highlights = new RunHighlights(4, peakRate, 2450.0, false);
        SweepStepSummary step = new SweepStepSummary(
                0, 4, 4, 20, peakRate, peakRate, peakRate, 48.5,
                900.0, 1800.0, 2450.0, 4100.0, 6200.0,
                0L, 0L, 42.5, false);
        TelemetryTick tick = new TelemetryTick(
                1, "MEASURING", 1, 4, 4, 24_800L, 24_800L, 101_580_800L,
                900.0, 1800.0, 2450.0, 4100.0, 0L, 0L, 42.5, 128L);

        return new RunReport(
                1, runId, startedAt, "admin", 1, "THREAD_SWEEP",
                "Basis Sweep · CORE", broker, workload, highlights,
                List.of(step), List.of(tick));
    }
}
