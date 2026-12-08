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
package nl.prospectumict.mqbenchmarker.envelope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistable user configuration for XSD-driven XML payload generation.
 */
public record XmlEnvelopeConfig(
        boolean enabled,
        String xsdContent,
        String rootElement,
        JmsPayloadFormat jmsFormat,
        List<FieldRule> fieldRules
) {

    public enum JmsPayloadFormat {
        TEXT_MESSAGE,
        BYTES_MESSAGE
    }

    public record FieldRule(
            String path,
            boolean enabled,
            String valueTemplate,
            boolean mirrorToJmsProperty,
            String jmsPropertyName
    ) {
        public static FieldRule enabled(String path, String valueTemplate) {
            return new FieldRule(path, true, valueTemplate, false, null);
        }

        public static FieldRule mirrored(String path, String valueTemplate, String jmsPropertyName) {
            return new FieldRule(path, true, valueTemplate, true, jmsPropertyName);
        }

        public static FieldRule disabled(String path) {
            return new FieldRule(path, false, "", false, null);
        }
    }

    /**
     * Returns a copy of this configuration with the provided rules merged by path.
     */
    public XmlEnvelopeConfig withRules(List<FieldRule> overrides) {
        Map<String, FieldRule> merged = new LinkedHashMap<>();
        if (fieldRules != null) {
            for (FieldRule existing : fieldRules) {
                merged.put(existing.path(), existing);
            }
        }
        for (FieldRule override : overrides) {
            merged.put(override.path(), override);
        }
        return new XmlEnvelopeConfig(enabled, xsdContent, rootElement, jmsFormat, List.copyOf(merged.values()));
    }
}
