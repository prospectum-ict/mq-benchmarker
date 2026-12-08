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

import nl.prospectumict.mqbenchmarker.uri.ConnectionUriConfig.SendMode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds protocol-native JMS connection URIs for Apache Artemis CORE, AMQP 1.0 (Qpid JMS),
 * and OpenWire with HA/failover, session reattachment, and client performance tuning.
 */
public final class ConnectionUriBuilder {

    private static final int DEFAULT_HA_STARTUP_ATTEMPTS = 5;
    private static final long DEFAULT_CORE_FAILURE_CHECK_MS = 30_000L;
    private static final long DEFAULT_CORE_CONNECTION_TTL_MS = 60_000L;
    private static final String DEFAULT_AMQP_CLOSE_TIMEOUT = "5000";

    private static final Set<String> CORE_ONLY_KEYS = Set.of(
            "ha", "reconnectAttempts", "initialConnectAttempts", "retryInterval",
            "retryIntervalMultiplier", "maxRetryInterval", "clientFailureCheckPeriod",
            "connectionTTL", "confirmationWindowSize", "useTopologyForLoadBalancing",
            "consumerWindowSize", "producerWindowSize", "blockOnDurableSend",
            "blockOnNonDurableSend", "blockOnAcknowledge", "sslEnabled", "tcpNoDelay"
    );

    public record BuildResult(
            String protocol,
            String effectiveUri,
            List<String> endpoints,
            boolean haActive,
            boolean tlsActive,
            List<String> warnings
    ) {}

    private ConnectionUriBuilder() {
    }

    public static BuildResult build(ConnectionUriConfig input) {
        ConnectionUriConfig cfg = input != null
                ? input
                : ConnectionUriConfig.basic("CORE", "tcp://localhost:61616");

        String protocol = normalizeProtocol(cfg.protocol());
        UnwrappedInput unwrapped = unwrapRawBrokerInput(cfg.brokerUrl());

        Map<String, String> existingParams = parseQueryParams(unwrapped.outerQuery());
        boolean rawImpliedTls = "true".equalsIgnoreCase(existingParams.get("sslEnabled"));

        List<String> rawCandidates = new ArrayList<>();
        splitEndpoints(unwrapped.endpointsPart(), rawCandidates);
        splitEndpoints(cfg.additionalNodes(), rawCandidates);
        if (rawCandidates.isEmpty()) {
            rawCandidates.add("AMQP".equals(protocol) ? "amqp://localhost:5672" : "tcp://localhost:61616");
        }

        Set<String> normalizedEndpoints = new LinkedHashSet<>();
        boolean anyTlsEndpoint = rawImpliedTls;

        for (String candidate : rawCandidates) {
            NormalizedEndpoint ep = normalizeSingleEndpoint(candidate, protocol, existingParams);
            if (ep != null) {
                normalizedEndpoints.add(ep.uri());
                if (ep.tls()) {
                    anyTlsEndpoint = true;
                }
            }
        }

        List<String> endpoints = List.copyOf(normalizedEndpoints);
        List<String> warnings = new ArrayList<>();

        return switch (protocol) {
            case "AMQP" -> buildAmqpUri(cfg, endpoints, existingParams, unwrapped.hadFailoverWrapper(), anyTlsEndpoint, warnings);
            case "OPENWIRE" -> buildOpenWireUri(cfg, endpoints, existingParams, unwrapped.hadFailoverWrapper(), anyTlsEndpoint, warnings);
            default -> buildCoreUri(cfg, endpoints, existingParams, unwrapped.hadHaFlag(), anyTlsEndpoint, warnings);
        };
    }

    public static String maskSecrets(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "";
        }
        return uri.replaceAll("(?i)(password|passcode|secret|trustStorePassword|keyStorePassword)=([^&;]+)", "$1=***");
    }

    private static BuildResult buildCoreUri(
            ConnectionUriConfig cfg,
            List<String> endpoints,
            Map<String, String> existingParams,
            boolean rawHadHa,
            boolean tlsActive,
            List<String> warnings
    ) {
        Map<String, String> params = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : existingParams.entrySet()) {
            String k = e.getKey();
            if (!k.startsWith("jms.") && !k.startsWith("failover.") && !k.startsWith("transport.") && !k.startsWith("amqp.")) {
                params.put(k, e.getValue());
            }
        }

        boolean multiNode = endpoints.size() > 1;
        boolean haActive = cfg.haEnabled() || rawHadHa;

        if (tlsActive) {
            params.put("sslEnabled", "true");
        }
        if (haActive) {
            params.put("ha", "true");
        }

        // Reconnect & Initial Connect Attempts (supports both HA failover and single-node reattachment)
        if (cfg.reconnectAttempts() != null) {
            params.put("reconnectAttempts", String.valueOf(cfg.reconnectAttempts()));
        } else if (haActive) {
            params.put("reconnectAttempts", "-1");
        }

        if (cfg.initialConnectAttempts() != null) {
            params.put("initialConnectAttempts", String.valueOf(cfg.initialConnectAttempts()));
        } else if (haActive || (multiNode && cfg.reconnectAttempts() != null && cfg.reconnectAttempts() != 0)) {
            params.put("initialConnectAttempts", String.valueOf(DEFAULT_HA_STARTUP_ATTEMPTS));
        }

        // Retry & Exponential Backoff
        if (cfg.retryIntervalMs() != null && cfg.retryIntervalMs() > 0) {
            params.put("retryInterval", String.valueOf(cfg.retryIntervalMs()));
        }
        if (cfg.retryIntervalMultiplier() != null && cfg.retryIntervalMultiplier() > 0) {
            params.put("retryIntervalMultiplier", String.valueOf(cfg.retryIntervalMultiplier()));
        }
        if (cfg.maxRetryIntervalMs() != null && cfg.maxRetryIntervalMs() > 0) {
            params.put("maxRetryInterval", String.valueOf(cfg.maxRetryIntervalMs()));
        }

        // Dead-connection detection & Session Reattachment
        if (cfg.clientFailureCheckPeriodMs() != null && cfg.clientFailureCheckPeriodMs() != 0) {
            params.put("clientFailureCheckPeriod", String.valueOf(cfg.clientFailureCheckPeriodMs()));
        }
        if (cfg.connectionTtlMs() != null && cfg.connectionTtlMs() != 0) {
            params.put("connectionTTL", String.valueOf(cfg.connectionTtlMs()));
        }
        if (cfg.confirmationWindowSize() != null) {
            params.put("confirmationWindowSize", String.valueOf(cfg.confirmationWindowSize()));
        }

        // Production guidance validations
        if (cfg.clientFailureCheckPeriodMs() != null || cfg.connectionTtlMs() != null) {
            long checkMs = cfg.clientFailureCheckPeriodMs() != null
                    ? cfg.clientFailureCheckPeriodMs()
                    : DEFAULT_CORE_FAILURE_CHECK_MS;
            long ttlMs = cfg.connectionTtlMs() != null
                    ? cfg.connectionTtlMs()
                    : DEFAULT_CORE_CONNECTION_TTL_MS;
            if (checkMs > 0 && ttlMs > 0 && ttlMs < checkMs * 2L) {
                warnings.add("connectionTTL (" + ttlMs + " ms) should be at least 2x clientFailureCheckPeriod (" + checkMs + " ms).");
            }
        }
        if (cfg.confirmationWindowSize() != null && cfg.confirmationWindowSize() > 0
                && !haActive && (cfg.reconnectAttempts() == null || cfg.reconnectAttempts() == 0)) {
            warnings.add("confirmationWindowSize is set for reattachment, but reconnectAttempts is 0; set reconnectAttempts (-1 or 15..30).");
        }

        // Topology & Flow Control Windows
        if (Boolean.FALSE.equals(cfg.topologyDiscovery())) {
            params.put("useTopologyForLoadBalancing", "false");
        }

        SendMode sendMode = cfg.sendMode() != null ? cfg.sendMode() : SendMode.DEFAULT;
        if (sendMode == SendMode.FORCE_ASYNC) {
            params.put("blockOnDurableSend", "false");
            params.put("blockOnNonDurableSend", "false");
        } else if (sendMode == SendMode.FORCE_SYNC) {
            params.put("blockOnDurableSend", "true");
            params.put("blockOnNonDurableSend", "true");
        }

        if (Boolean.TRUE.equals(cfg.asyncAcks())) {
            params.put("blockOnAcknowledge", "false");
        }
        if (cfg.consumerWindowSize() != null) {
            params.put("consumerWindowSize", String.valueOf(cfg.consumerWindowSize()));
        }
        if (cfg.producerWindowSize() != null) {
            params.put("producerWindowSize", String.valueOf(cfg.producerWindowSize()));
        }
        if (cfg.tcpNoDelay() != null) {
            params.put("tcpNoDelay", String.valueOf(cfg.tcpNoDelay()));
        }
        if (Boolean.FALSE.equals(cfg.verifyHost())) {
            params.put("verifyHost", "false");
        }

        mergeCustomParams(params, cfg.customParams());

        String base = multiNode
                ? "(" + String.join(",", endpoints) + ")"
                : endpoints.getFirst();
        String fullUri = appendQuery(base, params);

        return new BuildResult("CORE", fullUri, endpoints, haActive, tlsActive, List.copyOf(warnings));
    }

    private static BuildResult buildAmqpUri(
            ConnectionUriConfig cfg,
            List<String> endpoints,
            Map<String, String> existingParams,
            boolean rawHadFailover,
            boolean tlsActive,
            List<String> warnings
    ) {
        boolean hasRecoveryOverride = (cfg.reconnectAttempts() != null && cfg.reconnectAttempts() != 0)
                || (cfg.initialConnectAttempts() != null && cfg.initialConnectAttempts() > 1);
        boolean useFailover = cfg.haEnabled() || rawHadFailover || endpoints.size() > 1 || hasRecoveryOverride;

        if (cfg.haEnabled() && endpoints.size() == 1) {
            warnings.add("AMQP failover is active with 1 endpoint; add a backup node for multi-broker failover.");
        }

        Map<String, String> rawFiltered = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : existingParams.entrySet()) {
            String k = e.getKey();
            if (!CORE_ONLY_KEYS.contains(k) && !"verifyHost".equals(k)) {
                if (!useFailover && k.startsWith("failover.nested.")) {
                    rawFiltered.put(k.substring("failover.nested.".length()), e.getValue());
                } else if (useFailover || !k.startsWith("failover.")) {
                    rawFiltered.put(k, e.getValue());
                }
            }
        }

        if (useFailover) {
            int reconnect = cfg.reconnectAttempts() != null ? cfg.reconnectAttempts() : -1;
            int startup = cfg.initialConnectAttempts() != null ? cfg.initialConnectAttempts() : DEFAULT_HA_STARTUP_ATTEMPTS;
            rawFiltered.put("failover.maxReconnectAttempts", String.valueOf(reconnect));
            rawFiltered.put("failover.startupMaxReconnectAttempts", String.valueOf(startup));

            if (cfg.retryIntervalMs() != null && cfg.retryIntervalMs() > 0) {
                rawFiltered.put("failover.reconnectDelay", String.valueOf(cfg.retryIntervalMs()));
            }
            if (cfg.retryIntervalMultiplier() != null && cfg.retryIntervalMultiplier() > 0) {
                if (cfg.retryIntervalMultiplier() <= 1.0) {
                    rawFiltered.put("failover.useReconnectBackOff", "false");
                } else {
                    rawFiltered.put("failover.useReconnectBackOff", "true");
                    rawFiltered.put("failover.reconnectBackOffMultiplier", String.valueOf(cfg.retryIntervalMultiplier()));
                }
            }
            if (cfg.maxRetryIntervalMs() != null && cfg.maxRetryIntervalMs() > 0) {
                rawFiltered.put("failover.maxReconnectDelay", String.valueOf(cfg.maxRetryIntervalMs()));
            }
            if (Boolean.TRUE.equals(cfg.randomizeNodes())) {
                rawFiltered.put("failover.randomize", "true");
            }
        }

        SendMode sendMode = cfg.sendMode() != null ? cfg.sendMode() : SendMode.DEFAULT;
        if (sendMode == SendMode.FORCE_ASYNC) {
            rawFiltered.put("jms.forceAsyncSend", "true");
            rawFiltered.remove("jms.forceSyncSend");
        } else if (sendMode == SendMode.FORCE_SYNC) {
            rawFiltered.put("jms.forceSyncSend", "true");
            rawFiltered.remove("jms.forceAsyncSend");
        }

        if (Boolean.TRUE.equals(cfg.asyncAcks())) {
            rawFiltered.put("jms.forceAsyncAcks", "true");
        }
        if (cfg.amqpPrefetch() != null && cfg.amqpPrefetch() >= 0) {
            rawFiltered.put("jms.prefetchPolicy.all", String.valueOf(cfg.amqpPrefetch()));
        }
        if (cfg.tcpNoDelay() != null) {
            rawFiltered.put("transport.tcpNoDelay", String.valueOf(cfg.tcpNoDelay()));
        }
        if (Boolean.FALSE.equals(cfg.verifyHost())) {
            rawFiltered.put("transport.verifyHost", "false");
        }

        mergeCustomParams(rawFiltered, cfg.customParams());

        boolean hasCloseTimeout = false;
        for (String key : rawFiltered.keySet()) {
            if ("jms.closeTimeout".equalsIgnoreCase(key)) {
                hasCloseTimeout = true;
                break;
            }
        }
        if (!hasCloseTimeout) {
            rawFiltered.put("jms.closeTimeout", DEFAULT_AMQP_CLOSE_TIMEOUT);
        }

        Map<String, String> finalParams = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : rawFiltered.entrySet()) {
            String k = e.getKey();
            if (useFailover && (k.startsWith("transport.") || k.startsWith("amqp."))) {
                finalParams.put("failover.nested." + k, e.getValue());
            } else {
                finalParams.put(k, e.getValue());
            }
        }

        String base = useFailover
                ? "failover:(" + String.join(",", endpoints) + ")"
                : endpoints.getFirst();
        String fullUri = appendQuery(base, finalParams);

        return new BuildResult("AMQP", fullUri, endpoints, useFailover, tlsActive, List.copyOf(warnings));
    }

    private static BuildResult buildOpenWireUri(
            ConnectionUriConfig cfg,
            List<String> endpoints,
            Map<String, String> existingParams,
            boolean rawHadFailover,
            boolean tlsActive,
            List<String> warnings
    ) {
        boolean useFailover = cfg.haEnabled() || rawHadFailover || endpoints.size() > 1;
        Map<String, String> params = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : existingParams.entrySet()) {
            String k = e.getKey();
            if (!CORE_ONLY_KEYS.contains(k) && !k.startsWith("failover.") && !k.startsWith("amqp.")) {
                params.put(k, e.getValue());
            }
        }

        if (useFailover) {
            int reconnect = cfg.reconnectAttempts() != null ? cfg.reconnectAttempts() : -1;
            int startup = cfg.initialConnectAttempts() != null ? cfg.initialConnectAttempts() : DEFAULT_HA_STARTUP_ATTEMPTS;
            params.put("maxReconnectAttempts", String.valueOf(reconnect));
            params.put("startupMaxReconnectAttempts", String.valueOf(startup));
            if (cfg.retryIntervalMs() != null && cfg.retryIntervalMs() > 0) {
                params.put("initialReconnectDelay", String.valueOf(cfg.retryIntervalMs()));
            }
            if (cfg.retryIntervalMultiplier() != null && cfg.retryIntervalMultiplier() > 1.0) {
                params.put("useExponentialBackOff", "true");
                params.put("backOffMultiplier", String.valueOf(cfg.retryIntervalMultiplier()));
            }
            if (cfg.maxRetryIntervalMs() != null && cfg.maxRetryIntervalMs() > 0) {
                params.put("maxReconnectDelay", String.valueOf(cfg.maxRetryIntervalMs()));
            }
            params.put("randomize", Boolean.TRUE.equals(cfg.randomizeNodes()) ? "true" : "false");
        }

        SendMode sendMode = cfg.sendMode() != null ? cfg.sendMode() : SendMode.DEFAULT;
        if (sendMode == SendMode.FORCE_ASYNC) {
            params.put("jms.useAsyncSend", "true");
        } else if (sendMode == SendMode.FORCE_SYNC) {
            params.put("jms.alwaysSyncSend", "true");
        }
        if (Boolean.TRUE.equals(cfg.asyncAcks())) {
            params.put("jms.sendAcksAsync", "true");
        }
        if (cfg.amqpPrefetch() != null && cfg.amqpPrefetch() >= 0) {
            params.put("jms.prefetchPolicy.all", String.valueOf(cfg.amqpPrefetch()));
        }

        mergeCustomParams(params, cfg.customParams());

        String base = useFailover
                ? "failover:(" + String.join(",", endpoints) + ")"
                : endpoints.getFirst();
        String fullUri = appendQuery(base, params);

        return new BuildResult("OPENWIRE", fullUri, endpoints, useFailover, tlsActive, List.copyOf(warnings));
    }

    private record UnwrappedInput(
            String endpointsPart,
            String outerQuery,
            boolean hadFailoverWrapper,
            boolean hadHaFlag
    ) {}

    private static UnwrappedInput unwrapRawBrokerInput(String rawBrokerUrl) {
        if (rawBrokerUrl == null || rawBrokerUrl.isBlank()) {
            return new UnwrappedInput("", "", false, false);
        }
        String trimmed = rawBrokerUrl.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);

        if (lower.startsWith("failover:(")) {
            int closeParen = trimmed.lastIndexOf(')');
            if (closeParen > 10) {
                String inner = trimmed.substring(10, closeParen);
                String tail = trimmed.substring(closeParen + 1).trim();
                String query = tail.startsWith("?") ? tail.substring(1) : "";
                return new UnwrappedInput(inner, query, true, true);
            }
        }

        if (trimmed.startsWith("(")) {
            int closeParen = trimmed.lastIndexOf(')');
            if (closeParen > 1) {
                String inner = trimmed.substring(1, closeParen);
                String tail = trimmed.substring(closeParen + 1).trim();
                String query = tail.startsWith("?") ? tail.substring(1) : "";
                boolean hasHa = query.toLowerCase(Locale.ROOT).contains("ha=true");
                return new UnwrappedInput(inner, query, false, hasHa);
            }
        }

        if (!trimmed.contains(",")) {
            int qIdx = trimmed.indexOf('?');
            if (qIdx >= 0) {
                String hostPart = trimmed.substring(0, qIdx);
                String query = trimmed.substring(qIdx + 1);
                boolean hasHa = query.toLowerCase(Locale.ROOT).contains("ha=true");
                return new UnwrappedInput(hostPart, query, false, hasHa);
            }
        }

        return new UnwrappedInput(trimmed, "", false, false);
    }

    private record NormalizedEndpoint(String uri, boolean tls) {}

    private static NormalizedEndpoint normalizeSingleEndpoint(
            String rawToken,
            String protocol,
            Map<String, String> outerParamsOut
    ) {
        if (rawToken == null || rawToken.isBlank()) {
            return null;
        }
        String token = rawToken.trim();
        int qIdx = token.indexOf('?');
        if (qIdx >= 0) {
            Map<String, String> inlineParams = parseQueryParams(token.substring(qIdx + 1));
            for (Map.Entry<String, String> entry : inlineParams.entrySet()) {
                outerParamsOut.putIfAbsent(entry.getKey(), entry.getValue());
            }
            token = token.substring(0, qIdx).trim();
        }
        while (token.endsWith("/")) {
            token = token.substring(0, token.length() - 1);
        }
        if (token.isEmpty()) {
            return null;
        }

        String rawScheme = "";
        String authority = token;
        int schemeIdx = token.indexOf("://");
        if (schemeIdx > 0) {
            rawScheme = token.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
            authority = token.substring(schemeIdx + 3).trim();
        }
        if (authority.isEmpty()) {
            return null;
        }

        if ("vm".equals(rawScheme) && !"AMQP".equals(protocol)) {
            return new NormalizedEndpoint("vm://" + authority, false);
        }

        boolean isTls = "ssl".equals(rawScheme) || "amqps".equals(rawScheme) || "amqpwss".equals(rawScheme) || "wss".equals(rawScheme);

        String targetScheme = switch (protocol) {
            case "AMQP" -> isTls ? "amqps" : "amqp";
            case "OPENWIRE" -> isTls ? "ssl" : "tcp";
            default -> "tcp";
        };

        String hostPort = ensurePort(authority, protocol, isTls);
        return new NormalizedEndpoint(targetScheme + "://" + hostPort, isTls);
    }

    private static String ensurePort(String authority, String protocol, boolean isTls) {
        if (authority.startsWith("[")) {
            int closeBracket = authority.indexOf(']');
            if (closeBracket > 0 && closeBracket + 1 < authority.length() && authority.charAt(closeBracket + 1) == ':') {
                return authority;
            }
        } else {
            int colonIdx = authority.lastIndexOf(':');
            if (colonIdx > 0 && colonIdx < authority.length() - 1) {
                return authority;
            }
        }
        int defaultPort = switch (protocol) {
            case "AMQP" -> isTls ? 5671 : 5672;
            default -> 61616;
        };
        return authority + ":" + defaultPort;
    }

    private static void splitEndpoints(String raw, List<String> out) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        for (String part : raw.split("[,\\r\\n]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
    }

    private static void mergeCustomParams(Map<String, String> target, String customParams) {
        if (customParams == null || customParams.isBlank()) {
            return;
        }
        String cleaned = customParams.trim();
        if (cleaned.startsWith("?")) {
            cleaned = cleaned.substring(1);
        }
        target.putAll(parseQueryParams(cleaned));
    }

    private static Map<String, String> parseQueryParams(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query == null || query.isBlank()) {
            return map;
        }
        for (String pair : query.split("[&;]")) {
            String trimmed = pair.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                String k = trimmed.substring(0, eq).trim();
                String v = trimmed.substring(eq + 1).trim();
                if (!k.isEmpty()) {
                    map.put(k, v);
                }
            }
        }
        return map;
    }

    private static String appendQuery(String base, Map<String, String> params) {
        if (params.isEmpty()) {
            return base;
        }
        StringBuilder sb = new StringBuilder(base.length() + params.size() * 24);
        sb.append(base).append('?');
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
            first = false;
        }
        return sb.toString();
    }

    private static String normalizeProtocol(String raw) {
        if (raw == null || raw.isBlank()) {
            return "CORE";
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "AMQP", "AMQP10", "AMQP_1_0" -> "AMQP";
            case "OPENWIRE" -> "OPENWIRE";
            default -> "CORE";
        };
    }
}
