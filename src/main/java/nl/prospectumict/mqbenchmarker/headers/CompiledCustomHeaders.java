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

import jakarta.jms.JMSException;
import jakarta.jms.Message;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig.HeaderRule;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe, pre-compiled JMS header renderer with zero-regex runtime evaluation.
 */
public final class CompiledCustomHeaders {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final Set<String> RESERVED_KEYWORDS = Set.of(
            "NULL", "TRUE", "FALSE", "NOT", "AND", "OR",
            "BETWEEN", "LIKE", "IN", "IS", "ESCAPE"
    );

    public record RenderedHeader(String name, String value) {}

    private enum TokenKind {
        LITERAL, UUID, TRACEPARENT, SEQ, TIMESTAMP, DATE, EPOCH_MS, DESTINATION
    }

    private record Segment(TokenKind kind, String literal) {}

    private record CompiledRule(
            String name,
            boolean isJmsTypeHeader,
            List<Segment> segments,
            String staticValue,
            int estimatedLength
    ) {}

    private record CachedTimestamp(long epochMs, String isoTimestamp) {}

    private final List<CompiledRule> rules;
    private final boolean needsSequence;
    private final boolean needsClock;
    private final AtomicLong sequence = new AtomicLong(0);
    private volatile CachedTimestamp cachedTimestamp = new CachedTimestamp(-1L, "");

    private CompiledCustomHeaders(List<CompiledRule> rules, boolean needsSequence, boolean needsClock) {
        this.rules = List.copyOf(rules);
        this.needsSequence = needsSequence;
        this.needsClock = needsClock;
    }

    public static CompiledCustomHeaders compile(CustomHeadersConfig config, String runId) {
        if (config == null || !config.enabled() || config.headers() == null || config.headers().isEmpty()) {
            return new CompiledCustomHeaders(List.of(), false, false);
        }

        String effectiveRunId = (runId == null || runId.isBlank()) ? "run-0" : runId;
        LinkedHashMap<String, CompiledRule> deduplicated = new LinkedHashMap<>();
        boolean anySeq = false;
        boolean anyClock = false;

        for (HeaderRule rule : config.headers()) {
            if (rule == null || !rule.enabled()) {
                continue;
            }
            String rawName = rule.name() == null ? "" : rule.name().trim();
            if (rawName.isEmpty()) {
                continue;
            }

            boolean isJmsType = "JMSType".equalsIgnoreCase(rawName);
            String normalizedName = isJmsType ? "JMSType" : rawName;
            if (!isJmsType) {
                validateJmsPropertyName(normalizedName);
            }

            String template = rule.valueTemplate() == null ? "" : rule.valueTemplate();
            List<Segment> segments = parseTemplate(template, effectiveRunId);

            boolean dynamic = false;
            int estLen = 0;
            for (Segment seg : segments) {
                switch (seg.kind()) {
                    case LITERAL -> estLen += seg.literal().length();
                    case UUID -> { dynamic = true; estLen += 36; }
                    case TRACEPARENT -> { dynamic = true; estLen += 55; }
                    case SEQ -> { dynamic = true; anySeq = true; estLen += 10; }
                    case TIMESTAMP -> { dynamic = true; anyClock = true; estLen += 24; }
                    case DATE -> { dynamic = true; anyClock = true; estLen += 10; }
                    case EPOCH_MS -> { dynamic = true; anyClock = true; estLen += 13; }
                    case DESTINATION -> { dynamic = true; estLen += 24; }
                }
            }

            String staticVal = null;
            if (!dynamic) {
                StringBuilder sb = new StringBuilder(estLen);
                for (Segment seg : segments) {
                    sb.append(seg.literal());
                }
                staticVal = sb.toString();
            }

            deduplicated.put(normalizedName, new CompiledRule(
                    normalizedName,
                    isJmsType,
                    List.copyOf(segments),
                    staticVal,
                    Math.max(16, estLen)
            ));
        }

        return new CompiledCustomHeaders(new ArrayList<>(deduplicated.values()), anySeq, anyClock);
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    public int size() {
        return rules.size();
    }

    public void applyTo(Message message, String destination) throws JMSException {
        if (rules.isEmpty()) {
            return;
        }
        long seq = needsSequence ? sequence.incrementAndGet() : 0L;
        long nowMs = needsClock ? System.currentTimeMillis() : 0L;
        String dest = destination != null ? destination : "";

        for (CompiledRule rule : rules) {
            String value = rule.staticValue() != null
                    ? rule.staticValue()
                    : renderDynamic(rule, seq, nowMs, dest);
            if (rule.isJmsTypeHeader()) {
                message.setJMSType(value);
            } else {
                message.setStringProperty(rule.name(), value);
            }
        }
    }

    public List<RenderedHeader> renderPreview(String destination) {
        if (rules.isEmpty()) {
            return List.of();
        }
        long seq = needsSequence ? sequence.incrementAndGet() : 0L;
        long nowMs = needsClock ? System.currentTimeMillis() : 0L;
        String dest = destination != null ? destination : "";

        List<RenderedHeader> out = new ArrayList<>(rules.size());
        for (CompiledRule rule : rules) {
            String value = rule.staticValue() != null
                    ? rule.staticValue()
                    : renderDynamic(rule, seq, nowMs, dest);
            out.add(new RenderedHeader(rule.name(), value));
        }
        return out;
    }

    private String renderDynamic(CompiledRule rule, long seq, long nowMs, String destination) {
        StringBuilder sb = new StringBuilder(rule.estimatedLength());
        for (Segment seg : rule.segments()) {
            switch (seg.kind()) {
                case LITERAL -> sb.append(seg.literal());
                case UUID -> appendFastUuid(sb);
                case TRACEPARENT -> appendTraceparent(sb);
                case SEQ -> sb.append(seq);
                case TIMESTAMP -> sb.append(resolveIsoTimestamp(nowMs));
                case DATE -> sb.append(resolveIsoTimestamp(nowMs), 0, 10);
                case EPOCH_MS -> sb.append(nowMs);
                case DESTINATION -> sb.append(destination);
            }
        }
        return sb.toString();
    }

    private String resolveIsoTimestamp(long nowMs) {
        CachedTimestamp current = cachedTimestamp;
        if (current.epochMs() == nowMs) {
            return current.isoTimestamp();
        }
        String formatted = Instant.ofEpochMilli(nowMs).toString();
        cachedTimestamp = new CachedTimestamp(nowMs, formatted);
        return formatted;
    }

    private static List<Segment> parseTemplate(String template, String runId) {
        if (template.isEmpty()) {
            return List.of(new Segment(TokenKind.LITERAL, ""));
        }
        List<Segment> out = new ArrayList<>(4);
        int cursor = 0;
        while (cursor < template.length()) {
            int open = template.indexOf("{{", cursor);
            if (open < 0) {
                out.add(new Segment(TokenKind.LITERAL, template.substring(cursor)));
                break;
            }
            int close = template.indexOf("}}", open + 2);
            if (close < 0) {
                out.add(new Segment(TokenKind.LITERAL, template.substring(cursor)));
                break;
            }
            if (open > cursor) {
                out.add(new Segment(TokenKind.LITERAL, template.substring(cursor, open)));
            }
            String token = template.substring(open + 2, close).trim().toLowerCase(Locale.ROOT);
            switch (token) {
                case "uuid" -> out.add(new Segment(TokenKind.UUID, null));
                case "traceparent" -> out.add(new Segment(TokenKind.TRACEPARENT, null));
                case "runid" -> out.add(new Segment(TokenKind.LITERAL, runId));
                case "seq" -> out.add(new Segment(TokenKind.SEQ, null));
                case "timestamp" -> out.add(new Segment(TokenKind.TIMESTAMP, null));
                case "date" -> out.add(new Segment(TokenKind.DATE, null));
                case "epochms" -> out.add(new Segment(TokenKind.EPOCH_MS, null));
                case "destination" -> out.add(new Segment(TokenKind.DESTINATION, null));
                default -> out.add(new Segment(TokenKind.LITERAL, template.substring(open, close + 2)));
            }
            cursor = close + 2;
        }
        return out;
    }

    public static void validateJmsPropertyName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Header name cannot be blank.");
        }
        String upper = name.toUpperCase(Locale.ROOT);
        if (upper.startsWith("JMS") && !upper.startsWith("JMSX") && !upper.startsWith("JMS_")) {
            throw new IllegalArgumentException(
                    "Header '" + name + "' is a reserved JMS header. Use custom names (e.g. messageId, conversationId) or JMSType."
            );
        }
        if (RESERVED_KEYWORDS.contains(upper)) {
            throw new IllegalArgumentException("Header '" + name + "' is a reserved JMS selector keyword.");
        }
        if (!Character.isJavaIdentifierStart(name.charAt(0))) {
            throw new IllegalArgumentException(
                    "Invalid JMS header name '" + name + "': must start with a letter or '_'."
            );
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isJavaIdentifierPart(c)) {
                throw new IllegalArgumentException(
                        "Invalid JMS header name '" + name + "': character '" + c
                                + "' is not allowed in Jakarta JMS properties (use camelCase or '_', e.g. tenant_id)."
                );
            }
        }
    }

    private static void appendFastUuid(StringBuilder sb) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        long msb = (rnd.nextLong() & ~0x000000000000f000L) | 0x0000000000004000L;
        long lsb = (rnd.nextLong() & ~0xc000000000000000L) | 0x8000000000000000L;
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

    private static void appendTraceparent(StringBuilder sb) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        long traceHi = rnd.nextLong();
        long traceLo = rnd.nextLong();
        if (traceHi == 0L && traceLo == 0L) {
            traceLo = 1L;
        }
        long spanId = rnd.nextLong();
        if (spanId == 0L) {
            spanId = 1L;
        }
        sb.append("00-");
        appendHex(sb, traceHi, 16);
        appendHex(sb, traceLo, 16);
        sb.append('-');
        appendHex(sb, spanId, 16);
        sb.append("-01");
    }

    private static void appendHex(StringBuilder sb, long value, int digits) {
        for (int i = (digits - 1) * 4; i >= 0; i -= 4) {
            sb.append(HEX[(int) ((value >>> i) & 0xFL)]);
        }
    }
}
