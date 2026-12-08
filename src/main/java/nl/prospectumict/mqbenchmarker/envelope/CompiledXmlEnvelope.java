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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe, pre-compiled XML envelope generator designed for high-throughput worker loops.
 * All static tags, namespaces, {{runId}}, and {{payload}} padding are folded into contiguous
 * String segments once before the benchmark run starts.
 */
public final class CompiledXmlEnvelope {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile(
            "\\{\\{\\s*(uuid|runId|seq|timestamp|date|epochMs|destination|payload)\\s*}}"
    );

    private static final DateTimeFormatter XSD_DATETIME_FMT =
            new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final char[] PAYLOAD_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private static final Set<String> RESERVED_JMS_IDENTIFIERS = Set.of(
            "NULL", "TRUE", "FALSE", "NOT", "AND", "OR", "BETWEEN", "LIKE", "IN", "IS", "ESCAPE"
    );

    private final JmsPayloadFormat jmsFormat;
    private final Segment[] xmlSegments;
    private final MirroredPropertySpec[] mirroredProperties;
    private final int estimatedCharCapacity;
    private final int uuidSlotCount;
    private final boolean usesSeq;
    private final boolean usesTime;
    private final AtomicLong sequenceCounter = new AtomicLong(0L);

    private volatile CachedTime cachedTime = CachedTime.of(System.currentTimeMillis());

    public record JmsProperty(String name, String value) {}

    public record RenderedEnvelope(String xmlPayload, List<JmsProperty> jmsProperties) {
        public byte[] toUtf8Bytes() {
            return xmlPayload.getBytes(StandardCharsets.UTF_8);
        }
    }

    private CompiledXmlEnvelope(
            JmsPayloadFormat jmsFormat,
            Segment[] xmlSegments,
            MirroredPropertySpec[] mirroredProperties,
            int estimatedCharCapacity,
            int uuidSlotCount,
            boolean usesSeq,
            boolean usesTime
    ) {
        this.jmsFormat = jmsFormat;
        this.xmlSegments = xmlSegments;
        this.mirroredProperties = mirroredProperties;
        this.estimatedCharCapacity = estimatedCharCapacity;
        this.uuidSlotCount = uuidSlotCount;
        this.usesSeq = usesSeq;
        this.usesTime = usesTime;
    }

    public JmsPayloadFormat jmsFormat() {
        return jmsFormat;
    }

    public static CompiledXmlEnvelope compile(
            XsdSchemaDescriptor schema,
            XmlEnvelopeConfig config,
            String runId,
            int targetMessageSizeBytes
    ) {
        String effectiveRunId = (runId == null || runId.isBlank()) ? nextFastUuidString() : runId;
        Map<String, FieldRule> rules = new LinkedHashMap<>();
        if (config.fieldRules() != null) {
            for (FieldRule rule : config.fieldRules()) {
                rules.put(rule.path(), rule);
            }
        }

        boolean useDefaultNs = schema.targetNamespace() != null && allElementsQualified(schema.rootNode());
        boolean usePrefixedNs = schema.targetNamespace() != null && !useDefaultNs;

        CompileContext ctx = new CompileContext(rules, effectiveRunId, useDefaultNs, usePrefixedNs, schema.targetNamespace());
        List<RawToken> rawTokens = new ArrayList<>();
        rawTokens.add(new RawToken.Static("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"));

        List<RawToken> rootTokens = ctx.compileElement(schema.rootNode(), schema.rootNode().path(), true, true);
        rawTokens.addAll(rootTokens);

        // Compute static + dynamic byte overhead to size {{payload}} accurately
        int overheadBytes = 0;
        int payloadTokenCount = 0;
        for (RawToken token : rawTokens) {
            switch (token) {
                case RawToken.Static s -> overheadBytes += s.text().getBytes(StandardCharsets.UTF_8).length;
                case RawToken.Dynamic d -> {
                    if (d.type() == PlaceholderType.PAYLOAD) {
                        payloadTokenCount++;
                    } else {
                        overheadBytes += d.type().estimatedBytes;
                    }
                }
            }
        }

        String payloadPadding = "";
        if (payloadTokenCount > 0 && targetMessageSizeBytes > overheadBytes) {
            int perSlotBytes = (targetMessageSizeBytes - overheadBytes) / payloadTokenCount;
            payloadPadding = buildAsciiPayload(perSlotBytes);
        }

        // Fold {{payload}} into static text and merge adjacent Static tokens
        List<Segment> mergedSegments = foldAndMergeSegments(rawTokens, payloadPadding);
        int estimatedChars = Math.max(256, Math.max(targetMessageSizeBytes, overheadBytes + 64));

        return new CompiledXmlEnvelope(
                config.jmsFormat() != null ? config.jmsFormat() : JmsPayloadFormat.TEXT_MESSAGE,
                mergedSegments.toArray(Segment[]::new),
                ctx.mirroredSpecs.toArray(MirroredPropertySpec[]::new),
                estimatedChars,
                ctx.uuidSlotSequence,
                ctx.usesSeq,
                ctx.usesTime
        );
    }

    /**
     * Hot-path per-message renderer. Lock-free and allocation-minimal.
     */
    public RenderedEnvelope render(String destination) {
        String safeDest = destination != null ? destination : "";
        long seq = usesSeq ? sequenceCounter.incrementAndGet() : 0L;
        CachedTime time = usesTime ? resolveCachedTime() : null;

        boolean hasMirrored = mirroredProperties.length > 0;
        String[] sharedUuids = (hasMirrored && uuidSlotCount > 0) ? new String[uuidSlotCount] : null;
        if (sharedUuids != null) {
            for (int i = 0; i < sharedUuids.length; i++) {
                sharedUuids[i] = nextFastUuidString();
            }
        }

        StringBuilder sb = new StringBuilder(estimatedCharCapacity);
        for (Segment segment : xmlSegments) {
            switch (segment) {
                case Segment.StaticText s -> sb.append(s.text());
                case Segment.DynamicSlot d -> appendDynamicXmlValue(sb, d, safeDest, seq, time, sharedUuids);
            }
        }

        if (!hasMirrored) {
            return new RenderedEnvelope(sb.toString(), List.of());
        }

        List<JmsProperty> props = new ArrayList<>(mirroredProperties.length);
        for (MirroredPropertySpec spec : mirroredProperties) {
            props.add(new JmsProperty(spec.propertyName(), spec.renderRaw(safeDest, seq, time, sharedUuids, payloadFromSegments())));
        }
        return new RenderedEnvelope(sb.toString(), props);
    }

    private String payloadFromSegments() {
        return "";
    }

    private void appendDynamicXmlValue(
            StringBuilder sb,
            Segment.DynamicSlot slot,
            String destination,
            long seq,
            CachedTime time,
            String[] sharedUuids
    ) {
        switch (slot.type()) {
            case UUID -> {
                if (sharedUuids != null) {
                    sb.append(sharedUuids[slot.uuidSlot()]);
                } else {
                    appendFastUuid(sb);
                }
            }
            case SEQ -> sb.append(seq);
            case TIMESTAMP -> sb.append(time.isoDateTime);
            case DATE -> sb.append(time.isoDate);
            case EPOCH_MS -> sb.append(time.epochMillis);
            case DESTINATION -> appendXmlEscaped(sb, destination);
            case PAYLOAD -> { /* already folded at compile time */ }
        }
    }

    private CachedTime resolveCachedTime() {
        long now = System.currentTimeMillis();
        CachedTime current = this.cachedTime;
        if (current.epochMillis == now) {
            return current;
        }
        CachedTime updated = CachedTime.of(now);
        this.cachedTime = updated;
        return updated;
    }

    private record CachedTime(long epochMillis, String isoDateTime, String isoDate) {
        static CachedTime of(long epochMillis) {
            String dt = XSD_DATETIME_FMT.format(Instant.ofEpochMilli(epochMillis));
            return new CachedTime(epochMillis, dt, dt.substring(0, 10));
        }
    }

    private enum PlaceholderType {
        UUID(36),
        SEQ(8),
        TIMESTAMP(24),
        DATE(10),
        EPOCH_MS(13),
        DESTINATION(24),
        PAYLOAD(0);

        final int estimatedBytes;

        PlaceholderType(int estimatedBytes) {
            this.estimatedBytes = estimatedBytes;
        }
    }

    private sealed interface RawToken {
        record Static(String text) implements RawToken {}
        record Dynamic(PlaceholderType type, int uuidSlot) implements RawToken {}
    }

    private sealed interface Segment {
        record StaticText(String text) implements Segment {}
        record DynamicSlot(PlaceholderType type, int uuidSlot) implements Segment {}
    }

    private record MirroredPropertySpec(String propertyName, List<RawToken> rawTokens) {
        String renderRaw(String destination, long seq, CachedTime time, String[] sharedUuids, String fallbackPayload) {
            if (rawTokens.size() == 1 && rawTokens.getFirst() instanceof RawToken.Static s) {
                return s.text();
            }
            StringBuilder sb = new StringBuilder(48);
            for (RawToken token : rawTokens) {
                switch (token) {
                    case RawToken.Static s -> sb.append(s.text());
                    case RawToken.Dynamic d -> {
                        switch (d.type()) {
                            case UUID -> {
                                if (sharedUuids != null) {
                                    sb.append(sharedUuids[d.uuidSlot()]);
                                } else {
                                    appendFastUuid(sb);
                                }
                            }
                            case SEQ -> sb.append(seq);
                            case TIMESTAMP -> sb.append(time.isoDateTime);
                            case DATE -> sb.append(time.isoDate);
                            case EPOCH_MS -> sb.append(time.epochMillis);
                            case DESTINATION -> sb.append(destination);
                            case PAYLOAD -> sb.append(fallbackPayload);
                        }
                    }
                }
            }
            return sb.toString();
        }
    }

    private static final class CompileContext {
        private final Map<String, FieldRule> rules;
        private final String runId;
        private final boolean useDefaultNs;
        private final boolean usePrefixedNs;
        private final String targetNamespace;
        private final List<MirroredPropertySpec> mirroredSpecs = new ArrayList<>();
        private int uuidSlotSequence = 0;
        private boolean usesSeq = false;
        private boolean usesTime = false;

        private CompileContext(
                Map<String, FieldRule> rules,
                String runId,
                boolean useDefaultNs,
                boolean usePrefixedNs,
                String targetNamespace
        ) {
            this.rules = rules;
            this.runId = runId;
            this.useDefaultNs = useDefaultNs;
            this.usePrefixedNs = usePrefixedNs;
            this.targetNamespace = targetNamespace;
        }

        private List<RawToken> compileElement(
                ElementNode node,
                String instancePath,
                boolean isRoot,
                boolean parentActive
        ) {
            FieldRule directRule = lookupRule(instancePath, node.path());
            if (!isRoot && node.minOccurs() == 0 && directRule != null && !directRule.enabled() && node.container()) {
                return List.of();
            }

            if (node.container()) {
                boolean containerRequired = isRoot || (parentActive && node.required());
                boolean subtreeHasEnabledRule = hasEnabledRuleInSubtree(instancePath, node.path());
                if (!containerRequired && !subtreeHasEnabledRule) {
                    return List.of();
                }

                List<RawToken> childTokens = new ArrayList<>();
                Set<String> satisfiedChoiceGroups = new TreeSet<>();

                // First pass: check which choice groups have an explicitly enabled branch
                for (ElementNode child : node.children()) {
                    if (child.choiceGroupId() != null && isBranchExplicitlyEnabled(child, instancePath + "/" + child.name())) {
                        satisfiedChoiceGroups.add(child.choiceGroupId());
                    }
                }

                Set<String> fallbackChoiceEmitted = new TreeSet<>();
                for (ElementNode child : node.children()) {
                    String childBaseInstancePath = instancePath + "/" + child.name();
                    if (child.choiceGroupId() != null && !satisfiedChoiceGroups.contains(child.choiceGroupId())) {
                        // Required xs:choice with no branch explicitly enabled: emit only the first branch
                        if (fallbackChoiceEmitted.add(child.choiceGroupId())) {
                            childTokens.addAll(compileForcedChoiceBranch(child, childBaseInstancePath));
                        }
                        continue;
                    }

                    if (child.repeatable()) {
                        List<Integer> activeIndices = findEnabledIndices(childBaseInstancePath);
                        if (!activeIndices.isEmpty()) {
                            for (int idx : activeIndices) {
                                childTokens.addAll(compileElement(child, childBaseInstancePath + "[" + idx + "]", false, true));
                            }
                        } else if (hasUnindexedEnabledRule(childBaseInstancePath, child.path()) || child.required()) {
                            int count = Math.max(1, child.minOccurs());
                            for (int i = 0; i < count; i++) {
                                childTokens.addAll(compileElement(child, childBaseInstancePath, false, true));
                            }
                        }
                    } else {
                        childTokens.addAll(compileElement(child, childBaseInstancePath, false, true));
                    }
                }

                if (!containerRequired && childTokens.isEmpty()) {
                    return List.of();
                }

                List<RawToken> tokens = new ArrayList<>();
                String tagName = formatQName(node.name(), node.qualified());
                tokens.add(new RawToken.Static("<" + tagName + rootNamespaceDeclaration(isRoot)));
                appendAttributes(node, instancePath, tokens);
                tokens.add(new RawToken.Static(">"));
                tokens.addAll(childTokens);
                tokens.add(new RawToken.Static("</" + tagName + ">"));
                return tokens;
            }

            // Leaf element (or simpleContent element with attributes)
            boolean shouldEmit;
            if (node.choiceGroupId() != null) {
                shouldEmit = directRule != null && directRule.enabled();
            } else if (parentActive && node.required()) {
                shouldEmit = true;
            } else {
                shouldEmit = directRule != null && directRule.enabled();
            }

            if (!shouldEmit) {
                return List.of();
            }

            String template = (directRule != null && directRule.valueTemplate() != null)
                    ? directRule.valueTemplate()
                    : node.suggestedValue();

            return buildLeafTokens(node, instancePath, isRoot, template, directRule);
        }

        private List<RawToken> compileForcedChoiceBranch(ElementNode branch, String branchPath) {
            if (branch.container()) {
                return compileElement(branch, branchPath, false, true);
            }
            FieldRule rule = lookupRule(branchPath, branch.path());
            String template = (rule != null && rule.valueTemplate() != null) ? rule.valueTemplate() : branch.suggestedValue();
            return buildLeafTokens(branch, branchPath, false, template, rule);
        }

        private List<RawToken> buildLeafTokens(
                ElementNode node,
                String instancePath,
                boolean isRoot,
                String template,
                FieldRule rule
        ) {
            List<RawToken> out = new ArrayList<>();
            String tagName = formatQName(node.name(), node.qualified());
            out.add(new RawToken.Static("<" + tagName + rootNamespaceDeclaration(isRoot)));
            appendAttributes(node, instancePath, out);
            out.add(new RawToken.Static(">"));

            TokenizedValue tokenized = tokenizeTemplate(template);
            out.addAll(tokenized.xmlTokens());
            out.add(new RawToken.Static("</" + tagName + ">"));

            if (rule != null && rule.mirrorToJmsProperty()) {
                String propName = sanitizeJmsPropertyName(
                        (rule.jmsPropertyName() != null && !rule.jmsPropertyName().isBlank())
                                ? rule.jmsPropertyName()
                                : node.name()
                );
                mirroredSpecs.add(new MirroredPropertySpec(propName, tokenized.rawTokens()));
            }
            return out;
        }

        private void appendAttributes(ElementNode node, String instancePath, List<RawToken> out) {
            for (AttributeNode attr : node.attributes()) {
                String attrInstancePath = instancePath + "/@" + attr.name();
                FieldRule rule = lookupRule(attrInstancePath, attr.path());
                boolean emit = attr.required() || (rule != null && rule.enabled());
                if (!emit) {
                    continue;
                }
                String template = (rule != null && rule.valueTemplate() != null)
                        ? rule.valueTemplate()
                        : attr.suggestedValue();
                String attrName = formatQName(attr.name(), attr.qualified());
                out.add(new RawToken.Static(" " + attrName + "=\""));
                TokenizedValue tokenized = tokenizeTemplate(template);
                out.addAll(tokenized.xmlTokens());
                out.add(new RawToken.Static("\""));

                if (rule != null && rule.mirrorToJmsProperty()) {
                    String propName = sanitizeJmsPropertyName(
                            (rule.jmsPropertyName() != null && !rule.jmsPropertyName().isBlank())
                                    ? rule.jmsPropertyName()
                                    : attr.name()
                    );
                    mirroredSpecs.add(new MirroredPropertySpec(propName, tokenized.rawTokens()));
                }
            }
        }

        private record TokenizedValue(List<RawToken> xmlTokens, List<RawToken> rawTokens) {}

        private TokenizedValue tokenizeTemplate(String template) {
            if (template == null || template.isEmpty()) {
                return new TokenizedValue(List.of(), List.of());
            }
            List<RawToken> xmlOut = new ArrayList<>();
            List<RawToken> rawOut = new ArrayList<>();
            Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
            int cursor = 0;
            while (matcher.find()) {
                if (matcher.start() > cursor) {
                    String literal = template.substring(cursor, matcher.start());
                    xmlOut.add(new RawToken.Static(escapeXml(literal)));
                    rawOut.add(new RawToken.Static(literal));
                }
                String key = matcher.group(1);
                if ("runId".equals(key)) {
                    xmlOut.add(new RawToken.Static(escapeXml(runId)));
                    rawOut.add(new RawToken.Static(runId));
                } else {
                    PlaceholderType type = switch (key) {
                        case "uuid" -> PlaceholderType.UUID;
                        case "seq" -> {
                            usesSeq = true;
                            yield PlaceholderType.SEQ;
                        }
                        case "timestamp" -> {
                            usesTime = true;
                            yield PlaceholderType.TIMESTAMP;
                        }
                        case "date" -> {
                            usesTime = true;
                            yield PlaceholderType.DATE;
                        }
                        case "epochMs" -> {
                            usesTime = true;
                            yield PlaceholderType.EPOCH_MS;
                        }
                        case "destination" -> PlaceholderType.DESTINATION;
                        case "payload" -> PlaceholderType.PAYLOAD;
                        default -> throw new IllegalStateException("Unexpected placeholder: " + key);
                    };
                    int uuidSlot = (type == PlaceholderType.UUID) ? uuidSlotSequence++ : -1;
                    RawToken.Dynamic dyn = new RawToken.Dynamic(type, uuidSlot);
                    xmlOut.add(dyn);
                    rawOut.add(dyn);
                }
                cursor = matcher.end();
            }
            if (cursor < template.length()) {
                String tail = template.substring(cursor);
                xmlOut.add(new RawToken.Static(escapeXml(tail)));
                rawOut.add(new RawToken.Static(tail));
            }
            return new TokenizedValue(xmlOut, rawOut);
        }

        private FieldRule lookupRule(String instancePath, String schemaPath) {
            FieldRule exact = rules.get(instancePath);
            return exact != null ? exact : rules.get(schemaPath);
        }

        private boolean isBranchExplicitlyEnabled(ElementNode child, String branchInstancePath) {
            FieldRule direct = lookupRule(branchInstancePath, child.path());
            if (direct != null && direct.enabled()) {
                return true;
            }
            return child.container() && hasEnabledRuleInSubtree(branchInstancePath, child.path());
        }

        private boolean hasEnabledRuleInSubtree(String instancePath, String schemaPath) {
            for (FieldRule rule : rules.values()) {
                if (!rule.enabled()) {
                    continue;
                }
                String p = rule.path();
                if (matchesPrefix(p, instancePath) || (instancePath.equals(schemaPath) && matchesPrefix(p, schemaPath))) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasUnindexedEnabledRule(String instancePath, String schemaPath) {
            for (FieldRule rule : rules.values()) {
                if (!rule.enabled()) {
                    continue;
                }
                String p = rule.path();
                if (p.equals(instancePath) || p.startsWith(instancePath + "/")
                        || p.equals(schemaPath) || p.startsWith(schemaPath + "/")) {
                    return true;
                }
            }
            return false;
        }

        private List<Integer> findEnabledIndices(String repeatableBasePath) {
            String prefix = repeatableBasePath + "[";
            Set<Integer> indices = new TreeSet<>();
            for (FieldRule rule : rules.values()) {
                if (!rule.enabled() || !rule.path().startsWith(prefix)) {
                    continue;
                }
                int closeBracket = rule.path().indexOf(']', prefix.length());
                if (closeBracket > prefix.length()) {
                    try {
                        indices.add(Integer.parseInt(rule.path().substring(prefix.length(), closeBracket)));
                    } catch (NumberFormatException ignored) {
                        // Ignore malformed index suffix
                    }
                }
            }
            return List.copyOf(indices);
        }

        private static boolean matchesPrefix(String path, String prefix) {
            return path.equals(prefix) || path.startsWith(prefix + "/") || path.startsWith(prefix + "[");
        }

        private String formatQName(String localName, boolean qualified) {
            return (usePrefixedNs && qualified) ? "ns:" + localName : localName;
        }

        private String rootNamespaceDeclaration(boolean isRoot) {
            if (!isRoot || targetNamespace == null) {
                return "";
            }
            if (useDefaultNs) {
                return " xmlns=\"" + escapeXml(targetNamespace) + "\"";
            }
            return " xmlns:ns=\"" + escapeXml(targetNamespace) + "\"";
        }
    }

    private static List<Segment> foldAndMergeSegments(List<RawToken> rawTokens, String payloadPadding) {
        List<Segment> segments = new ArrayList<>();
        StringBuilder staticBuffer = new StringBuilder();

        for (RawToken token : rawTokens) {
            switch (token) {
                case RawToken.Static s -> staticBuffer.append(s.text());
                case RawToken.Dynamic d -> {
                    if (d.type() == PlaceholderType.PAYLOAD) {
                        staticBuffer.append(payloadPadding);
                    } else {
                        if (!staticBuffer.isEmpty()) {
                            segments.add(new Segment.StaticText(staticBuffer.toString()));
                            staticBuffer.setLength(0);
                        }
                        segments.add(new Segment.DynamicSlot(d.type(), d.uuidSlot()));
                    }
                }
            }
        }
        if (!staticBuffer.isEmpty()) {
            segments.add(new Segment.StaticText(staticBuffer.toString()));
        }
        return segments;
    }

    private static boolean allElementsQualified(ElementNode node) {
        if (!node.qualified()) {
            return false;
        }
        for (ElementNode child : node.children()) {
            if (!allElementsQualified(child)) {
                return false;
            }
        }
        return true;
    }

    private static String buildAsciiPayload(int length) {
        char[] buf = new char[length];
        for (int i = 0; i < length; i++) {
            buf[i] = PAYLOAD_ALPHABET[i % PAYLOAD_ALPHABET.length];
        }
        return new String(buf);
    }

    static String sanitizeJmsPropertyName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "prop";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 1);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (i == 0) {
                sb.append(Character.isJavaIdentifierStart(c) ? c : '_');
            } else {
                sb.append(Character.isJavaIdentifierPart(c) ? c : '_');
            }
        }
        String candidate = sb.toString();
        if (RESERVED_JMS_IDENTIFIERS.contains(candidate.toUpperCase()) || candidate.startsWith("JMS")) {
            return "_" + candidate;
        }
        return candidate;
    }

    private static String nextFastUuidString() {
        StringBuilder sb = new StringBuilder(36);
        appendFastUuid(sb);
        return sb.toString();
    }

    private static void appendFastUuid(StringBuilder sb) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        long msb = (rng.nextLong() & 0xffffffffffff0fffL) | 0x0000000000004000L; // RFC 4122 v4
        long lsb = (rng.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L; // IETF variant

        appendHex(sb, msb >>> 32, 8);
        sb.append('-');
        appendHex(sb, msb >>> 16, 4);
        sb.append('-');
        appendHex(sb, msb, 4);
        sb.append('-');
        appendHex(sb, lsb >>> 48, 4);
        sb.append('-');
        appendHex(sb, lsb, 12);
    }

    private static void appendHex(StringBuilder sb, long value, int digits) {
        for (int shift = (digits - 1) * 4; shift >= 0; shift -= 4) {
            sb.append(HEX[(int) ((value >>> shift) & 0xFL)]);
        }
    }

    private static String escapeXml(String input) {
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '&' || c == '<' || c == '>' || c == '"' || c == '\'') {
                StringBuilder sb = new StringBuilder(input.length() + 16);
                sb.append(input, 0, i);
                appendXmlEscapedFrom(sb, input, i);
                return sb.toString();
            }
        }
        return input;
    }

    private static void appendXmlEscaped(StringBuilder sb, String input) {
        appendXmlEscapedFrom(sb, input, 0);
    }

    private static void appendXmlEscapedFrom(StringBuilder sb, String input, int startIndex) {
        for (int i = startIndex; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
    }
}
