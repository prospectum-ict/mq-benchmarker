package nl.prospectumict.mqbenchmarker;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/benchmark")
public class BenchmarkController {

    private final BenchmarkEngine engine;
    private final ConfigStorageService storageService;

    public BenchmarkController(
            BenchmarkEngine engine,
            ConfigStorageService storageService) {
        this.engine = engine;
        this.storageService = storageService;
    }

    @PostMapping("/start")
    public void start(@RequestBody Map<String, Object> payload) {
        Map<String, String> config = extractConfigMap(payload);
        engine.start(config);
    }

    @PostMapping("/stop")
    public void stop() {
        engine.stop();
    }

    @GetMapping("/stats")
    public Map<String, Object> getStats() {
        return engine.getStats();
    }

    @GetMapping("/config")
    public Map<String, Object> getConfig() {
        return storageService.loadConfig();
    }

    @PostMapping("/config")
    public void saveConfig(@RequestBody Map<String, Object> config) {
        storageService.saveConfig(config);
    }

    private Map<String, String> extractConfigMap(Map<String, Object> payload) {
        if (payload == null) {
            return Collections.emptyMap();
        }
        Object rawConfig = payload.containsKey("config") ? payload.get("config") : payload;
        if (!(rawConfig instanceof Map<?, ?> rawMap)) {
            return Collections.emptyMap();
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
