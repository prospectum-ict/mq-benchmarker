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
package nl.prospectumict.mqbenchmarker.reports;

import jakarta.servlet.http.HttpServletRequest;
import nl.prospectumict.mqbenchmarker.reports.RunReport.RunIndexEntry;
import nl.prospectumict.mqbenchmarker.security.SecurityAuditLogger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/runs")
public class RunReportController {

    private static final int MAX_BULK_DELETE_BATCH = 500;

    public record DeleteRunResponse(boolean deleted, String runId) {}

    public record BulkDeleteRequest(List<String> runIds) {}

    public record BulkDeleteResponse(int requestedCount, int deletedCount, List<String> deletedRunIds) {}

    private final RunReportRepository repository;
    private final SecurityAuditLogger auditLogger;

    /** Single-arg constructor retained for standalone controller tests. */
    public RunReportController(RunReportRepository repository) {
        this(repository, null);
    }

    @Autowired
    public RunReportController(RunReportRepository repository, SecurityAuditLogger auditLogger) {
        this.repository = repository;
        this.auditLogger = auditLogger;
    }

    @GetMapping
    public List<RunIndexEntry> listRuns() {
        return repository.findAllIndexEntries();
    }

    @GetMapping("/{runId}")
    public ResponseEntity<RunReport> getRun(@PathVariable String runId) {
        try {
            return repository.findById(runId)
                    .map(ResponseEntity::ok)
                    .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().build();
        }
    }

    @GetMapping(value = "/{runId}/csv", produces = "text/csv")
    public ResponseEntity<String> exportCsv(@PathVariable String runId) {
        try {
            return repository.findById(runId)
                    .map(report -> ResponseEntity.ok()
                            .header(HttpHeaders.CONTENT_DISPOSITION,
                                    "attachment; filename=\"mq-benchmark-" + report.runId() + ".csv\"")
                            .header(HttpHeaders.CONTENT_TYPE, "text/csv; charset=UTF-8")
                            .body(repository.formatStepsAsCsv(report)))
                    .orElseGet(() -> ResponseEntity.notFound().build());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().build();
        }
    }

    public ResponseEntity<DeleteRunResponse> deleteRun(String runId) {
        return deleteRun(runId, null);
    }

    @DeleteMapping("/{runId}")
    public ResponseEntity<DeleteRunResponse> deleteRun(
            @PathVariable String runId,
            HttpServletRequest request) {
        try {
            boolean deleted = repository.deleteById(runId);
            if (!deleted) {
                return ResponseEntity.notFound().build();
            }
            if (auditLogger != null && request != null) {
                auditLogger.logEvent("RUN_REPORT_DELETE", request, runId, "DELETED");
            }
            return ResponseEntity.ok(new DeleteRunResponse(true, runId));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().build();
        }
    }

    public ResponseEntity<Object> bulkDeleteRuns(BulkDeleteRequest payload) {
        return bulkDeleteRuns(payload, null);
    }

    @PostMapping("/bulk-delete")
    public ResponseEntity<Object> bulkDeleteRuns(
            @RequestBody(required = false) BulkDeleteRequest payload,
            HttpServletRequest request) {
        List<String> requestedIds = (payload != null && payload.runIds() != null)
                ? payload.runIds()
                : List.of();

        if (requestedIds.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "At least one runId is required."));
        }
        if (requestedIds.size() > MAX_BULK_DELETE_BATCH) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "Bulk delete exceeds maximum batch size of " + MAX_BULK_DELETE_BATCH + "."));
        }

        try {
            List<String> deletedIds = repository.deleteByIds(requestedIds);
            if (auditLogger != null && request != null) {
                auditLogger.logEvent(
                        "RUN_REPORT_BULK_DELETE",
                        request,
                        "count=" + deletedIds.size(),
                        "DELETED");
            }
            return ResponseEntity.ok(new BulkDeleteResponse(
                    requestedIds.size(),
                    deletedIds.size(),
                    deletedIds
            ));
        } catch (IllegalArgumentException ex) {
            if (auditLogger != null && request != null) {
                auditLogger.logEvent("RUN_REPORT_BULK_DELETE", request, "invalid-run-id", "REJECTED");
            }
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid runId format in bulk delete request."));
        }
    }
}
