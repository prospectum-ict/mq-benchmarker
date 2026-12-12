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
package nl.prospectumict.mqbenchmarker;

import jakarta.servlet.http.HttpServletRequest;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig;
import nl.prospectumict.mqbenchmarker.security.BrokerHostGuard;
import nl.prospectumict.mqbenchmarker.security.SecurityAuditLogger;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder.BuildResult;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/benchmark")
public class BenchmarkController {

    private final BenchmarkEngine engine;
    private final ConfigStorageService storageService;
    private final BrokerHostGuard brokerHostGuard;
    private final SecurityAuditLogger auditLogger;

    /** Retained for existing unit tests without security mocks. */
    public BenchmarkController(
            BenchmarkEngine engine,
            ConfigStorageService storageService) {
        this(engine, storageService, new BrokerHostGuard(),
                new SecurityAuditLogger(true, "unit-test-placeholder-secret"));
    }

    @Autowired
    public BenchmarkController(
            BenchmarkEngine engine,
            ConfigStorageService storageService,
            BrokerHostGuard brokerHostGuard,
            SecurityAuditLogger auditLogger) {
        this.engine = engine;
        this.storageService = storageService;
        this.brokerHostGuard = brokerHostGuard;
        this.auditLogger = auditLogger;
    }

    @PostMapping("/start")
    public ResponseEntity<?> start(
            @RequestBody Map<String, Object> payload,
            HttpServletRequest request) {

        Map<String, String> config = extractConfigMap(payload);
        storageService.resolveRuntimeConfig(config);

        ConnectionUriConfig uriConfig = ConnectionUriConfig.fromMap(config);
        BuildResult builtUri = ConnectionUriBuilder.build(uriConfig);
        String maskedUri = ConnectionUriBuilder.maskSecrets(builtUri.effectiveUri());

        String role = config.getOrDefault("role", "BOTH").trim().toUpperCase(Locale.ROOT);
        String mode = config.getOrDefault("stopCondition", "sweep").trim().toUpperCase(Locale.ROOT);
        String auditTarget = maskedUri + " [role=" + role + ", mode=" + mode + "]";

        try {
            brokerHostGuard.validateEffectiveUri(builtUri.effectiveUri());
        } catch (SecurityException secEx) {
            String reason = Objects.requireNonNullElse(secEx.getMessage(), "Invalid or blocked broker URI.");
            auditLogger.logEvent("BENCHMARK_START", request, auditTarget, "BLOCKED:" + reason);
            engine.recordSecurityBlock(maskedUri, reason);
            return ResponseEntity.badRequest().body(Map.of("error", reason));
        }

        XmlEnvelopeConfig envelopeConfig = resolveRuntimeEnvelopeConfig(payload, config);
        CustomHeadersConfig headersConfig = resolveRuntimeHeadersConfig(payload, config);

        auditLogger.logEvent("BENCHMARK_START", request, auditTarget, "ACCEPTED");
        engine.start(config, envelopeConfig, headersConfig);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/stop")
    public void stop(HttpServletRequest request) {
        auditLogger.logEvent("BENCHMARK_STOP", request, "active-run", "STOP_REQUESTED");
        engine.stop();
    }

    @GetMapping("/stats")
    public Map<String, Object> getStats() {
        return engine.getStats();
    }

    @PostMapping("/uri-preview")
    public BuildResult previewConnectionUri(@RequestBody Map<String, Object> payload) {
        Map<String, String> config = extractConfigMap(payload);
        return ConnectionUriBuilder.build(ConnectionUriConfig.fromMap(config));
    }

    private XmlEnvelopeConfig resolveRuntimeEnvelopeConfig(
            Map<String, Object> payload,
            Map<String, String> config
    ) {
        XmlEnvelopeConfig base = (payload != null && payload.get("xmlEnvelopeConfig") instanceof Map<?, ?> rawEnv)
                ? storageService.parseXmlEnvelopeConfig(rawEnv)
                : storageService.getXmlEnvelopeConfig();

        if (config.containsKey("xmlEnvelopeEnabled")) {
            boolean enabledOverride = Boolean.parseBoolean(config.get("xmlEnvelopeEnabled"));
            return new XmlEnvelopeConfig(
                    enabledOverride,
                    base.xsdContent(),
                    base.rootElement(),
                    base.jmsFormat(),
                    base.fieldRules()
            );
        }
        return base;
    }

    private CustomHeadersConfig resolveRuntimeHeadersConfig(
            Map<String, Object> payload,
            Map<String, String> config
    ) {
        CustomHeadersConfig base = (payload != null && payload.get("customHeadersConfig") instanceof Map<?, ?> rawHdr)
                ? storageService.parseCustomHeadersConfig(rawHdr)
                : storageService.getCustomHeadersConfig();

        if (config.containsKey("customHeadersEnabled")) {
            boolean enabledOverride = Boolean.parseBoolean(config.get("customHeadersEnabled"));
            return new CustomHeadersConfig(enabledOverride, base.headers());
        }
        return base;
    }

    private Map<String, String> extractConfigMap(Map<String, Object> payload) {
        if (payload == null) {
            return new LinkedHashMap<>();
        }
        Object rawConfig = payload.containsKey("config") ? payload.get("config") : payload;
        if (!(rawConfig instanceof Map<?, ?> rawMap)) {
            return new LinkedHashMap<>();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() != null) {
                Object val = entry.getValue();
                result.put(String.valueOf(entry.getKey()), val != null ? String.valueOf(val) : null);
            }
        }
        return result;
    }
}
