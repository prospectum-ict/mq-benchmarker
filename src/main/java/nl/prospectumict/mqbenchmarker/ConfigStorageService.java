package nl.prospectumict.mqbenchmarker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class ConfigStorageService {

    private static final Logger log = LoggerFactory.getLogger(ConfigStorageService.class);

    private final ObjectMapper mapper;
    private final Path dataDir;
    private final Path configFile;

    public ConfigStorageService(
            ObjectMapper mapper,
            @Value("${app.config.dir:${CONFIG_DIR:./data}}") String configDir) {
        this.mapper = mapper;
        this.dataDir = Paths.get(configDir);
        this.configFile = this.dataDir.resolve("benchmarker-config.json");
    }

    public synchronized Map<String, Object> loadConfig() {
        if (!Files.exists(configFile)) {
            return getDefaultConfig();
        }
        try {
            return mapper.readValue(
                configFile.toFile(),
                new TypeReference<java.util.Map<String, Object>>() {}
            );
        } catch (Exception e) {
            log.error("Failed to load configuration from {}, falling back to defaults: {}", configFile, e.getMessage());
            return getDefaultConfig();
        }
    }

    public synchronized void saveConfig(Map<String, Object> newConfig) {
        try {
            if (!Files.exists(dataDir)) {
                Files.createDirectories(dataDir);
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(configFile.toFile(), newConfig);
            restrictPermissionsIfPosix(configFile);
            log.info("Configuration saved to {}", configFile);
        } catch (Exception e) {
            log.error("Failed to save configuration to {}: {}", configFile, e.getMessage(), e);
        }
    }

    private void restrictPermissionsIfPosix(Path file) {
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {
            // Non-POSIX filesystem or restricted volume mount; safe to ignore
        }
    }

    private Map<String, Object> getDefaultConfig() {
        Map<String, Object> defaults = new HashMap<>();

        List<java.util.Map<String, String>> defaultServers = new ArrayList<>();
        defaultServers.add(Map.of(
            "name", "Local Artemis (CORE)",
            "brokerType", "ARTEMIS",
            "brokerUrl", "tcp://localhost:61616",
            "protocol", "CORE",
            "username", "artemis",
            "password", "artemis"
        ));
        defaultServers.add(Map.of(
            "name", "Local Artemis (AMQP 1.0)",
            "brokerType", "ARTEMIS",
            "brokerUrl", "amqp://localhost:5672",
            "protocol", "AMQP",
            "username", "artemis",
            "password", "artemis"
        ));

        defaults.put("servers", defaultServers);
        return defaults;
    }
}
