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
package nl.prospectumict.mqbenchmarker.uri;

import java.util.Locale;
import java.util.Map;

/**
 * Protocol-neutral connection, HA/failover, session reattachment, and flow-control configuration.
 */
public record ConnectionUriConfig(
        String protocol,
        String brokerUrl,
        String additionalNodes,
        boolean haEnabled,
        Integer reconnectAttempts,
        Integer initialConnectAttempts,
        Integer retryIntervalMs,
        Double retryIntervalMultiplier,
        Integer maxRetryIntervalMs,
        Long clientFailureCheckPeriodMs,
        Long connectionTtlMs,
        Integer confirmationWindowSize,
        Boolean topologyDiscovery,
        Boolean randomizeNodes,
        SendMode sendMode,
        Boolean asyncAcks,
        Integer consumerWindowSize,
        Integer producerWindowSize,
        Integer amqpPrefetch,
        Boolean tcpNoDelay,
        Boolean verifyHost,
        String customParams
) {

    public enum SendMode {
        DEFAULT,
        FORCE_ASYNC,
        FORCE_SYNC;

        public static SendMode fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return DEFAULT;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "FORCE_ASYNC", "ASYNC" -> FORCE_ASYNC;
                case "FORCE_SYNC", "SYNC" -> FORCE_SYNC;
                default -> DEFAULT;
            };
        }
    }

    public static ConnectionUriConfig basic(String protocol, String brokerUrl) {
        return new ConnectionUriConfig(
                protocol, brokerUrl, "", false,
                null, null, null, null, null,
                null, null, null, null, null,
                SendMode.DEFAULT, null, null, null,
                null, null, null, ""
        );
    }

    public static ConnectionUriConfig fromMap(Map<String, ?> map) {
        if (map == null || map.isEmpty()) {
            return basic("CORE", "tcp://localhost:61616");
        }
        return new ConnectionUriConfig(
                strOrDefault(map.get("protocol"), "CORE"),
                strOrDefault(map.get("brokerUrl"), "tcp://localhost:61616"),
                str(map.get("additionalNodes")),
                parseBool(map.get("haEnabled"), false),
                parseOptInt(map.get("reconnectAttempts")),
                parseOptInt(map.get("initialConnectAttempts")),
                parseOptInt(map.get("retryIntervalMs")),
                parseOptDouble(map.get("retryIntervalMultiplier")),
                parseOptInt(map.get("maxRetryIntervalMs")),
                parseOptLong(map.get("clientFailureCheckPeriodMs")),
                parseOptLong(map.get("connectionTtlMs")),
                parseOptInt(map.get("confirmationWindowSize")),
                parseOptBool(map.get("topologyDiscovery")),
                parseOptBool(map.get("randomizeNodes")),
                SendMode.fromString(str(map.get("sendMode"))),
                parseOptBool(map.get("asyncAcks")),
                parseOptInt(map.get("consumerWindowSize")),
                parseOptInt(map.get("producerWindowSize")),
                parseOptInt(map.get("amqpPrefetch")),
                parseOptBool(map.get("tcpNoDelay")),
                parseOptBool(map.get("verifyHost")),
                str(map.get("customParams"))
        );
    }

    private static String str(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static String strOrDefault(Object raw, String fallback) {
        String s = str(raw);
        return s.isEmpty() ? fallback : s;
    }

    private static boolean parseBool(Object raw, boolean fallback) {
        String s = str(raw);
        return s.isEmpty() ? fallback : Boolean.parseBoolean(s);
    }

    private static Boolean parseOptBool(Object raw) {
        String s = str(raw);
        if (s.isEmpty() || "default".equalsIgnoreCase(s)) {
            return null;
        }
        return Boolean.parseBoolean(s);
    }

    private static Integer parseOptInt(Object raw) {
        String s = str(raw);
        if (s.isEmpty() || "default".equalsIgnoreCase(s)) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseOptLong(Object raw) {
        String s = str(raw);
        if (s.isEmpty() || "default".equalsIgnoreCase(s)) {
            return null;
        }
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double parseOptDouble(Object raw) {
        String s = str(raw);
        if (s.isEmpty() || "default".equalsIgnoreCase(s)) {
            return null;
        }
        try {
            return Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
