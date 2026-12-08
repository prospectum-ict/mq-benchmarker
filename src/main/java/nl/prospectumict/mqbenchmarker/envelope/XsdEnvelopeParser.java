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

import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.FieldRule;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.JmsPayloadFormat;
import nl.prospectumict.mqbenchmarker.envelope.XsdSchemaDescriptor.AttributeNode;
import nl.prospectumict.mqbenchmarker.envelope.XsdSchemaDescriptor.ElementNode;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Parses arbitrary user-supplied XSD schemas safely (XXE-hardened) into a neutral
 * {@link XsdSchemaDescriptor} and generates sensible initial {@link XmlEnvelopeConfig} rules.
 */
public final class XsdEnvelopeParser {

    private static final String XSD_NS = XMLConstants.W3C_XML_SCHEMA_NS_URI;
    private static final int MAX_XSD_CHARS = 512 * 1024;
    private static final int MAX_TREE_DEPTH = 16;

    public XsdSchemaDescriptor parse(String xsdContent) {
        return parse(xsdContent, null);
    }

    public XsdSchemaDescriptor parse(String xsdContent, String preferredRootElement) {
        if (xsdContent == null || xsdContent.isBlank()) {
            throw new IllegalArgumentException("XSD content must not be empty.");
        }
        if (xsdContent.length() > MAX_XSD_CHARS) {
            throw new IllegalArgumentException("XSD exceeds maximum allowed size of " + MAX_XSD_CHARS + " characters.");
        }

        Document doc = parseSecureXml(xsdContent);
        Element schemaEl = doc.getDocumentElement();
        if (schemaEl == null || !isXsdTag(schemaEl, "schema")) {
            throw new IllegalArgumentException("Root XML element must be an XML Schema <schema> declaration.");
        }

        String targetNs = emptyToNull(schemaEl.getAttribute("targetNamespace"));
        boolean elementQualified = "qualified".equals(schemaEl.getAttribute("elementFormDefault"));
        boolean attributeQualified = "qualified".equals(schemaEl.getAttribute("attributeFormDefault"));

        SchemaIndex index = indexTopLevelDeclarations(schemaEl, targetNs != null, elementQualified, attributeQualified);
        if (index.globalElements.isEmpty()) {
            throw new IllegalArgumentException("XSD does not define any global root <element> declarations.");
        }

        List<String> availableRoots = List.copyOf(index.globalElements.keySet());
        String selectedRoot = (preferredRootElement != null && index.globalElements.containsKey(preferredRootElement))
                ? preferredRootElement
                : availableRoots.getFirst();

        Element rootDecl = index.globalElements.get(selectedRoot);
        ElementNode rootNode = index.buildElementNode(
                rootDecl,
                "",
                1,
                1,
                index.hasTargetNamespace,
                null,
                0,
                new HashSet<>()
        );

        return new XsdSchemaDescriptor(
                availableRoots,
                selectedRoot,
                targetNs,
                elementQualified,
                attributeQualified,
                rootNode
        );
    }

    /**
     * Generates an out-of-the-box configuration enabling required fields (plus the primary
     * payload body field if present) while keeping optional fields pre-populated but disabled.
     */
    public XmlEnvelopeConfig buildDefaultConfig(String xsdContent) {
        XsdSchemaDescriptor descriptor = parse(xsdContent);
        return buildDefaultConfig(descriptor, xsdContent);
    }

    public XmlEnvelopeConfig buildDefaultConfig(XsdSchemaDescriptor descriptor, String xsdContent) {
        List<FieldRule> rules = new ArrayList<>();
        Set<String> activatedChoices = new HashSet<>();
        collectDefaultRules(descriptor.rootNode(), true, 0, activatedChoices, rules);
        return new XmlEnvelopeConfig(
                true,
                xsdContent,
                descriptor.selectedRoot(),
                JmsPayloadFormat.TEXT_MESSAGE,
                List.copyOf(rules)
        );
    }

    private void collectDefaultRules(
            ElementNode node,
            boolean ancestorsActive,
            int depth,
            Set<String> activatedChoices,
            List<FieldRule> out
    ) {
        boolean nodeActive;
        if (node.choiceGroupId() != null) {
            nodeActive = ancestorsActive && activatedChoices.add(node.choiceGroupId());
        } else if (node.minOccurs() >= 1) {
            nodeActive = ancestorsActive;
        } else {
            // Enable a top-level optional payload/body element by default so Message Size works immediately
            nodeActive = ancestorsActive && depth == 1 && "{{payload}}".equals(node.suggestedValue());
        }

        for (AttributeNode attr : node.attributes()) {
            boolean attrEnabled = nodeActive && attr.required();
            out.add(new FieldRule(attr.path(), attrEnabled, attr.suggestedValue(), false, null));
        }

        if (node.container()) {
            for (ElementNode child : node.children()) {
                collectDefaultRules(child, nodeActive, depth + 1, activatedChoices, out);
            }
        } else {
            out.add(new FieldRule(node.path(), nodeActive, node.suggestedValue(), false, null));
        }
    }

    private static Document parseSecureXml(String xml) {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            DocumentBuilder builder = dbf.newDocumentBuilder();
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse XSD schema safely: " + e.getMessage(), e);
        }
    }

    private static SchemaIndex indexTopLevelDeclarations(
            Element schemaEl,
            boolean hasTargetNs,
            boolean elementQualified,
            boolean attributeQualified
    ) {
        Map<String, Element> globalElements = new LinkedHashMap<>();
        Map<String, Element> complexTypes = new LinkedHashMap<>();
        Map<String, Element> simpleTypes = new LinkedHashMap<>();
        Map<String, Element> groups = new LinkedHashMap<>();

        NodeList children = schemaEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && XSD_NS.equals(el.getNamespaceURI())) {
                String name = emptyToNull(el.getAttribute("name"));
                if (name == null) {
                    continue;
                }
                switch (el.getLocalName()) {
                    case "element" -> globalElements.put(name, el);
                    case "complexType" -> complexTypes.put(name, el);
                    case "simpleType" -> simpleTypes.put(name, el);
                    case "group" -> groups.put(name, el);
                    default -> { /* ignore annotations/imports */ }
                }
            }
        }
        return new SchemaIndex(hasTargetNs, elementQualified, attributeQualified, globalElements, complexTypes, simpleTypes, groups);
    }

    private static final class SchemaIndex {
        private final boolean hasTargetNamespace;
        private final boolean elementFormQualified;
        private final boolean attributeFormQualified;
        private final Map<String, Element> globalElements;
        private final Map<String, Element> namedComplexTypes;
        private final Map<String, Element> namedSimpleTypes;
        private final Map<String, Element> namedGroups;
        private final AtomicInteger choiceSequence = new AtomicInteger();

        private SchemaIndex(
                boolean hasTargetNamespace,
                boolean elementFormQualified,
                boolean attributeFormQualified,
                Map<String, Element> globalElements,
                Map<String, Element> namedComplexTypes,
                Map<String, Element> namedSimpleTypes,
                Map<String, Element> namedGroups
        ) {
            this.hasTargetNamespace = hasTargetNamespace;
            this.elementFormQualified = elementFormQualified;
            this.attributeFormQualified = attributeFormQualified;
            this.globalElements = globalElements;
            this.namedComplexTypes = namedComplexTypes;
            this.namedSimpleTypes = namedSimpleTypes;
            this.namedGroups = namedGroups;
        }

        private ElementNode buildElementNode(
                Element elDecl,
                String parentPath,
                int minOccurs,
                int maxOccurs,
                boolean qualified,
                String choiceGroupId,
                int depth,
                Set<String> activeTypes
        ) {
            String name = elDecl.getAttribute("name");
            String path = parentPath + "/" + name;

            if (depth > MAX_TREE_DEPTH) {
                return new ElementNode(name, path, "xs:string", minOccurs, maxOccurs, qualified, false,
                        choiceGroupId, List.of(), "bench-value", List.of(), List.of());
            }

            String fixedOrDefault = firstNonEmpty(elDecl.getAttribute("fixed"), elDecl.getAttribute("default"));

            // 1. Inline complexType
            Element inlineComplex = firstDirectXsdChild(elDecl, "complexType");
            if (inlineComplex != null) {
                ComplexExpansion exp = expandComplexType(inlineComplex, path, depth, activeTypes);
                String suggested = fixedOrDefault != null ? fixedOrDefault
                        : suggestValue(name, exp.xsdType(), exp.enumValues(), depth);
                return new ElementNode(name, path, exp.xsdType(), minOccurs, maxOccurs, qualified, exp.container(),
                        choiceGroupId, exp.enumValues(), suggested, exp.attributes(), exp.children());
            }

            // 2. Inline simpleType
            Element inlineSimple = firstDirectXsdChild(elDecl, "simpleType");
            if (inlineSimple != null) {
                List<String> enums = new ArrayList<>();
                String baseType = extractSimpleType(inlineSimple, enums, new HashSet<>());
                String suggested = fixedOrDefault != null ? fixedOrDefault
                        : suggestValue(name, baseType, enums, depth);
                return new ElementNode(name, path, baseType, minOccurs, maxOccurs, qualified, false,
                        choiceGroupId, List.copyOf(enums), suggested, List.of(), List.of());
            }

            // 3. Named type attribute
            String rawType = emptyToNull(elDecl.getAttribute("type"));
            if (rawType != null) {
                String localType = stripPrefix(rawType);
                if (namedComplexTypes.containsKey(localType)) {
                    if (!activeTypes.add(localType)) {
                        // Break cyclic type recursion cleanly
                        return new ElementNode(name, path, "complex", 0, maxOccurs, qualified, true,
                                choiceGroupId, List.of(), "", List.of(), List.of());
                    }
                    try {
                        ComplexExpansion exp = expandComplexType(namedComplexTypes.get(localType), path, depth, activeTypes);
                        String suggested = fixedOrDefault != null ? fixedOrDefault
                                : suggestValue(name, exp.xsdType(), exp.enumValues(), depth);
                        return new ElementNode(name, path, exp.xsdType(), minOccurs, maxOccurs, qualified, exp.container(),
                                choiceGroupId, exp.enumValues(), suggested, exp.attributes(), exp.children());
                    } finally {
                        activeTypes.remove(localType);
                    }
                }

                List<String> enums = new ArrayList<>();
                String normalizedType = resolveSimpleBaseType(rawType, enums);
                String suggested = fixedOrDefault != null ? fixedOrDefault
                        : suggestValue(name, normalizedType, enums, depth);
                return new ElementNode(name, path, normalizedType, minOccurs, maxOccurs, qualified, false,
                        choiceGroupId, List.copyOf(enums), suggested, List.of(), List.of());
            }

            // Fallback untyped element (xs:anyType treated as string leaf)
            String suggested = fixedOrDefault != null ? fixedOrDefault : suggestValue(name, "xs:string", List.of(), depth);
            return new ElementNode(name, path, "xs:string", minOccurs, maxOccurs, qualified, false,
                    choiceGroupId, List.of(), suggested, List.of(), List.of());
        }

        private ComplexExpansion expandComplexType(
                Element complexTypeEl,
                String path,
                int depth,
                Set<String> activeTypes
        ) {
            Element simpleContent = firstDirectXsdChild(complexTypeEl, "simpleContent");
            if (simpleContent != null) {
                Element extOrRest = firstDirectXsdChild(simpleContent, "extension");
                if (extOrRest == null) {
                    extOrRest = firstDirectXsdChild(simpleContent, "restriction");
                }
                List<String> enums = new ArrayList<>();
                List<AttributeNode> attrs = new ArrayList<>();
                String baseType = "xs:string";
                if (extOrRest != null) {
                    baseType = resolveSimpleBaseType(extOrRest.getAttribute("base"), enums);
                    collectEnumerations(extOrRest, enums);
                    collectAttributes(extOrRest, path, attrs);
                }
                return new ComplexExpansion(false, baseType, List.copyOf(enums), List.copyOf(attrs), List.of());
            }

            Element complexContent = firstDirectXsdChild(complexTypeEl, "complexContent");
            if (complexContent != null) {
                Element extOrRest = firstDirectXsdChild(complexContent, "extension");
                if (extOrRest == null) {
                    extOrRest = firstDirectXsdChild(complexContent, "restriction");
                }
                List<AttributeNode> attrs = new ArrayList<>();
                List<ElementNode> children = new ArrayList<>();
                if (extOrRest != null) {
                    String baseName = stripPrefix(extOrRest.getAttribute("base"));
                    Element baseComplex = namedComplexTypes.get(baseName);
                    if (baseComplex != null && activeTypes.add(baseName)) {
                        try {
                            ComplexExpansion baseExp = expandComplexType(baseComplex, path, depth + 1, activeTypes);
                            attrs.addAll(baseExp.attributes());
                            children.addAll(baseExp.children());
                        } finally {
                            activeTypes.remove(baseName);
                        }
                    }
                    collectCompositors(extOrRest, path, null, depth + 1, activeTypes, children);
                    collectAttributes(extOrRest, path, attrs);
                }
                return new ComplexExpansion(true, "complex", List.of(), List.copyOf(attrs), List.copyOf(children));
            }

            List<AttributeNode> attrs = new ArrayList<>();
            List<ElementNode> children = new ArrayList<>();
            collectCompositors(complexTypeEl, path, null, depth + 1, activeTypes, children);
            collectAttributes(complexTypeEl, path, attrs);
            return new ComplexExpansion(true, "complex", List.of(), List.copyOf(attrs), List.copyOf(children));
        }

        private void collectCompositors(
                Element parent,
                String path,
                String inheritedChoiceId,
                int depth,
                Set<String> activeTypes,
                List<ElementNode> out
        ) {
            NodeList nodes = parent.getChildNodes();
            for (int i = 0; i < nodes.getLength(); i++) {
                if (!(nodes.item(i) instanceof Element child) || !XSD_NS.equals(child.getNamespaceURI())) {
                    continue;
                }
                switch (child.getLocalName()) {
                    case "sequence", "all" ->
                            collectCompositors(child, path, inheritedChoiceId, depth, activeTypes, out);
                    case "choice" -> {
                        boolean optionalChoice = parseMinOccurs(child.getAttribute("minOccurs")) == 0;
                        String choiceId = optionalChoice ? "opt-choice-" + choiceSequence.incrementAndGet()
                                : "req-choice-" + choiceSequence.incrementAndGet();
                        collectCompositors(child, path, optionalChoice ? "opt:" + choiceId : choiceId, depth, activeTypes, out);
                    }
                    case "group" -> {
                        String ref = emptyToNull(child.getAttribute("ref"));
                        if (ref != null) {
                            Element groupDecl = namedGroups.get(stripPrefix(ref));
                            if (groupDecl != null) {
                                collectCompositors(groupDecl, path, inheritedChoiceId, depth + 1, activeTypes, out);
                            }
                        }
                    }
                    case "element" -> {
                        int min = parseMinOccurs(child.getAttribute("minOccurs"));
                        int max = parseMaxOccurs(child.getAttribute("maxOccurs"));
                        String choiceId = (inheritedChoiceId != null && inheritedChoiceId.startsWith("opt:"))
                                ? null
                                : inheritedChoiceId;
                        if (inheritedChoiceId != null && inheritedChoiceId.startsWith("opt:")) {
                            min = 0;
                        }

                        String ref = emptyToNull(child.getAttribute("ref"));
                        if (ref != null) {
                            Element targetDecl = globalElements.get(stripPrefix(ref));
                            if (targetDecl != null) {
                                out.add(buildElementNode(targetDecl, path, min, max, hasTargetNamespace, choiceId, depth, activeTypes));
                            }
                        } else {
                            boolean qualified = resolveElementQualification(child);
                            out.add(buildElementNode(child, path, min, max, qualified, choiceId, depth, activeTypes));
                        }
                    }
                    default -> { /* skip non-particle tags */ }
                }
            }
        }

        private void collectAttributes(Element parent, String elementPath, List<AttributeNode> out) {
            NodeList nodes = parent.getChildNodes();
            for (int i = 0; i < nodes.getLength(); i++) {
                if (!(nodes.item(i) instanceof Element child) || !isXsdTag(child, "attribute")) {
                    continue;
                }
                String use = child.getAttribute("use");
                if ("prohibited".equals(use)) {
                    continue;
                }
                String name = emptyToNull(child.getAttribute("name"));
                if (name == null) {
                    continue;
                }
                boolean required = "required".equals(use);
                String form = emptyToNull(child.getAttribute("form"));
                boolean qualified = form != null
                        ? "qualified".equals(form)
                        : (attributeFormQualified && hasTargetNamespace);

                List<String> enums = new ArrayList<>();
                String typeAttr = emptyToNull(child.getAttribute("type"));
                String xsdType = "xs:string";
                Element inlineSimple = firstDirectXsdChild(child, "simpleType");
                if (inlineSimple != null) {
                    xsdType = extractSimpleType(inlineSimple, enums, new HashSet<>());
                } else if (typeAttr != null) {
                    xsdType = resolveSimpleBaseType(typeAttr, enums);
                }

                String fixedOrDefault = firstNonEmpty(child.getAttribute("fixed"), child.getAttribute("default"));
                String suggested = fixedOrDefault != null
                        ? fixedOrDefault
                        : suggestValue(name, xsdType, enums, 2);

                out.add(new AttributeNode(
                        name,
                        elementPath + "/@" + name,
                        xsdType,
                        required,
                        qualified,
                        List.copyOf(enums),
                        suggested
                ));
            }
        }

        private boolean resolveElementQualification(Element localElement) {
            if (!hasTargetNamespace) {
                return false;
            }
            String form = emptyToNull(localElement.getAttribute("form"));
            return form != null ? "qualified".equals(form) : elementFormQualified;
        }

        private String resolveSimpleBaseType(String rawType, List<String> enumsOut) {
            if (rawType == null || rawType.isBlank()) {
                return "xs:string";
            }
            String local = stripPrefix(rawType);
            Element namedSimple = namedSimpleTypes.get(local);
            if (namedSimple != null) {
                return extractSimpleType(namedSimple, enumsOut, new HashSet<>(Set.of(local)));
            }
            return "xs:" + local;
        }

        private String extractSimpleType(Element simpleTypeEl, List<String> enumsOut, Set<String> visited) {
            Element restriction = firstDirectXsdChild(simpleTypeEl, "restriction");
            if (restriction == null) {
                return "xs:string";
            }
            collectEnumerations(restriction, enumsOut);
            String base = emptyToNull(restriction.getAttribute("base"));
            if (base == null) {
                return "xs:string";
            }
            String localBase = stripPrefix(base);
            Element parentSimple = namedSimpleTypes.get(localBase);
            if (parentSimple != null && visited.add(localBase)) {
                return extractSimpleType(parentSimple, enumsOut, visited);
            }
            return "xs:" + localBase;
        }
    }

    private record ComplexExpansion(
            boolean container,
            String xsdType,
            List<String> enumValues,
            List<AttributeNode> attributes,
            List<ElementNode> children
    ) {}

    private static void collectEnumerations(Element restrictionEl, List<String> enumsOut) {
        NodeList children = restrictionEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && isXsdTag(el, "enumeration")) {
                String val = el.getAttribute("value");
                if (!enumsOut.contains(val)) {
                    enumsOut.add(val);
                }
            }
        }
    }

    private static String suggestValue(String elementName, String xsdType, List<String> enums, int depth) {
        if (!enums.isEmpty()) {
            return enums.getFirst();
        }
        String lowerName = elementName.toLowerCase(Locale.ROOT);
        return switch (xsdType) {
            case "xs:dateTime" -> "{{timestamp}}";
            case "xs:date" -> "{{date}}";
            case "xs:boolean" -> "false";
            case "xs:positiveInteger", "xs:nonNegativeInteger", "xs:unsignedInt", "xs:unsignedLong",
                 "xs:unsignedShort", "xs:int", "xs:integer", "xs:long", "xs:short", "xs:byte",
                 "xs:decimal", "xs:float", "xs:double" ->
                    (lowerName.contains("seq") || lowerName.contains("sequence")) ? "{{seq}}" : "1";
            default -> {
                if (lowerName.equals("body") || lowerName.equals("payload") || lowerName.equals("content")) {
                    yield "{{payload}}";
                }
                if (lowerName.contains("conversation") || lowerName.contains("conversatie")
                        || lowerName.contains("correlation") || lowerName.contains("correlatie")
                        || lowerName.contains("trace")) {
                    yield "{{runId}}";
                }
                if (lowerName.endsWith("id") || lowerName.endsWith("uuid") || lowerName.endsWith("guid")) {
                    yield "{{uuid}}";
                }
                if (lowerName.contains("address") || lowerName.contains("adres")
                        || lowerName.contains("destination") || lowerName.contains("queue")
                        || lowerName.contains("endpoint")) {
                    yield "{{destination}}";
                }
                if (lowerName.contains("sender") || lowerName.contains("source")
                        || lowerName.contains("afzender") || lowerName.contains("producer")) {
                    yield "mq-benchmarker";
                }
                yield depth == 0 ? "" : "bench-value";
            }
        };
    }

    private static int parseMinOccurs(String raw) {
        return (raw == null || raw.isBlank()) ? 1 : Integer.parseInt(raw.trim());
    }

    private static int parseMaxOccurs(String raw) {
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        return "unbounded".equals(raw.trim()) ? -1 : Integer.parseInt(raw.trim());
    }

    private static Element firstDirectXsdChild(Element parent, String localName) {
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node n = nodes.item(i);
            if (n instanceof Element el && isXsdTag(el, localName)) {
                return el;
            }
        }
        return null;
    }

    private static boolean isXsdTag(Element el, String localName) {
        return XSD_NS.equals(el.getNamespaceURI()) && localName.equals(el.getLocalName());
    }

    private static String stripPrefix(String qName) {
        int idx = qName.indexOf(':');
        return idx >= 0 ? qName.substring(idx + 1) : qName;
    }

    private static String emptyToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }
}
