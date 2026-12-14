/*
 * Copyright 2026 Prospectum ICT B.V.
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
package nl.prospectumict.mqbenchmarker.driver.plugin;

import nl.prospectumict.mqbenchmarker.BenchmarkEngine;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.EngineLifecycleState;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@RestController
@RequestMapping("/api/drivers")
public class DriverPluginController {

    private final DriverPluginManager pluginManager;
    private final BenchmarkEngine benchmarkEngine;

    public DriverPluginController(DriverPluginManager pluginManager, BenchmarkEngine benchmarkEngine) {
        this.pluginManager = pluginManager;
        this.benchmarkEngine = benchmarkEngine;
    }

    @GetMapping
    public Map<String, Object> getDriverCatalogState() {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("setupCompleted", pluginManager.isSetupCompleted());
        res.put("locked", pluginManager.isDriversLocked());
        res.put("drivers", pluginManager.listDriverStatuses());
        return res;
    }

    @PostMapping("/{driverId}/install")
    public ResponseEntity<Object> installFromMaven(@PathVariable String driverId, Principal principal) {
        ResponseEntity<Object> busy = checkEngineIdleOrConflict();
        if (busy != null) {
            return busy;
        }
        try {
            String actor = principal != null ? principal.getName() : "admin";
            return ResponseEntity.ok(pluginManager.downloadAndActivate(driverId, actor));
        } catch (SecurityException se) {
            return mapSecurityException(se);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return badRequest(ex, "Invalid driver install request.");
        } catch (Exception e) {
            String reason = Objects.requireNonNullElse(e.getMessage(), "Artifact download failed.");
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", reason));
        }
    }

    @PostMapping("/{driverId}/upload")
    public ResponseEntity<Object> uploadJar(
            @PathVariable String driverId,
            @RequestParam("fileName") String expectedFileName,
            @RequestParam("file") MultipartFile file,
            Principal principal) {
        ResponseEntity<Object> busy = checkEngineIdleOrConflict();
        if (busy != null) {
            return busy;
        }
        try (InputStream in = file.getInputStream()) {
            String actor = principal != null ? principal.getName() : "admin";
            return ResponseEntity.ok(pluginManager.uploadArtifactJar(driverId, expectedFileName, in, actor));
        } catch (SecurityException se) {
            return mapSecurityException(se);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return badRequest(ex, "Invalid driver upload request.");
        } catch (Exception e) {
            String reason = Objects.requireNonNullElse(e.getMessage(), "Failed to store driver JAR.");
            return ResponseEntity.internalServerError().body(Map.of("error", reason));
        }
    }

    @PostMapping("/{driverId}/toggle")
    public ResponseEntity<Object> toggleEnabled(
            @PathVariable String driverId,
            @RequestBody Map<String, Object> body) {
        ResponseEntity<Object> busy = checkEngineIdleOrConflict();
        if (busy != null) {
            return busy;
        }
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", "true")));
        boolean markSetupDone = Boolean.parseBoolean(String.valueOf(body.getOrDefault("setupCompleted", "true")));
        try {
            return ResponseEntity.ok(pluginManager.setDriverEnabled(driverId, enabled, markSetupDone));
        } catch (SecurityException se) {
            return mapSecurityException(se);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            return badRequest(ex, "Unable to toggle driver state.");
        }
    }

    @PostMapping("/setup-complete")
    public ResponseEntity<Object> completeSetupWizard(@RequestBody Map<String, Object> body) {
        ResponseEntity<Object> busy = checkEngineIdleOrConflict();
        if (busy != null) {
            return busy;
        }
        Set<String> enabledBuiltIns = new LinkedHashSet<>();
        if (body != null && body.get("enabledBuiltInIds") instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    enabledBuiltIns.add(String.valueOf(item));
                }
            }
        }
        try {
            pluginManager.completeInitialSetup(enabledBuiltIns);
            return ResponseEntity.ok(getDriverCatalogState());
        } catch (SecurityException se) {
            return mapSecurityException(se);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return badRequest(ex, "Unable to complete driver setup.");
        }
    }

    @DeleteMapping("/{driverId}")
    public ResponseEntity<Object> uninstallDriver(@PathVariable String driverId) {
        ResponseEntity<Object> busy = checkEngineIdleOrConflict();
        if (busy != null) {
            return busy;
        }
        try {
            return ResponseEntity.ok(pluginManager.uninstallDriver(driverId));
        } catch (SecurityException se) {
            return mapSecurityException(se);
        } catch (Exception e) {
            return badRequest(e, "Unable to uninstall driver.");
        }
    }

    private ResponseEntity<Object> checkEngineIdleOrConflict() {
        if (benchmarkEngine.getLifecycleState() != EngineLifecycleState.IDLE) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Stop the active benchmark before modifying drivers."));
        }
        return null;
    }

    private ResponseEntity<Object> mapSecurityException(SecurityException se) {
        String reason = Objects.requireNonNullElse(se.getMessage(), "Driver operation denied by security policy.");
        HttpStatus status = pluginManager.isDriversLocked() ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(Map.of("error", reason));
    }

    private static ResponseEntity<Object> badRequest(Exception ex, String fallback) {
        String reason = Objects.requireNonNullElse(ex.getMessage(), fallback);
        return ResponseEntity.badRequest().body(Map.of("error", reason));
    }
}
