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
package nl.prospectumict.mqbenchmarker.testsets;

import nl.prospectumict.mqbenchmarker.testsets.TestSetRepository.TestSet;
import nl.prospectumict.mqbenchmarker.testsets.TestSetRepository.TestSetFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestSetRepositoryTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void seedsSingleDefaultSteppedTestSetAndPersistsCustomChanges(@TempDir Path tempDir) {
        TestSetRepository repo = new TestSetRepository(mapper, tempDir.toString());

        List<TestSet> initial = repo.findAll();
        assertEquals(1, initial.size());
        assertEquals("ts-stepped-default", initial.getFirst().id());
        assertEquals("Stepped Benchmark (4 KB)", initial.getFirst().name());
        assertEquals("1, 5, 10, 20, 50, 100, 250, 500", initial.getFirst().sweepSteps());
        assertEquals(30, initial.getFirst().durationSec());
        assertTrue(Files.isRegularFile(tempDir.resolve("test-sets.json")));

        Map<String, Object> custom = new LinkedHashMap<>();
        custom.put("name", "Customer XML Stepped");
        custom.put("mode", "sweep");
        custom.put("sweepSteps", "50, 5, 20, 5, 1, 10");
        custom.put("warmupSec", 4);
        custom.put("durationSec", 15);
        custom.put("payloadSize", 8192);
        custom.put("role", "REQUESTER");
        custom.put("persistent", true);
        custom.put("txEnabled", true);

        TestSet saved = repo.save(custom);
        assertTrue(saved.id().startsWith("ts-"));
        assertEquals("1, 5, 10, 20, 50", saved.sweepSteps());
        assertEquals("REQUESTER", saved.role());
        assertTrue(saved.txEnabled());

        TestSetRepository reloadedRepo = new TestSetRepository(mapper, tempDir.toString());
        assertEquals(2, reloadedRepo.findAll().size());

        assertTrue(reloadedRepo.deleteById(saved.id()));
        assertFalse(reloadedRepo.deleteById(saved.id()));
        assertEquals(1, reloadedRepo.findAll().size());
    }

    @Test
    void mergesImportedTestSetsByNameAndRejectsInvalidPayloads(@TempDir Path tempDir) {
        TestSetRepository sourceRepo = new TestSetRepository(mapper, tempDir.resolve("src").toString());
        sourceRepo.save(Map.of(
                "name", "Nightly Failover Stepped",
                "mode", "sweep",
                "sweepSteps", "1, 10, 50, 250",
                "durationSec", 30,
                "payloadSize", 4096
        ));
        TestSetFile exported = sourceRepo.exportFile();

        TestSetRepository targetRepo = new TestSetRepository(mapper, tempDir.resolve("dst").toString());
        int importedCount = targetRepo.importPayload(Map.of(
                "schemaVersion", exported.schemaVersion(),
                "testSets", List.of(
                        Map.of(
                                "name", "Stepped Benchmark (4 KB)",
                                "mode", "sweep",
                                "sweepSteps", "1, 5, 10, 20, 50, 100",
                                "durationSec", 25,
                                "payloadSize", 2048
                        ),
                        Map.of(
                                "name", "Nightly Failover Stepped",
                                "mode", "sweep",
                                "sweepSteps", "1, 10, 50, 250",
                                "durationSec", 30,
                                "payloadSize", 4096
                        )
                )
        ));

        assertEquals(2, importedCount);
        List<TestSet> merged = targetRepo.findAll();
        assertEquals(2, merged.size());

        TestSet updatedDefault = merged.getFirst();
        assertEquals("ts-stepped-default", updatedDefault.id());
        assertEquals(2048, updatedDefault.payloadSize());
        assertEquals("1, 5, 10, 20, 50, 100", updatedDefault.sweepSteps());

        assertThrows(IllegalArgumentException.class, () -> targetRepo.save(Map.of("name", "   ")));
        assertThrows(IllegalArgumentException.class, () -> targetRepo.importPayload(List.of()));
    }
}
