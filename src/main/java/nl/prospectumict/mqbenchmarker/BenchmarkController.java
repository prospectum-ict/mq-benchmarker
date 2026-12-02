package nl.prospectumict.mqbenchmarker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/benchmark")
public class BenchmarkController {

    private final BenchmarkEngine engine;
    private final ConfigStorageService storageService;
    private final WorkerClientService workerService;
    private final String appRole;

    public BenchmarkController(
            BenchmarkEngine engine,
            ConfigStorageService storageService,
            WorkerClientService workerService,
            @Value("${app.role:${APP_ROLE:STANDALONE}}") String appRole) {
        this.engine = engine;
        this.storageService = storageService;
        this.workerService = workerService;
        this.appRole = appRole.trim().toUpperCase(Locale.ROOT);
    }

    private boolean isParentRole() {
        return "PARENT".equals(appRole) || "COORDINATOR".equals(appRole);
    }

    @PostMapping("/start")
    public void start(@RequestBody Map<String, Object> payload) {
        Map<String, String> config = extractConfigMap(payload);
        if (isParentRole()) {
            List<String> children = extractChildren(payload.get("children"));
            workerService.startAllWorkers(children, config);
        } else {
            engine.start(config);
        }
    }

    @PostMapping("/stop")
    public void stop(@RequestBody(required = false) Map<String, Object> payload) {
        if (isParentRole() && payload != null && payload.containsKey("children")) {
            List<String> children = extractChildren(payload.get("children"));
            workerService.stopAllWorkers(children);
        } else {
            engine.stop();
        }
    }

    @GetMapping("/stats")
    public Map<String, Object> getStats(@RequestParam(required = false) List<String> children) {
        if (isParentRole() && children != null && !children.isEmpty()) {
            return workerService.aggregateStats(children);
        }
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

    private List<String> extractChildren(Object rawChildren) {
        if (!(rawChildren instanceof List<?> list)) {
            return Collections.emptyList();
        }
        List<String> children = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                String trimmed = String.valueOf(item).trim();
                if (!trimmed.isEmpty()) {
                    children.add(trimmed);
                }
            }
        }
        return children;
    }
}
