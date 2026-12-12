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
package nl.prospectumict.mqbenchmarker.testsets;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

@Repository
public class TestSetRepository {

    private static final Logger log = LoggerFactory.getLogger(TestSetRepository.class);
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final String DEFAULT_STEPPED_STEPS = "1, 5, 10, 20, 50, 100, 250, 500";
    private static final Set<String> VALID_ROLES = Set.of(
            "KEEP", "BOTH", "SENDER", "RECEIVER", "REQUESTER", "RESPONDER"
    );

    public record TestSet(
            String id,
            String name,
            String mode,            // "sweep" (Stepped Benchmark), "time", or "messages"
            String sweepSteps,      // e.g. "1, 5, 10, 20, 50, 100, 250, 500"
            int warmupSec,
            int durationSec,        // per-step duration for stepped, total duration for time
            long totalMessages,
            int payloadSize,
            String role,            // "KEEP" or explicit benchmark role
            boolean persistent,
            boolean txEnabled,
            boolean purgeQueues
    ) {}

    public record TestSetFile(
            int schemaVersion,
            List<TestSet> testSets
    ) {}

    private final ObjectMapper mapper;
    private final Path dataDir;
    private final Path testSetsFile;

    public TestSetRepository(
            ObjectMapper mapper,
            @Value("${app.config.dir:${CONFIG_DIR:./data}}") String configDir) {
        this.mapper = mapper;
        this.dataDir = Paths.get(configDir);
        this.testSetsFile = this.dataDir.resolve("test-sets.json");
    }

    public synchronized List<TestSet> findAll() {
        return List.copyOf(loadOrSeedInternal());
    }

    public synchronized TestSetFile exportFile() {
        return new TestSetFile(1, findAll());
    }

    public synchronized TestSet save(Map<String, Object> input) {
        TestSet normalized = sanitizeInput(input, true);
        List<TestSet> current = new ArrayList<>(loadOrSeedInternal());

        boolean replaced = false;
        for (int i = 0; i < current.size(); i++) {
            if (current.get(i).id().equals(normalized.id())) {
                current.set(i, normalized);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            current.add(normalized);
        }

        persistAtomically(current);
        return normalized;
    }

    public synchronized boolean deleteById(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        List<TestSet> current = new ArrayList<>(loadOrSeedInternal());
        boolean removed = current.removeIf(ts -> id.equals(ts.id()));
        if (removed) {
            persistAtomically(current);
        }
        return removed;
    }

    /**
     * Imports a {@code test-sets.json} payload (or raw JSON array) and merges entries by ID or name.
     */
    public synchronized int importPayload(Object rawPayload) {
        List<?> rawItems = extractRawList(rawPayload);
        if (rawItems.isEmpty()) {
            throw new IllegalArgumentException("No valid Test Sets found in uploaded JSON.");
        }

        List<TestSet> current = new ArrayList<>(loadOrSeedInternal());
        int imported = 0;

        for (Object item : rawItems) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            Map<String, Object> castMap = new LinkedHashMap<>();
            rawMap.forEach((k, v) -> castMap.put(String.valueOf(k), v));
            if (str(castMap.get("name")).trim().isEmpty()) {
                continue;
            }

            TestSet candidate = sanitizeInput(castMap, false);
            int matchIdx = findMatchingIndex(current, candidate);
            if (matchIdx >= 0) {
                TestSet existing = current.get(matchIdx);
                current.set(matchIdx, new TestSet(
                        existing.id(),
                        candidate.name(),
                        candidate.mode(),
                        candidate.sweepSteps(),
                        candidate.warmupSec(),
                        candidate.durationSec(),
                        candidate.totalMessages(),
                        candidate.payloadSize(),
                        candidate.role(),
                        candidate.persistent(),
                        candidate.txEnabled(),
                        candidate.purgeQueues()
                ));
            } else {
                current.add(candidate);
            }
            imported++;
        }

        if (imported == 0) {
            throw new IllegalArgumentException("No valid Test Sets found in uploaded JSON.");
        }

        persistAtomically(current);
        return imported;
    }

    private List<TestSet> loadOrSeedInternal() {
        if (!isNonEmptyFile(testSetsFile)) {
            List<TestSet> defaults = buildDefaultTestSets();
            try {
                persistAtomically(defaults);
            } catch (Exception e) {
                log.warn("Could not write initial {} (read-only mount?): {}", testSetsFile, e.getMessage());
            }
            return defaults;
        }

        try {
            Object raw = mapper.readValue(testSetsFile.toFile(), Object.class);
            List<?> rawList = extractRawList(raw);
            List<TestSet> loaded = new ArrayList<>();
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    map.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    if (!str(copy.get("name")).trim().isEmpty()) {
                        loaded.add(sanitizeInput(copy, false));
                    }
                }
            }
            return loaded.isEmpty() ? buildDefaultTestSets() : loaded;
        } catch (Exception e) {
            log.error("Failed to read {}, falling back to default Test Set: {}", testSetsFile, e.getMessage());
            return buildDefaultTestSets();
        }
    }

    private void persistAtomically(List<TestSet> sets) {
        try {
            Files.createDirectories(dataDir);
            Path tmpFile = dataDir.resolve("test-sets.json.tmp");
            TestSetFile wrapper = new TestSetFile(1, sets);
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmpFile.toFile(), wrapper);
            try {
                Files.move(tmpFile, testSetsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, testSetsFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.error("Failed to save Test Sets to {}: {}", testSetsFile, e.getMessage(), e);
            throw new IllegalStateException("Failed to persist test-sets.json", e);
        }
    }

    private TestSet sanitizeInput(Map<String, Object> input, boolean requireName) {
        String name = str(input.get("name")).trim();
        if (requireName && name.isEmpty()) {
            throw new IllegalArgumentException("Test Set name is required.");
        }

        String rawId = str(input.get("id")).trim();
        String id = (!rawId.isEmpty() && SAFE_ID_PATTERN.matcher(rawId).matches())
                ? rawId
                : "ts-" + UUID.randomUUID().toString().substring(0, 8);

        String rawMode = strOrDefault(input.get("mode"), "sweep").toLowerCase(Locale.ROOT);
        String mode = ("time".equals(rawMode) || "messages".equals(rawMode)) ? rawMode : "sweep";

        int defaultDuration = "sweep".equals(mode) ? 30 : 60;
        int minDuration = "sweep".equals(mode) ? 5 : 1;

        String rawRole = strOrDefault(input.get("role"), "KEEP").toUpperCase(Locale.ROOT);
        String role = VALID_ROLES.contains(rawRole) ? rawRole : "KEEP";

        boolean persistent = input.get("persistent") == null
                || !"false".equalsIgnoreCase(str(input.get("persistent")).trim());
        boolean txEnabled = "true".equalsIgnoreCase(str(input.get("txEnabled")).trim());
        boolean purgeQueues = "true".equalsIgnoreCase(str(input.get("purgeQueues")).trim());

        return new TestSet(
                id,
                name,
                mode,
                normalizeSweepSteps(strOrDefault(input.get("sweepSteps"), DEFAULT_STEPPED_STEPS)),
                parseBoundedInt(input.get("warmupSec"), 5, 0, 120),
                parseBoundedInt(input.get("durationSec"), defaultDuration, minDuration, 86_400),
                parsePositiveLong(input.get("totalMessages"), 500_000L),
                parseBoundedInt(input.get("payloadSize"), 4096, 1, 10_485_760),
                role,
                persistent,
                txEnabled,
                purgeQueues
        );
    }

    private static List<TestSet> buildDefaultTestSets() {
        return List.of(
                new TestSet(
                        "ts-stepped-default",
                        "Stepped Benchmark (4 KB)",
                        "sweep",
                        DEFAULT_STEPPED_STEPS,
                        5,
                        30,
                        500_000L,
                        4096,
                        "KEEP",
                        true,
                        false,
                        false
                )
        );
    }

    private static boolean isNonEmptyFile(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 0L;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<?> extractRawList(Object rawPayload) {
        if (rawPayload instanceof List<?> list) {
            return list;
        }
        if (rawPayload instanceof Map<?, ?> map && map.get("testSets") instanceof List<?> nested) {
            return nested;
        }
        return List.of();
    }

    private static int findMatchingIndex(List<TestSet> list, TestSet candidate) {
        for (int i = 0; i < list.size(); i++) {
            TestSet existing = list.get(i);
            if (existing.id().equals(candidate.id())
                    || existing.name().equalsIgnoreCase(candidate.name())) {
                return i;
            }
        }
        return -1;
    }

    private static String normalizeSweepSteps(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_STEPPED_STEPS;
        }
        TreeSet<Integer> sortedUnique = new TreeSet<>();
        for (String token : raw.split("[,;\\s]+")) {
            if (token.isBlank()) {
                continue;
            }
            try {
                int val = Integer.parseInt(token.trim());
                if (val >= 1 && val <= 1000) {
                    sortedUnique.add(val);
                }
            } catch (NumberFormatException ignored) {
            }
            if (sortedUnique.size() >= 15) {
                break;
            }
        }
        if (sortedUnique.isEmpty()) {
            return DEFAULT_STEPPED_STEPS;
        }
        StringBuilder sb = new StringBuilder();
        for (Integer step : sortedUnique) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(step);
        }
        return sb.toString();
    }

    private static String str(Object val) {
        return val == null ? "" : String.valueOf(val);
    }

    private static String strOrDefault(Object val, String fallback) {
        String s = str(val).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static int parseBoundedInt(Object val, int fallback, int min, int max) {
        String raw = str(val).trim();
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw);
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parsePositiveLong(Object val, long fallback) {
        try {
            long parsed = Long.parseLong(str(val).trim());
            return parsed > 0L ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
