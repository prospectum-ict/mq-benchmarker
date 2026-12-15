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

import nl.prospectumict.mqbenchmarker.reports.RunReport.RunIndexEntry;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Repository
public class RunReportRepository {

    private static final Logger log = LoggerFactory.getLogger(RunReportRepository.class);

    private final ObjectMapper mapper;
    private final Path runsDir;
    private final Path indexFile;
    private final int maxRetainedRuns;

    public RunReportRepository(
            ObjectMapper mapper,
            @Value("${app.config.dir:${CONFIG_DIR:./data}}") String configDir,
            @Value("${app.runs.max-retained:200}") int maxRetainedRuns) {
        this.mapper = mapper;
        this.runsDir = Paths.get(configDir, "runs").toAbsolutePath().normalize();
        this.indexFile = this.runsDir.resolve("index.json");
        this.maxRetainedRuns = Math.max(10, maxRetainedRuns);
    }

    public synchronized void save(RunReport report) {
        Path targetFile = resolveSafeRunFile(report.runId());
        try {
            Files.createDirectories(runsDir);
            writeJsonAtomically(targetFile, report);

            List<RunIndexEntry> index = new ArrayList<>(findAllIndexEntries());
            index.removeIf(e -> e.runId().equals(report.runId()));
            index.addFirst(toIndexEntry(report));

            while (index.size() > maxRetainedRuns) {
                RunIndexEntry evicted = index.removeLast();
                try {
                    Files.deleteIfExists(resolveSafeRunFile(evicted.runId()));
                } catch (IllegalArgumentException ex) {
                    log.warn("Skipping deletion of invalid evicted runId '{}': {}", evicted.runId(), ex.getMessage());
                }
            }
            writeJsonAtomically(indexFile, index);
        } catch (Exception e) {
            log.error("Failed to persist run report {}: {}", report.runId(), e.getMessage(), e);
        }
    }

    public synchronized List<RunIndexEntry> findAllIndexEntries() {
        if (!Files.exists(indexFile)) {
            return List.of();
        }
        try {
            RunIndexEntry[] entries = mapper.readValue(indexFile.toFile(), RunIndexEntry[].class);
            List<RunIndexEntry> sorted = new ArrayList<>(List.of(entries));
            sorted.sort((a, b) -> b.startedAt().compareTo(a.startedAt()));
            return List.copyOf(sorted);
        } catch (Exception e) {
            log.error("Failed to read run index {}: {}", indexFile, e.getMessage());
            return List.of();
        }
    }

    public Optional<RunReport> findById(String runId) {
        Path file = resolveSafeRunFile(runId);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(file.toFile(), RunReport.class));
        } catch (Exception e) {
            log.error("Failed to read run report {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    public synchronized boolean deleteById(String runId) {
        Path file = resolveSafeRunFile(runId);
        try {
            boolean deletedFile = Files.deleteIfExists(file);
            List<RunIndexEntry> updated = new ArrayList<>(findAllIndexEntries());
            boolean removedFromIndex = updated.removeIf(e -> e.runId().equals(runId));
            if ((deletedFile || removedFromIndex) && Files.exists(runsDir)) {
                writeJsonAtomically(indexFile, updated);
            }
            return deletedFile || removedFromIndex;
        } catch (Exception e) {
            log.error("Failed to delete run report {}: {}", runId, e.getMessage());
            return false;
        }
    }

    /**
     * Atomically deletes multiple saved run reports and updates {@code index.json} in a single write.
     * Validates every {@code runId} up front before mutating any file on disk.
     */
    public synchronized List<String> deleteByIds(Collection<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return List.of();
        }

        Map<String, Path> validatedTargets = new LinkedHashMap<>();
        for (String rawId : runIds) {
            if (rawId == null || rawId.isBlank()) {
                continue;
            }
            String trimmed = rawId.trim();
            validatedTargets.put(trimmed, resolveSafeRunFile(trimmed));
        }
        if (validatedTargets.isEmpty()) {
            return List.of();
        }

        List<RunIndexEntry> updatedIndex = new ArrayList<>(findAllIndexEntries());
        Set<String> existingInIndex = new HashSet<>();
        for (RunIndexEntry entry : updatedIndex) {
            existingInIndex.add(entry.runId());
        }

        List<String> deletedIds = new ArrayList<>();
        for (Map.Entry<String, Path> target : validatedTargets.entrySet()) {
            String id = target.getKey();
            try {
                boolean deletedFile = Files.deleteIfExists(target.getValue());
                if (deletedFile || existingInIndex.contains(id)) {
                    deletedIds.add(id);
                }
            } catch (Exception e) {
                log.error("Failed to delete run report {}: {}", id, e.getMessage());
            }
        }

        if (!deletedIds.isEmpty()) {
            Set<String> deletedSet = Set.copyOf(deletedIds);
            updatedIndex.removeIf(e -> deletedSet.contains(e.runId()));
            if (Files.exists(runsDir)) {
                try {
                    writeJsonAtomically(indexFile, updatedIndex);
                } catch (Exception e) {
                    log.error("Failed to rewrite run index after bulk delete {}: {}", indexFile, e.getMessage());
                }
            }
        }

        return List.copyOf(deletedIds);
    }

    public String formatStepsAsCsv(RunReport report) {
        boolean wallClockMillis = report.workload() != null
                && "ms".equalsIgnoreCase(report.workload().latencyUnit());

        StringBuilder sb = new StringBuilder();
        sb.append("step,threads,connections,durationSec,primaryMsgPerSec,avgSentPerSec,avgRecvPerSec,")
          .append("avgMbPerSec,p50Ms,p95Ms,p99Ms,p999Ms,maxMs,errors,reconnects,clientCpuPct,clientBottleneck\n");

        for (SweepStepSummary s : report.stepSummaries()) {
            sb.append(s.stepIndex() + 1).append(',')
              .append(s.threads()).append(',')
              .append(s.connections()).append(',')
              .append(s.durationSec()).append(',')
              .append(s.primaryMsgPerSec()).append(',')
              .append(s.avgSentPerSec()).append(',')
              .append(s.avgRecvPerSec()).append(',')
              .append(s.avgMbPerSec()).append(',')
              .append(fmtMs(s.p50Micros(), wallClockMillis)).append(',')
              .append(fmtMs(s.p95Micros(), wallClockMillis)).append(',')
              .append(fmtMs(s.p99Micros(), wallClockMillis)).append(',')
              .append(fmtMs(s.p999Micros(), wallClockMillis)).append(',')
              .append(fmtMs(s.maxMicros(), wallClockMillis)).append(',')
              .append(s.totalErrors()).append(',')
              .append(s.reconnectCount()).append(',')
              .append(s.avgClientCpuPct()).append(',')
              .append(s.clientBottleneck()).append('\n');
        }
        return sb.toString();
    }

    private Path resolveSafeRunFile(String runId) {
        validateSafeRunId(runId);
        Path baseDir = runsDir.toAbsolutePath().normalize();
        Path file = baseDir.resolve(runId + ".json").toAbsolutePath().normalize();
        if (!file.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid run report path");
        }
        if (!baseDir.equals(file.getParent())) {
            throw new IllegalArgumentException("Run report must reside directly in runs directory");
        }
        return file;
    }

    private void writeJsonAtomically(Path target, Object payload) throws Exception {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), payload);
        restrictPermissionsIfPosix(tmp);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        restrictPermissionsIfPosix(target);
    }

    private void restrictPermissionsIfPosix(Path file) {
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {
        }
    }

    private static String fmtMs(double micros, boolean wallClockMillis) {
        if (wallClockMillis) {
            return String.format(Locale.ROOT, "%.0f", micros / 1000.0);
        }
        return String.format(Locale.ROOT, "%.3f", micros / 1000.0);
    }

    private static void validateSafeRunId(String runId) {
        if (runId == null || !runId.matches("^[0-9]{8}-[0-9]{6}_[a-zA-Z0-9]{6}$")) {
            throw new IllegalArgumentException("Invalid runId format");
        }
    }

    private static RunIndexEntry toIndexEntry(RunReport r) {
        return new RunIndexEntry(
                r.runId(),
                r.startedAt(),
                r.startedBy(),
                r.mode(),
                r.label(),
                r.broker().profileName(),
                r.broker().protocol(),
                r.workload().role(),
                r.workload().payloadBytes(),
                r.stepSummaries().size(),
                r.highlights().optimalThreads(),
                r.highlights().peakMsgPerSec(),
                r.highlights().p95AtOptimalMicros(),
                r.highlights().p99AtOptimalMicros(),
                r.broker().effectiveSendMode(),
                r.workload().pacingMode(),
                r.workload().latencyUnit()
        );
    }
}
