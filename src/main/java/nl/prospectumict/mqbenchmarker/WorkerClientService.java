package nl.prospectumict.mqbenchmarker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class WorkerClientService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WorkerClientService.class);
    private static final ParameterizedTypeReference<java.util.Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;
    private final ExecutorService virtualThreadExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public WorkerClientService(
            @Value("${app.worker.username:${app.security.username:${APP_ADMIN_USER:admin}}}") String workerUsername,
            @Value("${app.worker.password:${app.security.password:${APP_ADMIN_PASS:benchmark}}}") String workerPassword) {

        HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(3));

        this.restClient = RestClient.builder()
            .requestFactory(requestFactory)
            .defaultHeaders(headers -> headers.setBasicAuth(workerUsername, workerPassword))
            .build();
    }

    public void startAllWorkers(List<String> childUrls, Map<String, String> config) {
        for (String baseUrl : validWorkerUrls(childUrls)) {
            CompletableFuture.runAsync(() -> {
                try {
                    restClient.post()
                        .uri(baseUrl + "/api/benchmark/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(config)
                        .retrieve()
                        .toBodilessEntity();
                    log.info("Started worker at {}", baseUrl);
                } catch (Exception e) {
                    log.error("Failed to start worker at {}: {}", baseUrl, e.getMessage());
                }
            }, virtualThreadExecutor);
        }
    }

    public void stopAllWorkers(List<String> childUrls) {
        for (String baseUrl : validWorkerUrls(childUrls)) {
            CompletableFuture.runAsync(() -> {
                try {
                    restClient.post()
                        .uri(baseUrl + "/api/benchmark/stop")
                        .retrieve()
                        .toBodilessEntity();
                    log.info("Stopped worker at {}", baseUrl);
                } catch (Exception e) {
                    log.error("Failed to stop worker at {}: {}", baseUrl, e.getMessage());
                }
            }, virtualThreadExecutor);
        }
    }

    public Map<String, Object> aggregateStats(List<String> childUrls) {
        List<CompletableFuture<java.util.Map<String, Object>>> futures = new ArrayList<>();
        for (String baseUrl : validWorkerUrls(childUrls)) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    java.util.Map<String, Object> response = restClient.get()
                        .uri(baseUrl + "/api/benchmark/stats")
                        .retrieve()
                        .body(MAP_TYPE);
                    return (response != null) ? response : Collections.<String, Object>emptyMap();
                } catch (Exception e) {
                    log.debug("Stats poll failed for worker {}: {}", baseUrl, e.getMessage());
                    return Collections.<String, Object>emptyMap();
                }
            }, virtualThreadExecutor));
        }

        List<java.util.Map<String, Object>> results = new ArrayList<>();
        for (CompletableFuture<java.util.Map<String, Object>> future : futures) {
            java.util.Map<String, Object> res = future.join();
            if (res != null && !res.isEmpty()) {
                results.add(res);
            }
        }

        long totalProduced = 0L;
        long totalConsumed = 0L;
        long totalProducedRate = 0L;
        long totalConsumedRate = 0L;
        boolean anyRunning = false;
        boolean anyStopping = false;
        List<String> combinedLogs = new ArrayList<>();

        for (Map<String, Object> s : results) {
            totalProduced += toLong(s.get("produced"));
            totalConsumed += toLong(s.get("consumed"));
            totalProducedRate += toLong(s.get("producedRate"));
            totalConsumedRate += toLong(s.get("consumedRate"));
            if (Boolean.TRUE.equals(s.get("running"))) anyRunning = true;
            if (Boolean.TRUE.equals(s.get("stopping"))) anyStopping = true;

            if (s.get("logs") instanceof List<?> logs && !logs.isEmpty()) {
                combinedLogs.add(String.valueOf(logs.get(logs.size() - 1)));
            }
        }

        return Map.of(
            "running", anyRunning,
            "stopping", anyStopping,
            "activeChildren", results.size(),
            "produced", totalProduced,
            "consumed", totalConsumed,
            "producedRate", totalProducedRate,
            "consumedRate", totalConsumedRate,
            "logs", combinedLogs
        );
    }

    private List<String> validWorkerUrls(List<String> rawUrls) {
        if (rawUrls == null || rawUrls.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> valid = new ArrayList<>();
        for (String rawUrl : rawUrls) {
            if (rawUrl == null || rawUrl.isBlank()) {
                continue;
            }
            private String normalizeUrl(String rawUrl) {
                if (rawUrl == null) {
                    return "";
                }
                String trimmed = rawUrl.trim();
                int end = trimmed.length();
                while (end > 0 && trimmed.charAt(end - 1) == '/') {
                    end--;
                }
                return trimmed.substring(0, end);
            }
            String cleanUrl = trimmed.substring(0, end);
            try {
                URI uri = URI.create(trimmed);
                String scheme = uri.getScheme();
                if (scheme == null
                        || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
                        || uri.getHost() == null) {
                    log.warn("Ignoring invalid worker URL: {}", rawUrl);
                    continue;
                }
                valid.add(trimmed);
            } catch (IllegalArgumentException e) {
                log.warn("Ignoring malformed worker URL {}: {}", rawUrl, e.getMessage());
            }
        }
        return valid;
    }

    private long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return 0L;
    }

    @Override
    public void close() {
        virtualThreadExecutor.close();
    }
}
