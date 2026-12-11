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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

public record SweepPlan(
        String mode,                        // "SINGLE_RUN" or "THREAD_SWEEP" (Stepped Benchmark)
        String label,
        boolean countBased,                 // True only for SINGLE_RUN with stopCondition=messages/count
        long targetMessageCount,
        List<Integer> threadSteps,
        int warmupSecPerStep,
        int measureSecPerStep,
        int configuredMaxConnections,
        ConnectionScaling connectionScaling,
        ConsumerSweepPolicy consumerSweepPolicy
) {
    public enum ConnectionScaling { SCALE_WITH_THREADS, FIXED_POOL }
    public enum ConsumerSweepPolicy { FIXED_HIGH, MATCH_STEPS }

    public static final List<Integer> DEFAULT_SWEEP_STEPS = List.of(1, 5, 10, 20, 50, 100, 250, 500);
    public static final int DEFAULT_STEPPED_WARMUP_SEC = 5;
    public static final int DEFAULT_STEPPED_MEASURE_SEC = 30;
    public static final int STEPPED_AUTO_MAX_CONNECTIONS = 100;
    public static final int STEPPED_FIXED_QUEUES = 1;

    public static SweepPlan fromConfig(
            Map<String, String> config,
            String protocol,
            String role,
            int queues,
            int pThreads,
            int cThreads,
            int maxConnections,
            int payloadBytes,
            boolean xsdEnabled) {

        String stopCondition = config.getOrDefault("stopCondition", "time").trim();
        String rawMode = config.getOrDefault("runMode", "").trim().toUpperCase(Locale.ROOT);
        boolean isStepped = "THREAD_SWEEP".equals(rawMode)
                || "STEPPED_BENCHMARK".equals(rawMode)
                || "sweep".equalsIgnoreCase(stopCondition)
                || "stepped".equalsIgnoreCase(stopCondition);

        String customLabel = config.getOrDefault("runLabel", "").trim();
        String testSetName = config.getOrDefault("testSetName", "").trim();
        String label = !customLabel.isEmpty()
                ? customLabel
                : (!testSetName.isEmpty()
                        ? testSetName + " · " + protocol
                        : buildDefaultLabel(protocol, role, payloadBytes, xsdEnabled, isStepped));

        if (!isStepped) {
            boolean countBased = "messages".equalsIgnoreCase(stopCondition)
                    || "count".equalsIgnoreCase(stopCondition);
            long targetMessages = parseLong(config.get("totalMessages"), 0L, 0L, Long.MAX_VALUE);
            int durationSec = parseInt(config.get("duration"), 60, 1, 864_000);
            int singleStepThreads = ("RECEIVER".equals(role) || "RESPONDER".equals(role))
                    ? queues * cThreads
                    : queues * pThreads;

            return new SweepPlan(
                    "SINGLE_RUN",
                    label,
                    countBased && targetMessages > 0,
                    targetMessages,
                    List.of(Math.max(1, singleStepThreads)),
                    0,
                    durationSec,
                    maxConnections,
                    ConnectionScaling.FIXED_POOL,
                    ConsumerSweepPolicy.FIXED_HIGH
            );
        }

        List<Integer> steps = parseSteps(config.get("sweepSteps"));
        int warmupSec = parseInt(config.get("sweepWarmupSec"), DEFAULT_STEPPED_WARMUP_SEC, 0, 120);
        int measureSec = parseInt(config.get("sweepMeasureSec"), DEFAULT_STEPPED_MEASURE_SEC, 5, 3_600);

        return new SweepPlan(
                "THREAD_SWEEP",
                label,
                false,
                0L,
                steps,
                warmupSec,
                measureSec,
                STEPPED_AUTO_MAX_CONNECTIONS,
                ConnectionScaling.SCALE_WITH_THREADS,
                ConsumerSweepPolicy.MATCH_STEPS
        );
    }

    public boolean isStepped() {
        return "THREAD_SWEEP".equals(mode);
    }

    public int effectiveQueues(int configuredQueues) {
        return isStepped() ? STEPPED_FIXED_QUEUES : Math.max(1, configuredQueues);
    }

    public int totalPlannedDurationSec() {
        if (countBased) {
            return 0;
        }
        return threadSteps.size() * (warmupSecPerStep + measureSecPerStep);
    }

    public int maxThreadsInPlan() {
        int max = 1;
        for (int step : threadSteps) {
            if (step > max) {
                max = step;
            }
        }
        return max;
    }

    public static String normalizeStepsString(String raw) {
        List<Integer> steps = parseSteps(raw);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(steps.get(i));
        }
        return sb.toString();
    }

    private static List<Integer> parseSteps(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SWEEP_STEPS;
        }
        TreeSet<Integer> sortedUnique = new TreeSet<>();
        for (String token : raw.split("[,;\\s]+")) {
            if (token.isBlank()) continue;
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
        return sortedUnique.isEmpty() ? DEFAULT_SWEEP_STEPS : new ArrayList<>(sortedUnique);
    }

    private static String buildDefaultLabel(
            String protocol, String role, int payloadBytes, boolean xsdEnabled, boolean isStepped) {
        String sizeStr = payloadBytes >= 1024 && payloadBytes % 1024 == 0
                ? (payloadBytes / 1024) + "KB"
                : payloadBytes + "B";
        String payloadTag = xsdEnabled ? sizeStr + " XSD" : sizeStr;
        return protocol + " · " + role + " · " + payloadTag + (isStepped ? " (Stepped)" : "");
    }

    private static int parseInt(String val, int fallback, int min, int max) {
        if (val == null || val.isBlank()) return fallback;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(val.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLong(String val, long fallback, long min, long max) {
        if (val == null || val.isBlank()) return fallback;
        try {
            return Math.max(min, Math.min(max, Long.parseLong(val.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
