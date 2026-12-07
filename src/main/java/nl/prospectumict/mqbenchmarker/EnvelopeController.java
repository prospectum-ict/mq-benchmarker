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

import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope;
import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope.RenderedEnvelope;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.FieldRule;
import nl.prospectumict.mqbenchmarker.envelope.XsdEnvelopeParser;
import nl.prospectumict.mqbenchmarker.envelope.XsdSchemaDescriptor;
import nl.prospectumict.mqbenchmarker.envelope.XsdSchemaDescriptor.AttributeNode;
import nl.prospectumict.mqbenchmarker.envelope.XsdSchemaDescriptor.ElementNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import javax.xml.XMLConstants;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/benchmark/envelope")
public class EnvelopeController {

    private static final int MAX_PREVIEW_SIZE_BYTES = 262_144;

    private final ConfigStorageService storageService;
    private final XsdEnvelopeParser xsdParser = new XsdEnvelopeParser();

    public EnvelopeController(ConfigStorageService storageService) {
        this.storageService = storageService;
    }

    @GetMapping
    public Map<String, Object> getCurrentEnvelope() {
        XmlEnvelopeConfig config = storageService.getXmlEnvelopeConfig();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("config", config);

        if (config.xsdContent() != null && !config.xsdContent().isBlank()) {
            try {
                XsdSchemaDescriptor schema = xsdParser.parse(config.xsdContent(), config.rootElement());
                response.put("schema", schema);
            } catch (Exception e) {
                response.put("parseWarning", e.getMessage());
            }
        }
        return response;
    }

    @PostMapping("/inspect")
    public Map<String, Object> inspectXsd(@RequestBody Map<String, Object> payload) {
        String xsdContent = payload != null && payload.get("xsdContent") != null
                ? String.valueOf(payload.get("xsdContent"))
                : "";
        String preferredRoot = payload != null && payload.get("rootElement") != null
                ? String.valueOf(payload.get("rootElement")).trim()
                : null;
        if (preferredRoot != null && preferredRoot.isEmpty()) {
            preferredRoot = null;
        }

        XsdSchemaDescriptor schema = xsdParser.parse(xsdContent, preferredRoot);
        XmlEnvelopeConfig defaults = xsdParser.buildDefaultConfig(schema, xsdContent);

        XmlEnvelopeConfig mergedConfig = defaults;
        if (payload != null && payload.get("existingConfig") instanceof Map<?, ?> existingRaw) {
            XmlEnvelopeConfig existing = storageService.parseXmlEnvelopeConfig(existingRaw);
            mergedConfig = mergeMatchingRules(schema, defaults, existing);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema", schema);
        response.put("config", mergedConfig);
        return response;
    }

    @PostMapping("/preview")
    public Map<String, Object> previewEnvelope(@RequestBody Map<String, Object> payload) {
        Object rawConfig = (payload != null && payload.containsKey("config")) ? payload.get("config") : payload;
        XmlEnvelopeConfig config = storageService.parseXmlEnvelopeConfig(rawConfig);

        int requestedSize = parsePreviewSize(payload != null ? payload.get("payloadSize") : null, 1024);
        String destination = (payload != null && payload.get("destination") != null)
                ? String.valueOf(payload.get("destination")).trim()
                : "benchmark.q.1";
        if (destination.isEmpty()) {
            destination = "benchmark.q.1";
        }

        XsdSchemaDescriptor schema = xsdParser.parse(config.xsdContent(), config.rootElement());
        String sampleRunId = "preview-" + UUID.randomUUID().toString().substring(0, 8);
        CompiledXmlEnvelope compiled = CompiledXmlEnvelope.compile(schema, config, sampleRunId, requestedSize);
        RenderedEnvelope rendered = compiled.render(destination);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("xmlPayload", rendered.xmlPayload());
        response.put("prettyXml", prettyPrintXml(rendered.xmlPayload()));
        response.put("jmsProperties", rendered.jmsProperties());
        response.put("utf8ByteLength", rendered.toUtf8Bytes().length);

        String validationError = validateAgainstXsd(config.xsdContent(), rendered.xmlPayload());
        response.put("xsdValid", validationError == null);
        if (validationError != null) {
            response.put("validationError", validationError);
        }
        return response;
    }

    @PostMapping("/save")
    public Map<String, Object> saveEnvelope(@RequestBody Map<String, Object> payload) {
        XmlEnvelopeConfig incoming = storageService.parseXmlEnvelopeConfig(payload);
        XsdSchemaDescriptor schema = null;
        if (incoming.xsdContent() != null && !incoming.xsdContent().isBlank()) {
            schema = xsdParser.parse(incoming.xsdContent(), incoming.rootElement());
        } else if (incoming.enabled()) {
            throw new IllegalArgumentException("Provide an XSD schema before enabling the custom XML envelope.");
        }

        XmlEnvelopeConfig saved = storageService.saveXmlEnvelopeConfig(incoming);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("saved", true);
        response.put("config", saved);
        if (schema != null) {
            response.put("schema", schema);
        }
        return response;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, Object> handleIllegalArgument(IllegalArgumentException e) {
        String msg = (e.getMessage() != null && !e.getMessage().isBlank())
                ? e.getMessage()
                : "Invalid XSD envelope configuration.";
        return Map.of("error", msg);
    }

    private XmlEnvelopeConfig mergeMatchingRules(
            XsdSchemaDescriptor schema,
            XmlEnvelopeConfig defaults,
            XmlEnvelopeConfig existing
    ) {
        Set<String> validSchemaPaths = new HashSet<>();
        Map<String, FieldRule> merged = new LinkedHashMap<>();
        for (FieldRule rule : defaults.fieldRules()) {
            validSchemaPaths.add(rule.path());
            merged.put(rule.path(), rule);
        }

        Set<String> requiredPaths = new HashSet<>();
        collectRequiredLeafAndAttrPaths(schema.rootNode(), true, requiredPaths);

        for (FieldRule oldRule : existing.fieldRules()) {
            String normalizedPath = oldRule.path().replaceAll("\\[\\d+]", "");
            if (validSchemaPaths.contains(normalizedPath)) {
                boolean mustEnable = requiredPaths.contains(oldRule.path());
                merged.put(oldRule.path(), new FieldRule(
                        oldRule.path(),
                        mustEnable || oldRule.enabled(),
                        oldRule.valueTemplate(),
                        oldRule.mirrorToJmsProperty(),
                        oldRule.jmsPropertyName()
                ));
            }
        }

        return new XmlEnvelopeConfig(
                existing.enabled(),
                defaults.xsdContent(),
                schema.selectedRoot(),
                existing.jmsFormat(),
                List.copyOf(merged.values())
        );
    }

    private void collectRequiredLeafAndAttrPaths(ElementNode node, boolean parentRequired, Set<String> out) {
        boolean nodeRequired = parentRequired && node.required();
        if (nodeRequired) {
            for (AttributeNode attr : node.attributes()) {
                if (attr.required()) {
                    out.add(attr.path());
                }
            }
            if (!node.container()) {
                out.add(node.path());
            }
        }
        for (ElementNode child : node.children()) {
            collectRequiredLeafAndAttrPaths(child, nodeRequired, out);
        }
    }

    private String validateAgainstXsd(String xsdContent, String xmlContent) {
        try {
            SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            Schema schema = factory.newSchema(new StreamSource(new StringReader(xsdContent)));
            Validator validator = schema.newValidator();
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            validator.validate(new StreamSource(new StringReader(xmlContent)));
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    private String prettyPrintXml(String rawXml) {
        try {
            TransformerFactory tf = TransformerFactory.newInstance();
            tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");

            Transformer transformer = tf.newTransformer();
            transformer.setOutputProperty(OutputKeys.INDENT, "yes");
            transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");

            StringWriter writer = new StringWriter(rawXml.length() + 128);
            transformer.transform(new StreamSource(new StringReader(rawXml)), new StreamResult(writer));
            return writer.toString();
        } catch (Exception e) {
            return rawXml;
        }
    }

    private int parsePreviewSize(Object raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(String.valueOf(raw).trim());
            return Math.max(1, Math.min(MAX_PREVIEW_SIZE_BYTES, parsed));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
