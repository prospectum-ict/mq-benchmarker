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
package nl.prospectumict.mqbenchmarker.reports;

import nl.prospectumict.mqbenchmarker.reports.RunReport.RunIndexEntry;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/runs")
public class RunReportController {

    public record DeleteRunResponse(boolean deleted, String runId) {}

    private final RunReportRepository repository;

    public RunReportController(RunReportRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<RunIndexEntry> listRuns() {
        return repository.findAllIndexEntries();
    }

    @GetMapping("/{runId}")
    public ResponseEntity<RunReport> getRun(@PathVariable String runId) {
        return repository.findById(runId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping(value = "/{runId}/csv", produces = "text/csv")
    public ResponseEntity<String> exportCsv(@PathVariable String runId) {
        return repository.findById(runId)
                .map(report -> ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                "attachment; filename=\"mq-benchmark-" + report.runId() + ".csv\"")
                        .header(HttpHeaders.CONTENT_TYPE, "text/csv; charset=UTF-8")
                        .body(repository.formatStepsAsCsv(report)))
                    .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{runId}")
    public ResponseEntity<DeleteRunResponse> deleteRun(@PathVariable String runId) {
        boolean deleted = repository.deleteById(runId);
        if (!deleted) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(new DeleteRunResponse(true, runId));
    }
}
