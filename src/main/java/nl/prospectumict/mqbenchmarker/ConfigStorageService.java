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

import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.FieldRule;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.JmsPayloadFormat;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig.HeaderRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class ConfigStorageService {

    private static final Logger log = LoggerFactory.getLogger(ConfigStorageService.class);

    private static final List<String> URI_TUNING_KEYS = List.of(
            "enabled",
            "haEnabled",
            "additionalNodes",
            "reconnectAttempts",
            "initialConnectAttempts",
            "retryIntervalMs",
            "retryIntervalMultiplier",
            "maxRetryIntervalMs",
            "clientFailureCheckPeriodMs",
            "connectionTtlMs",
            "confirmationWindowSize",
            "topologyDiscovery",
            "randomizeNodes",
            "sendMode",
            "asyncAcks",
            "consumerWindowSize",
            "producerWindowSize",
            "amqpPrefetch",
            "tcpNoDelay",
            "verifyHost",
            "customParams"
    );

    private static final class ConfigEntry extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
    }

    private final ObjectMapper mapper;
    private final SecretCryptoService cryptoService;
    private final Path dataDir;
    private final Path configFile;

    public ConfigStorageService(
            ObjectMapper mapper,
            SecretCryptoService cryptoService,
            @Value("${app.config.dir:${CONFIG_DIR:./data}}") String configDir) {
        this.mapper = mapper;
        this.cryptoService = cryptoService;
        this.dataDir = Paths.get(configDir);
        this.configFile = this.dataDir.resolve("benchmarker-config.json");
    }

    public synchronized Map<String, Object> getPublicSettings() {
        ConfigEntry stored = loadOrInitInternal();
        List<ConfigEntry> publicAuth = new ArrayList<>();
        for (ConfigEntry auth : toEntryList(stored.get("authProfiles"))) {
            String encPwd = str(auth.get("encryptedPassword"));
            ConfigEntry view = new ConfigEntry();
            view.put("id", str(auth.get("id")));
            view.put("name", str(auth.get("name")));
            view.put("username", str(auth.get("username")));
            view.put("hasPassword", !encPwd.isEmpty());
            publicAuth.add(view);
        }

        List<ConfigEntry> publicBrokers = new ArrayList<>();
        for (ConfigEntry broker : toEntryList(stored.get("brokerProfiles"))) {
            broker.put("uriTuning", sanitizeUriTuning(broker.get("uriTuning")));
            publicBrokers.add(broker);
        }

        ConfigEntry result = new ConfigEntry();
        result.put("authProfiles", publicAuth);
        result.put("brokerProfiles", publicBrokers);
        result.put("xmlEnvelopeConfig", toEnvelopeEntry(parseXmlEnvelopeConfig(stored.get("xmlEnvelopeConfig"))));
        result.put("customHeadersConfig", toHeadersEntry(parseCustomHeadersConfig(stored.get("customHeadersConfig"))));
        return result;
    }

    public synchronized XmlEnvelopeConfig getXmlEnvelopeConfig() {
        ConfigEntry stored = loadOrInitInternal();
        return parseXmlEnvelopeConfig(stored.get("xmlEnvelopeConfig"));
    }

    public synchronized XmlEnvelopeConfig saveXmlEnvelopeConfig(XmlEnvelopeConfig config) {
        XmlEnvelopeConfig normalized = config != null
                ? config
                : new XmlEnvelopeConfig(false, "", null, JmsPayloadFormat.TEXT_MESSAGE, List.of());

        ConfigEntry stored = loadOrInitInternal();
        stored.put("schemaVersion", 3);
        stored.put("xmlEnvelopeConfig", toEnvelopeEntry(normalized));
        persistAtomically(stored);
        return normalized;
    }

    public synchronized CustomHeadersConfig getCustomHeadersConfig() {
        ConfigEntry stored = loadOrInitInternal();
        return parseCustomHeadersConfig(stored.get("customHeadersConfig"));
    }

    public synchronized CustomHeadersConfig saveCustomHeadersConfig(CustomHeadersConfig config) {
        CustomHeadersConfig normalized = config != null
                ? config
                : CustomHeadersConfig.disabled();

        ConfigEntry stored = loadOrInitInternal();
        stored.put("schemaVersion", 3);
        stored.put("customHeadersConfig", toHeadersEntry(normalized));
        persistAtomically(stored);
        return normalized;
    }

    public CustomHeadersConfig parseCustomHeadersConfig(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return CustomHeadersConfig.disabled();
        }

        boolean enabled = Boolean.parseBoolean(str(map.get("enabled")));
        List<HeaderRule> rules = new ArrayList<>();

        if (map.get("headers") instanceof List<?> rawList) {
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> hMap) {
                    String name = str(hMap.get("name")).trim();
                    if (name.isEmpty()) {
                        continue;
                    }
                    String valueTemplate = hMap.get("valueTemplate") != null
                            ? String.valueOf(hMap.get("valueTemplate"))
                            : "";
                    boolean ruleEnabled = hMap.get("enabled") == null
                            || Boolean.parseBoolean(str(hMap.get("enabled")));
                    rules.add(new HeaderRule(name, valueTemplate, ruleEnabled));
                }
            }
        }

        return new CustomHeadersConfig(enabled, List.copyOf(rules));
    }

    private ConfigEntry toHeadersEntry(CustomHeadersConfig config) {
        List<ConfigEntry> serializedHeaders = new ArrayList<>();
        if (config.headers() != null) {
            for (HeaderRule rule : config.headers()) {
                ConfigEntry hEntry = new ConfigEntry();
                hEntry.put("name", rule.name());
                hEntry.put("valueTemplate", rule.valueTemplate() != null ? rule.valueTemplate() : "");
                hEntry.put("enabled", rule.enabled());
                serializedHeaders.add(hEntry);
            }
        }

        ConfigEntry entry = new ConfigEntry();
        entry.put("enabled", config.enabled());
        entry.put("headers", serializedHeaders);
        return entry;
    }

    public XmlEnvelopeConfig parseXmlEnvelopeConfig(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return new XmlEnvelopeConfig(false, "", null, JmsPayloadFormat.TEXT_MESSAGE, List.of());
        }

        boolean enabled = Boolean.parseBoolean(str(map.get("enabled")));
        String xsdContent = str(map.get("xsdContent"));
        String rootEl = str(map.get("rootElement")).trim();
        String rootElement = rootEl.isEmpty() ? null : rootEl;

        String rawFormat = str(map.get("jmsFormat")).trim().toUpperCase(Locale.ROOT);
        JmsPayloadFormat jmsFormat = "BYTES_MESSAGE".equals(rawFormat)
                ? JmsPayloadFormat.BYTES_MESSAGE
                : JmsPayloadFormat.TEXT_MESSAGE;

        List<FieldRule> rules = new ArrayList<>();
        if (map.get("fieldRules") instanceof List<?> rawRules) {
            for (Object item : rawRules) {
                if (item instanceof Map<?, ?> rMap) {
                    String path = str(rMap.get("path")).trim();
                    if (path.isEmpty()) {
                        continue;
                    }
                    boolean ruleEnabled = Boolean.parseBoolean(str(rMap.get("enabled")));
                    String valueTemplate = rMap.get("valueTemplate") != null
                            ? String.valueOf(rMap.get("valueTemplate"))
                            : "";
                    boolean mirror = Boolean.parseBoolean(str(rMap.get("mirrorToJmsProperty")));
                    String propName = str(rMap.get("jmsPropertyName")).trim();
                    rules.add(new FieldRule(
                            path,
                            ruleEnabled,
                            valueTemplate,
                            mirror,
                            propName.isEmpty() ? null : propName
                    ));
                }
            }
        }

        return new XmlEnvelopeConfig(enabled, xsdContent, rootElement, jmsFormat, List.copyOf(rules));
    }

    private ConfigEntry toEnvelopeEntry(XmlEnvelopeConfig config) {
        List<ConfigEntry> serializedRules = new ArrayList<>();
        if (config.fieldRules() != null) {
            for (FieldRule rule : config.fieldRules()) {
                ConfigEntry rEntry = new ConfigEntry();
                rEntry.put("path", rule.path());
                rEntry.put("enabled", rule.enabled());
                rEntry.put("valueTemplate", rule.valueTemplate() != null ? rule.valueTemplate() : "");
                rEntry.put("mirrorToJmsProperty", rule.mirrorToJmsProperty());
                rEntry.put("jmsPropertyName", rule.jmsPropertyName() != null ? rule.jmsPropertyName() : "");
                serializedRules.add(rEntry);
            }
        }

        ConfigEntry entry = new ConfigEntry();
        entry.put("enabled", config.enabled());
        entry.put("xsdContent", config.xsdContent() != null ? config.xsdContent() : "");
        entry.put("rootElement", config.rootElement() != null ? config.rootElement() : "");
        entry.put("jmsFormat", (config.jmsFormat() != null ? config.jmsFormat() : JmsPayloadFormat.TEXT_MESSAGE).name());
        entry.put("fieldRules", serializedRules);
        return entry;
    }

    public synchronized Map<String, Object> saveAuthProfile(Map<String, Object> input) {
        String name = str(input.get("name")).trim();
        String username = str(input.get("username")).trim();
        if (name.isEmpty() || username.isEmpty()) {
            throw new IllegalArgumentException("Profile name and username are required.");
        }

        ConfigEntry stored = loadOrInitInternal();
        List<ConfigEntry> profiles = toEntryList(stored.get("authProfiles"));

        String id = str(input.get("id")).trim();
        ConfigEntry existing = findById(profiles, id);
        if (id.isEmpty()) {
            id = "auth-" + UUID.randomUUID().toString().substring(0, 8);
        }

        String rawPassword = str(input.get("password"));
        boolean clearPassword = Boolean.parseBoolean(str(input.get("clearPassword")));
        String encryptedPassword;
        if (clearPassword) {
            encryptedPassword = "";
        } else if (!rawPassword.isEmpty()) {
            encryptedPassword = cryptoService.encrypt(rawPassword);
        } else if (existing != null) {
            encryptedPassword = str(existing.get("encryptedPassword"));
        } else {
            encryptedPassword = "";
        }

        ConfigEntry updated = new ConfigEntry();
        updated.put("id", id);
        updated.put("name", name);
        updated.put("username", username);
        updated.put("encryptedPassword", encryptedPassword);

        upsertById(profiles, id, updated);
        stored.put("schemaVersion", 3);
        stored.put("authProfiles", profiles);
        persistAtomically(stored);
        return getPublicSettings();
    }

    public synchronized boolean deleteAuthProfile(String id) {
        ConfigEntry stored = loadOrInitInternal();
        List<ConfigEntry> brokers = toEntryList(stored.get("brokerProfiles"));
        boolean inUse = brokers.stream().anyMatch(b -> id.equals(str(b.get("authProfileId"))));
        if (inUse) {
            return false;
        }
        List<ConfigEntry> authProfiles = toEntryList(stored.get("authProfiles"));
        authProfiles.removeIf(a -> id.equals(str(a.get("id"))));
        stored.put("schemaVersion", 3);
        stored.put("authProfiles", authProfiles);
        persistAtomically(stored);
        return true;
    }

    public synchronized Map<String, Object> saveBrokerProfile(Map<String, Object> input) {
        String name = str(input.get("name")).trim();
        String brokerUrl = str(input.get("brokerUrl")).trim();
        if (name.isEmpty() || brokerUrl.isEmpty()) {
            throw new IllegalArgumentException("Profile name and Broker URL are required.");
        }

        ConfigEntry stored = loadOrInitInternal();
        List<ConfigEntry> brokers = toEntryList(stored.get("brokerProfiles"));

        String id = str(input.get("id")).trim();
        if (id.isEmpty()) {
            id = "brk-" + UUID.randomUUID().toString().substring(0, 8);
        }

        ConfigEntry updated = new ConfigEntry();
        updated.put("id", id);
        updated.put("name", name);
        updated.put("brokerType", strOrDefault(input.get("brokerType"), "ARTEMIS"));
        updated.put("brokerUrl", brokerUrl);
        updated.put("protocol", strOrDefault(input.get("protocol"), "CORE"));
        updated.put("channel", str(input.get("channel")).trim());
        updated.put("authProfileId", str(input.get("authProfileId")).trim());
        updated.put("queuePattern", strOrDefault(input.get("queuePattern"), "benchmark.q.{n}"));
        updated.put("replyQueuePattern", strOrDefault(input.get("replyQueuePattern"), "benchmark.q.{n}.REPLY"));
        updated.put("defaultQueues", parsePositiveInt(input.get("defaultQueues"), 2));
        updated.put("uriTuning", sanitizeUriTuning(input.get("uriTuning")));

        upsertById(brokers, id, updated);
        stored.put("schemaVersion", 3);
        stored.put("brokerProfiles", brokers);
        persistAtomically(stored);
        return getPublicSettings();
    }

    public synchronized void deleteBrokerProfile(String id) {
        ConfigEntry stored = loadOrInitInternal();
        List<ConfigEntry> brokers = toEntryList(stored.get("brokerProfiles"));
        brokers.removeIf(b -> id.equals(str(b.get("id"))));
        stored.put("schemaVersion", 3);
        stored.put("brokerProfiles", brokers);
        persistAtomically(stored);
    }

    public synchronized void resolveRuntimeConfig(Map<String, String> runtimeConfig) {
        if (runtimeConfig == null) {
            return;
        }
        if ("REDHAT_AMQ".equalsIgnoreCase(runtimeConfig.get("brokerType"))) {
            runtimeConfig.put("brokerType", "ARTEMIS");
        }
        ConfigEntry stored = loadOrInitInternal();
        String brokerProfileId = runtimeConfig.remove("brokerProfileId");
        String authProfileId = runtimeConfig.remove("authProfileId");
        String explicitUriEnabled = runtimeConfig.remove("uriTuningEnabled");
        boolean allowSavedUriTuning = !"false".equalsIgnoreCase(explicitUriEnabled);

        ConfigEntry broker = (brokerProfileId != null && !brokerProfileId.isBlank())
                ? findById(toEntryList(stored.get("brokerProfiles")), brokerProfileId)
                : null;

        if (broker != null) {
            if (authProfileId == null || authProfileId.isBlank()) {
                authProfileId = str(broker.get("authProfileId"));
            }
            if (allowSavedUriTuning && broker.get("uriTuning") instanceof Map<?, ?> savedTuning) {
                boolean savedEnabled = !"false".equalsIgnoreCase(str(savedTuning.get("enabled")));
                if (savedEnabled) {
                    for (String key : URI_TUNING_KEYS) {
                        if ("enabled".equals(key)) {
                            continue;
                        }
                        String savedVal = str(savedTuning.get(key)).trim();
                        if (!savedVal.isEmpty() && !runtimeConfig.containsKey(key)) {
                            runtimeConfig.put(key, savedVal);
                        }
                    }
                }
            }
        }

        if (authProfileId != null && !authProfileId.isBlank()) {
            ConfigEntry auth = findById(toEntryList(stored.get("authProfiles")), authProfileId);
            if (auth != null) {
                if (str(runtimeConfig.get("username")).isBlank()) {
                    runtimeConfig.put("username", str(auth.get("username")));
                }
                if (str(runtimeConfig.get("password")).isEmpty()) {
                    String decrypted = cryptoService.decrypt(str(auth.get("encryptedPassword")));
                    runtimeConfig.put("password", decrypted);
                }
            }
        }
    }

    private ConfigEntry loadOrInitInternal() {
        if (!Files.exists(configFile)) {
            ConfigEntry defaults = buildDefaultConfig();
            persistAtomically(defaults);
            return defaults;
        }
        try {
            Map<?, ?> parsed = mapper.readValue(configFile.toFile(), LinkedHashMap.class);
            ConfigEntry raw = new ConfigEntry();
            parsed.forEach((k, v) -> raw.put(String.valueOf(k), v));
            if (!raw.containsKey("brokerProfiles") && raw.containsKey("servers")) {
                ConfigEntry migrated = migrateLegacyServers(raw);
                persistAtomically(migrated);
                return migrated;
            }
            return raw;
        } catch (Exception e) {
            log.error("Failed to read {}, falling back to defaults: {}", configFile, e.getMessage());
            return buildDefaultConfig();
        }
    }

    private ConfigEntry migrateLegacyServers(ConfigEntry legacy) {
        log.info("Migrating legacy v0.4.x server presets to encrypted v3 profile format");
        List<ConfigEntry> authProfiles = new ArrayList<>();
        List<ConfigEntry> brokerProfiles = new ArrayList<>();

        for (ConfigEntry srv : toEntryList(legacy.get("servers"))) {
            String name = strOrDefault(srv.get("name"), "Migrated Broker");
            String username = str(srv.get("username"));
            String password = str(srv.get("password"));
            String authId = "";

            if (!username.isEmpty()) {
                authId = "auth-" + UUID.randomUUID().toString().substring(0, 8);
                ConfigEntry auth = new ConfigEntry();
                auth.put("id", authId);
                auth.put("name", name + " Credentials");
                auth.put("username", username);
                auth.put("encryptedPassword", cryptoService.encrypt(password));
                authProfiles.add(auth);
            }

            ConfigEntry broker = new ConfigEntry();
            broker.put("id", "brk-" + UUID.randomUUID().toString().substring(0, 8));
            broker.put("name", name);
            broker.put("brokerType", strOrDefault(srv.get("brokerType"), "ARTEMIS"));
            broker.put("brokerUrl", strOrDefault(srv.get("brokerUrl"), "tcp://localhost:61616"));
            broker.put("protocol", strOrDefault(srv.get("protocol"), "CORE"));
            broker.put("channel", str(srv.get("channel")));
            broker.put("authProfileId", authId);
            broker.put("queuePattern", "benchmark.q.{n}");
            broker.put("replyQueuePattern", "benchmark.q.{n}.REPLY");
            broker.put("defaultQueues", 2);
            broker.put("uriTuning", new ConfigEntry());
            brokerProfiles.add(broker);
        }

        ConfigEntry v3 = new ConfigEntry();
        v3.put("schemaVersion", 3);
        v3.put("authProfiles", authProfiles);
        v3.put("brokerProfiles", brokerProfiles);
        v3.put("xmlEnvelopeConfig", toEnvelopeEntry(parseXmlEnvelopeConfig(null)));
        v3.put("customHeadersConfig", toHeadersEntry(CustomHeadersConfig.disabled()));
        return v3;
    }

    private ConfigEntry buildDefaultConfig() {
        String defaultAuthId = "auth-local-default";

        ConfigEntry auth = new ConfigEntry();
        auth.put("id", defaultAuthId);
        auth.put("name", "Local Dev Account");
        auth.put("username", "artemis");
        auth.put("encryptedPassword", cryptoService.encrypt("artemis"));

        ConfigEntry coreBroker = new ConfigEntry();
        coreBroker.put("id", "brk-local-core");
        coreBroker.put("name", "Local Artemis (CORE)");
        coreBroker.put("brokerType", "ARTEMIS");
        coreBroker.put("brokerUrl", "tcp://localhost:61616");
        coreBroker.put("protocol", "CORE");
        coreBroker.put("channel", "");
        coreBroker.put("authProfileId", defaultAuthId);
        coreBroker.put("queuePattern", "benchmark.q.{n}");
        coreBroker.put("replyQueuePattern", "benchmark.q.{n}.REPLY");
        coreBroker.put("defaultQueues", 2);
        coreBroker.put("uriTuning", new ConfigEntry());

        ConfigEntry amqpBroker = new ConfigEntry();
        amqpBroker.put("id", "brk-local-amqp");
        amqpBroker.put("name", "Local Artemis (AMQP 1.0)");
        amqpBroker.put("brokerType", "ARTEMIS");
        amqpBroker.put("brokerUrl", "amqp://localhost:5672");
        amqpBroker.put("protocol", "AMQP");
        amqpBroker.put("channel", "");
        amqpBroker.put("authProfileId", defaultAuthId);
        amqpBroker.put("queuePattern", "benchmark.q.{n}");
        amqpBroker.put("replyQueuePattern", "benchmark.q.{n}.REPLY");
        amqpBroker.put("defaultQueues", 2);
        amqpBroker.put("uriTuning", new ConfigEntry());

        ConfigEntry defaults = new ConfigEntry();
        defaults.put("schemaVersion", 3);
        defaults.put("authProfiles", new ArrayList<>(List.of(auth)));
        defaults.put("brokerProfiles", new ArrayList<>(List.of(coreBroker, amqpBroker)));
        defaults.put("xmlEnvelopeConfig", toEnvelopeEntry(parseXmlEnvelopeConfig(null)));
        defaults.put("customHeadersConfig", toHeadersEntry(CustomHeadersConfig.disabled()));
        return defaults;
    }

    private void persistAtomically(Map<String, Object> data) {
        try {
            Files.createDirectories(dataDir);
            Path tmpFile = dataDir.resolve("benchmarker-config.json.tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmpFile.toFile(), data);
            restrictPermissionsIfPosix(tmpFile);
            try {
                Files.move(tmpFile, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
            restrictPermissionsIfPosix(configFile);
        } catch (Exception e) {
            log.error("Failed to save configuration to {}: {}", configFile, e.getMessage(), e);
            throw new IllegalStateException("Failed to persist configuration", e);
        }
    }

    private void restrictPermissionsIfPosix(Path file) {
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {
        }
    }

    private ConfigEntry sanitizeUriTuning(Object raw) {
        ConfigEntry clean = new ConfigEntry();
        if (!(raw instanceof Map<?, ?> map)) {
            return clean;
        }
        for (String key : URI_TUNING_KEYS) {
            String val = str(map.get(key)).trim();
            if (!val.isEmpty()) {
                clean.put(key, val);
            }
        }
        return clean;
    }

    private List<ConfigEntry> toEntryList(Object raw) {
        List<ConfigEntry> result = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    ConfigEntry copy = new ConfigEntry();
                    map.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    result.add(copy);
                }
            }
        }
        return result;
    }

    private ConfigEntry findById(List<ConfigEntry> list, String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        return list.stream().filter(m -> id.equals(str(m.get("id")))).findFirst().orElse(null);
    }

    private void upsertById(List<ConfigEntry> list, String id, ConfigEntry item) {
        for (int i = 0; i < list.size(); i++) {
            if (id.equals(str(list.get(i).get("id")))) {
                list.set(i, item);
                return;
            }
        }
        list.add(item);
    }

    private String str(Object val) {
        return val == null ? "" : String.valueOf(val);
    }

    private String strOrDefault(Object val, String fallback) {
        String s = str(val).trim();
        return s.isEmpty() ? fallback : s;
    }

    private int parsePositiveInt(Object val, int fallback) {
        try {
            int parsed = Integer.parseInt(str(val).trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
