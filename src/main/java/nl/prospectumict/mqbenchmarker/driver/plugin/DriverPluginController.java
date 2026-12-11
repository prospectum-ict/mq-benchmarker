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
package nl.prospectumict.mqbenchmarker.driver.plugin;

import nl.prospectumict.mqbenchmarker.BenchmarkEngine;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.DriverStatusView;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.InputStream;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
    public DriverStatusView installFromMaven(@PathVariable String driverId, Principal principal) {
        ensureEngineIdle();
        try {
            String actor = principal != null ? principal.getName() : "admin";
            return pluginManager.downloadAndActivate(driverId, actor);
        } catch (SecurityException se) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, se.getMessage(), se);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    @PostMapping("/{driverId}/upload")
    public DriverStatusView uploadJar(
            @PathVariable String driverId,
            @RequestParam("fileName") String expectedFileName,
            @RequestParam("file") MultipartFile file,
            Principal principal) {
        ensureEngineIdle();
        try (InputStream in = file.getInputStream()) {
            String actor = principal != null ? principal.getName() : "admin";
            return pluginManager.uploadArtifactJar(driverId, expectedFileName, in, actor);
        } catch (SecurityException se) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, se.getMessage(), se);
        } catch (IllegalArgumentException iae) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, iae.getMessage(), iae);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    @PostMapping("/{driverId}/toggle")
    public DriverStatusView toggleEnabled(
            @PathVariable String driverId,
            @RequestBody Map<String, Object> body) {
        ensureEngineIdle();
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", "true")));
        boolean markSetupDone = Boolean.parseBoolean(String.valueOf(body.getOrDefault("setupCompleted", "true")));
        try {
            return pluginManager.setDriverEnabled(driverId, enabled, markSetupDone);
        } catch (SecurityException se) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, se.getMessage(), se);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @PostMapping("/setup-complete")
    public Map<String, Object> completeSetupWizard(@RequestBody Map<String, Object> body) {
        ensureEngineIdle();
        Set<String> enabledBuiltIns = new LinkedHashSet<>();
        if (body.get("enabledBuiltInIds") instanceof List<?> list) {
            list.forEach(item -> enabledBuiltIns.add(String.valueOf(item)));
        }
        pluginManager.completeInitialSetup(enabledBuiltIns);
        return getDriverCatalogState();
    }

    @DeleteMapping("/{driverId}")
    public DriverStatusView uninstallDriver(@PathVariable String driverId) {
        ensureEngineIdle();
        try {
            return pluginManager.uninstallDriver(driverId);
        } catch (SecurityException se) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, se.getMessage(), se);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    private void ensureEngineIdle() {
        Map<String, Object> stats = benchmarkEngine.getStats();
        boolean busy = Boolean.TRUE.equals(stats.get("running"))
                || Boolean.TRUE.equals(stats.get("purging"))
                || Boolean.TRUE.equals(stats.get("stopping"));
        if (busy) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Stop the active benchmark before modifying drivers.");
        }
    }
}
