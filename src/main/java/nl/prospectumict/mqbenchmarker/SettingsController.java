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
package nl.prospectumict.mqbenchmarker;

import jakarta.servlet.http.HttpServletRequest;
import nl.prospectumict.mqbenchmarker.security.BrokerHostGuard;
import nl.prospectumict.mqbenchmarker.security.SecurityAuditLogger;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final ConfigStorageService storageService;
    private final BrokerHostGuard brokerHostGuard;
    private final SecurityAuditLogger auditLogger;

    public SettingsController(
            ConfigStorageService storageService,
            BrokerHostGuard brokerHostGuard,
            SecurityAuditLogger auditLogger) {
        this.storageService = storageService;
        this.brokerHostGuard = brokerHostGuard;
        this.auditLogger = auditLogger;
    }

    @GetMapping
    public Map<String, Object> getSettings() {
        return storageService.getPublicSettings();
    }

    @PostMapping("/auth-profiles")
    public ResponseEntity<Object> saveAuthProfile(
            @RequestBody Map<String, Object> payload,
            HttpServletRequest request) {

        String id = extractString(payload, "id");
        String name = extractString(payload, "name");
        String username = extractString(payload, "username");
        String auditTarget = (name.isEmpty() ? "unnamed" : name)
                + " (user=" + (username.isEmpty() ? "empty" : username) + ")";

        try {
            Object savedState = storageService.saveAuthProfile(payload);
            auditLogger.logEvent("AUTH_PROFILE_SAVE", request, auditTarget,
                    id.isEmpty() ? "CREATED" : "UPDATED");
            return ResponseEntity.ok(savedState);
        } catch (ConfigurationCorruptException cce) {
            String reason = Objects.requireNonNullElse(cce.getMessage(), "Configuration is locked.");
            auditLogger.logEvent("AUTH_PROFILE_SAVE", request, auditTarget, "REJECTED:" + reason);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", reason));
        } catch (IllegalArgumentException e) {
            String reason = Objects.requireNonNullElse(e.getMessage(), "Invalid Auth Profile.");
            auditLogger.logEvent("AUTH_PROFILE_SAVE", request, auditTarget, "REJECTED:" + reason);
            return ResponseEntity.badRequest().body(Map.of("error", reason));
        }
    }

    @DeleteMapping("/auth-profiles/{id}")
    public ResponseEntity<Object> deleteAuthProfile(
            @PathVariable("id") String id,
            HttpServletRequest request) {

        boolean deleted = storageService.deleteAuthProfile(id);
        if (!deleted) {
            auditLogger.logEvent("AUTH_PROFILE_DELETE", request, id, "REJECTED:IN_USE");
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "This Auth Profile is still linked to one or more Broker Profiles."));
        }
        auditLogger.logEvent("AUTH_PROFILE_DELETE", request, id, "DELETED");
        return ResponseEntity.ok(storageService.getPublicSettings());
    }

    @PostMapping("/broker-profiles")
    public ResponseEntity<Object> saveBrokerProfile(
            @RequestBody Map<String, Object> payload,
            HttpServletRequest request) {

        String id = extractString(payload, "id");
        String name = extractString(payload, "name");
        String rawUrl = extractString(payload, "brokerUrl");
        String extraNodes = extractNestedString(payload, "uriTuning", "additionalNodes");
        String customParams = extractNestedString(payload, "uriTuning", "customParams");

        String maskedUrl = ConnectionUriBuilder.maskSecrets(rawUrl);
        String auditTarget = (name.isEmpty() ? "unnamed" : name) + " (" + maskedUrl + ")";

        try {
            brokerHostGuard.validateBrokerProfile(rawUrl, extraNodes, customParams);
            Object savedState = storageService.saveBrokerProfile(payload);
            auditLogger.logEvent("BROKER_PROFILE_SAVE", request, auditTarget,
                    id.isEmpty() ? "CREATED" : "UPDATED");
            return ResponseEntity.ok(savedState);
        } catch (ConfigurationCorruptException cce) {
            String reason = Objects.requireNonNullElse(cce.getMessage(), "Configuration is locked.");
            auditLogger.logEvent("BROKER_PROFILE_SAVE", request, auditTarget, "REJECTED:" + reason);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", reason));
        } catch (SecurityException secEx) {
            String reason = Objects.requireNonNullElse(secEx.getMessage(), "Blocked broker URI.");
            auditLogger.logEvent("BROKER_PROFILE_SAVE", request, auditTarget, "BLOCKED:" + reason);
            return ResponseEntity.badRequest().body(Map.of("error", reason));
        } catch (IllegalArgumentException e) {
            String reason = Objects.requireNonNullElse(e.getMessage(), "Invalid Broker Profile.");
            auditLogger.logEvent("BROKER_PROFILE_SAVE", request, auditTarget, "REJECTED:" + reason);
            return ResponseEntity.badRequest().body(Map.of("error", reason));
        }
    }

    @DeleteMapping("/broker-profiles/{id}")
    public Map<String, Object> deleteBrokerProfile(
            @PathVariable("id") String id,
            HttpServletRequest request) {

        storageService.deleteBrokerProfile(id);
        auditLogger.logEvent("BROKER_PROFILE_DELETE", request, id, "DELETED");
        return storageService.getPublicSettings();
    }

    private static String extractString(Map<?, ?> map, String key) {
        if (map == null) {
            return "";
        }
        Object val = map.get(key);
        return val != null ? String.valueOf(val).trim() : "";
    }

    private static String extractNestedString(Map<?, ?> root, String nestedKey, String fieldKey) {
        if (root == null) {
            return "";
        }
        Object nested = root.get(nestedKey);
        if (nested instanceof Map<?, ?> nestedMap) {
            return extractString(nestedMap, fieldKey);
        }
        return "";
    }
}
