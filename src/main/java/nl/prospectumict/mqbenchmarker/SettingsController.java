package nl.prospectumict.mqbenchmarker;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final ConfigStorageService storageService;

    public SettingsController(ConfigStorageService storageService) {
        this.storageService = storageService;
    }

    @GetMapping
    public Map<String, Object> getSettings() {
        return storageService.getPublicSettings();
    }

    @PostMapping("/auth-profiles")
    public ResponseEntity<?> saveAuthProfile(@RequestBody Map<String, Object> payload) {
        try {
            return ResponseEntity.ok(storageService.saveAuthProfile(payload));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/auth-profiles/{id}")
    public ResponseEntity<?> deleteAuthProfile(@PathVariable("id") String id) {
        boolean deleted = storageService.deleteAuthProfile(id);
        if (!deleted) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "This Auth Profile is still linked to one or more Broker Profiles."));
        }
        return ResponseEntity.ok(storageService.getPublicSettings());
    }

    @PostMapping("/broker-profiles")
    public ResponseEntity<?> saveBrokerProfile(@RequestBody Map<String, Object> payload) {
        try {
            return ResponseEntity.ok(storageService.saveBrokerProfile(payload));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/broker-profiles/{id}")
    public Map<String, Object> deleteBrokerProfile(@PathVariable("id") String id) {
        storageService.deleteBrokerProfile(id);
        return storageService.getPublicSettings();
    }
}
