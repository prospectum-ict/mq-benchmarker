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

import java.util.List;

/**
 * Neutral structural representation of an inspected XSD root element tree.
 */
public record XsdSchemaDescriptor(
        List<String> availableRoots,
        String selectedRoot,
        String targetNamespace,
        boolean elementFormQualified,
        boolean attributeFormQualified,
        ElementNode rootNode
) {

    public record AttributeNode(
            String name,
            String path,
            String xsdType,
            boolean required,
            boolean qualified,
            List<String> enumValues,
            String suggestedValue
    ) {}

    public record ElementNode(
            String name,
            String path,
            String xsdType,
            int minOccurs,
            int maxOccurs,          // -1 represents "unbounded"
            boolean qualified,
            boolean container,      // true if element contains child elements rather than text
            String choiceGroupId,   // non-null when element is a branch inside xs:choice
            List<String> enumValues,
            String suggestedValue,
            List<AttributeNode> attributes,
            List<ElementNode> children
    ) {
        public boolean required() {
            return minOccurs >= 1 && choiceGroupId == null;
        }

        public boolean repeatable() {
            return maxOccurs == -1 || maxOccurs > 1;
        }
    }
}
