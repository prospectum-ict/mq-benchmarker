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
package nl.prospectumict.mqbenchmarker.headers;

import nl.prospectumict.mqbenchmarker.headers.CompiledCustomHeaders.RenderedHeader;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig.HeaderRule;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CustomHeadersCompilerTest {

    @Test
    void rendersDynamicPlaceholdersAndStaticValuesCleanly() {
        CustomHeadersConfig cfg = new CustomHeadersConfig(true, List.of(
                new HeaderRule("messageId", "{{uuid}}", true),
                new HeaderRule("conversationId", "{{runId}}", true),
                new HeaderRule("traceparent", "{{traceparent}}", true),
                new HeaderRule("sequenceNumber", "msg-{{seq}}", true),
                new HeaderRule("sentAt", "{{timestamp}}", true),
                new HeaderRule("targetQueue", "{{destination}}", true),
                new HeaderRule("tenantId", "prospectum-acc", true),
                new HeaderRule("JMSXGroupID", "order-group-1", true),
                new HeaderRule("JMSType", "OrderCreated", true),
                new HeaderRule("disabledHeader", "should-not-appear", false)
        ));

        CompiledCustomHeaders compiled = CompiledCustomHeaders.compile(cfg, "run-abc-999");
        assertEquals(9, compiled.size());

        List<RenderedHeader> first = compiled.renderPreview("orders.inbound.1");
        List<RenderedHeader> second = compiled.renderPreview("orders.inbound.2");

        LinkedHashMap<String, String> map1 = toMap(first);
        LinkedHashMap<String, String> map2 = toMap(second);

        assertNotNull(UUID.fromString(map1.get("messageId")));
        assertNotEquals(map1.get("messageId"), map2.get("messageId"));
        assertEquals("run-abc-999", map1.get("conversationId"));
        assertTrue(map1.get("traceparent").matches("^00-[0-9a-f]{32}-[0-9a-f]{16}-01$"));
        assertEquals("msg-1", map1.get("sequenceNumber"));
        assertEquals("msg-2", map2.get("sequenceNumber"));
        assertDoesNotThrow(() -> Instant.parse(map1.get("sentAt")));
        assertEquals("orders.inbound.1", map1.get("targetQueue"));
        assertEquals("orders.inbound.2", map2.get("targetQueue"));
        assertEquals("prospectum-acc", map1.get("tenantId"));
        assertEquals("order-group-1", map1.get("JMSXGroupID"));
        assertEquals("OrderCreated", map1.get("JMSType"));
        assertFalse(map1.containsKey("disabledHeader"));
    }

    @Test
    void rejectsHyphensAndReservedJmsSystemHeaderNames() {
        CustomHeadersConfig hyphenCfg = new CustomHeadersConfig(true, List.of(
                new HeaderRule("X-Tenant-Id", "acme", true)
        ));
        assertThrows(IllegalArgumentException.class,
                () -> CompiledCustomHeaders.compile(hyphenCfg, "run-1"));

        CustomHeadersConfig reservedCfg = new CustomHeadersConfig(true, List.of(
                new HeaderRule("JMSExpiration", "1000", true)
        ));
        assertThrows(IllegalArgumentException.class,
                () -> CompiledCustomHeaders.compile(reservedCfg, "run-1"));
    }

    private static LinkedHashMap<String, String> toMap(List<RenderedHeader> headers) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (RenderedHeader h : headers) {
            out.put(h.name(), h.value());
        }
        return out;
    }
}
