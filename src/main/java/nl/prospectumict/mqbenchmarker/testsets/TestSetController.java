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
package nl.prospectumict.mqbenchmarker.testsets;

import nl.prospectumict.mqbenchmarker.ConfigurationCorruptException;
import nl.prospectumict.mqbenchmarker.testsets.TestSetRepository.TestSet;
import nl.prospectumict.mqbenchmarker.testsets.TestSetRepository.TestSetFile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/test-sets")
public class TestSetController {

    private final TestSetRepository repository;

    public TestSetController(TestSetRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<TestSet> listTestSets() {
        return repository.findAll();
    }

    @PostMapping
    public ResponseEntity<Object> saveTestSet(@RequestBody Map<String, Object> payload) {
        try {
            TestSet saved = repository.save(payload);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("saved", saved);
            res.put("testSets", repository.findAll());
            return ResponseEntity.ok(res);
        } catch (ConfigurationCorruptException cce) {
            String msg = Objects.requireNonNullElse(cce.getMessage(), "Test Sets file is locked.");
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", msg));
        } catch (IllegalArgumentException ex) {
            String msg = Objects.requireNonNullElse(ex.getMessage(), "Invalid Test Set");
            return ResponseEntity.badRequest().body(Map.of("error", msg));
        } catch (IllegalStateException ex) {
            String msg = Objects.requireNonNullElse(ex.getMessage(), "Failed to save Test Set");
            return ResponseEntity.internalServerError().body(Map.of("error", msg));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Object> deleteTestSet(@PathVariable("id") String id) {
        try {
            boolean deleted = repository.deleteById(id);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("deleted", deleted);
            res.put("testSets", repository.findAll());
            return ResponseEntity.ok(res);
        } catch (ConfigurationCorruptException cce) {
            String msg = Objects.requireNonNullElse(cce.getMessage(), "Test Sets file is locked.");
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", msg));
        }
    }

    @GetMapping(value = "/export", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TestSetFile> exportTestSets() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"mq-benchmarker-test-sets.json\"")
                .body(repository.exportFile());
    }

    @PostMapping("/import")
    public ResponseEntity<Object> importTestSets(@RequestBody Object payload) {
        try {
            int count = repository.importPayload(payload);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("importedCount", count);
            res.put("testSets", repository.findAll());
            return ResponseEntity.ok(res);
        } catch (ConfigurationCorruptException cce) {
            String msg = Objects.requireNonNullElse(cce.getMessage(), "Test Sets file is locked.");
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", msg));
        } catch (IllegalArgumentException ex) {
            String msg = Objects.requireNonNullElse(ex.getMessage(), "Invalid Test Sets JSON");
            return ResponseEntity.badRequest().body(Map.of("error", msg));
        } catch (IllegalStateException ex) {
            String msg = Objects.requireNonNullElse(ex.getMessage(), "Failed to import Test Sets");
            return ResponseEntity.internalServerError().body(Map.of("error", msg));
        }
    }
}
