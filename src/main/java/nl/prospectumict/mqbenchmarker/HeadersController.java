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
package nl.prospectumict.mqbenchmarker;

import nl.prospectumict.mqbenchmarker.headers.CompiledCustomHeaders;
import nl.prospectumict.mqbenchmarker.headers.CompiledCustomHeaders.RenderedHeader;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/benchmark/headers")
public class HeadersController {

    private final ConfigStorageService storageService;

    public HeadersController(ConfigStorageService storageService) {
        this.storageService = storageService;
    }

    @GetMapping
    public Map<String, Object> getCurrentHeaders() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("config", storageService.getCustomHeadersConfig());
        return response;
    }

    @PostMapping("/preview")
    public Map<String, Object> previewHeaders(@RequestBody Map<String, Object> payload) {
        Object rawConfig = (payload != null && payload.containsKey("config")) ? payload.get("config") : payload;
        CustomHeadersConfig parsed = storageService.parseCustomHeadersConfig(rawConfig);

        String destination = (payload != null && payload.get("destination") != null)
                ? String.valueOf(payload.get("destination")).trim()
                : "benchmark.q.1";
        if (destination.isEmpty()) {
            destination = "benchmark.q.1";
        }

        // Force-enable during preview so active header rows can be tested before toggling master switch
        CustomHeadersConfig previewTarget = new CustomHeadersConfig(true, parsed.headers());
        String sampleRunId = "run-" + UUID.randomUUID().toString().substring(0, 8);
        CompiledCustomHeaders compiled = CompiledCustomHeaders.compile(previewTarget, sampleRunId);
        List<RenderedHeader> rendered = compiled.renderPreview(destination);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("headers", rendered);
        response.put("count", rendered.size());
        return response;
    }

    @PostMapping("/save")
    public Map<String, Object> saveOrganizationHeaders(@RequestBody Map<String, Object> payload) {
        CustomHeadersConfig incoming = storageService.parseCustomHeadersConfig(payload);

        // Validate all active header names against Jakarta JMS identifier rules before persisting
        CompiledCustomHeaders.compile(new CustomHeadersConfig(true, incoming.headers()), "validate");

        CustomHeadersConfig saved = storageService.saveCustomHeadersConfig(incoming);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("saved", true);
        response.put("config", saved);
        return response;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> handleIllegalArgument(IllegalArgumentException e) {
        String msg = (e.getMessage() != null && !e.getMessage().isBlank())
                ? e.getMessage()
                : "Invalid custom JMS headers configuration.";
        return Map.of("error", msg);
    }
}
