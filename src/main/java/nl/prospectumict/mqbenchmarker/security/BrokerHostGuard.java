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
package nl.prospectumict.mqbenchmarker.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Zero-configuration URI & SSRF hygiene guard.
 * Environment isolation (DTAP) belongs in network/Kubernetes egress policies;
 * this guard strictly blocks non-broker transport schemes and cloud metadata/wildcard SSRF targets.
 */
@Component
public class BrokerHostGuard {

    private static final Set<String> ALLOWED_TRANSPORT_SCHEMES = Set.of("tcp", "ssl", "amqp", "amqps");
    private static final Pattern SAFE_HOSTNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+$");
    private static final Pattern NUMERIC_OR_HEX_HOST_PATTERN = Pattern.compile("^[0-9a-fA-FxX.]+$");

    private static final Set<String> BLOCKED_METADATA_HOSTNAMES = Set.of(
            "metadata.google.internal",
            "metadata",
            "instance-data"
    );

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private record ParsedEndpoint(String scheme, String bareHost, int port) {}

    private final HostResolver hostResolver;

    @Autowired
    public BrokerHostGuard() {
        this(InetAddress::getAllByName);
    }

    BrokerHostGuard(HostResolver hostResolver) {
        this.hostResolver = hostResolver;
    }

    public void validateEffectiveUri(String effectiveUri) {
        if (effectiveUri == null || effectiveUri.isBlank()) {
            throw new SecurityException("Broker URI must not be empty.");
        }

        String trimmed = effectiveUri.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) <= 0x1F || trimmed.charAt(i) == 0x7F) {
                throw new SecurityException("Broker URI contains illegal control characters.");
            }
        }

        List<ParsedEndpoint> endpoints = parseAllEndpoints(trimmed);
        if (endpoints.isEmpty()) {
            throw new SecurityException("Broker URI does not contain any valid transport endpoints.");
        }

        for (ParsedEndpoint ep : endpoints) {
            validateEndpoint(ep);
        }
    }

    private void validateEndpoint(ParsedEndpoint ep) {
        String host = ep.bareHost();

        if (BLOCKED_METADATA_HOSTNAMES.contains(host)) {
            throw new SecurityException("Target host '" + host + "' is blocked (cloud metadata protection).");
        }

        try {
            for (InetAddress addr : hostResolver.resolve(host)) {
                if (addr.isLinkLocalAddress() || isCloudMetadataAddress(addr)) {
                    throw new SecurityException("Target '" + host + "' resolves to blocked link-local/cloud metadata address.");
                }
                if (addr.isAnyLocalAddress()) {
                    throw new SecurityException("Target '" + host + "' resolves to wildcard address (0.0.0.0 / ::).");
                }
                if (addr.isMulticastAddress()) {
                    throw new SecurityException("Target '" + host + "' resolves to multicast address.");
                }
            }
        } catch (UnknownHostException uhe) {
            if (host.contains(":") || NUMERIC_OR_HEX_HOST_PATTERN.matcher(host).matches()) {
                throw new SecurityException("Target broker IP literal '" + host + "' is invalid.");
            }
        }
    }

    private static boolean isCloudMetadataAddress(InetAddress addr) {
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            return (raw[0] & 0xFF) == 100 && (raw[1] & 0xFF) == 100
                    && (raw[2] & 0xFF) == 100 && (raw[3] & 0xFF) == 200;
        }
        if (raw.length == 16) {
            return (raw[0] & 0xFF) == 0xFD && (raw[1] & 0xFF) == 0x00
                    && (raw[2] & 0xFF) == 0x0E && (raw[3] & 0xFF) == 0xC2
                    && raw[4] == 0 && raw[5] == 0 && raw[6] == 0 && raw[7] == 0
                    && raw[8] == 0 && raw[9] == 0 && raw[10] == 0 && raw[11] == 0
                    && raw[12] == 0 && raw[13] == 0 && (raw[14] & 0xFF) == 0x02 && (raw[15] & 0xFF) == 0x54;
        }
        return false;
    }

    private static List<ParsedEndpoint> parseAllEndpoints(String uri) {
        String working = uri;
        String lower = working.toLowerCase(Locale.ROOT);

        if (lower.startsWith("failover://(")) {
            working = working.substring("failover://".length()).trim();
        } else if (lower.startsWith("failover:(")) {
            working = working.substring("failover:".length()).trim();
        } else if (lower.startsWith("failover:")) {
            throw new SecurityException("Malformed failover URI: expected 'failover:(...)'.");
        }

        if (working.startsWith("(")) {
            int closeParen = working.indexOf(')');
            if (closeParen <= 1) {
                throw new SecurityException("Malformed composite broker URI: missing closing ')'.");
            }
            String inside = working.substring(1, closeParen).trim();
            String suffix = working.substring(closeParen + 1).trim();
            if (!suffix.isEmpty() && (!suffix.startsWith("?") || suffix.contains("://"))) {
                throw new SecurityException("Unexpected trailing segment after composite URI.");
            }
            String[] rawParts = inside.split(",");
            List<ParsedEndpoint> results = new ArrayList<>(rawParts.length);
            for (String part : rawParts) {
                String item = part.trim();
                if (item.isEmpty()) {
                    throw new SecurityException("Composite broker URI contains an empty node entry.");
                }
                results.add(parseSingleEndpoint(item));
            }
            return results;
        }

        return List.of(parseSingleEndpoint(working));
    }

    private static ParsedEndpoint parseSingleEndpoint(String rawEndpoint) {
        int qIdx = rawEndpoint.indexOf('?');
        String withoutQuery = qIdx >= 0 ? rawEndpoint.substring(0, qIdx) : rawEndpoint;
        String queryPart = qIdx >= 0 ? rawEndpoint.substring(qIdx + 1) : "";

        if (queryPart.contains("://")) {
            throw new SecurityException("Nested URIs inside query parameters are not permitted.");
        }
        if (withoutQuery.indexOf('#') >= 0) {
            throw new SecurityException("URI fragments ('#') are not permitted in broker URIs.");
        }

        int schemeSep = withoutQuery.indexOf("://");
        if (schemeSep <= 0) {
            throw new SecurityException("Broker endpoint is missing a valid 'scheme://' prefix.");
        }

        String scheme = withoutQuery.substring(0, schemeSep).trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TRANSPORT_SCHEMES.contains(scheme)) {
            throw new SecurityException("Transport scheme '" + scheme
                    + "' is not permitted (allowed: tcp, ssl, amqp, amqps).");
        }

        String remainder = withoutQuery.substring(schemeSep + 3);
        int slashIdx = remainder.indexOf('/');
        String authority = (slashIdx >= 0 ? remainder.substring(0, slashIdx) : remainder).trim();

        if (authority.isEmpty()) {
            throw new SecurityException("Broker URI has an empty host authority.");
        }
        if (authority.indexOf('@') >= 0) {
            throw new SecurityException("Embedded credentials ('@') in broker URI are not permitted.");
        }

        String rawHost;
        String rawPort;

        if (authority.startsWith("[")) {
            int closeBracket = authority.indexOf(']');
            if (closeBracket <= 1) {
                throw new SecurityException("Malformed IPv6 address in broker URI.");
            }
            rawHost = authority.substring(1, closeBracket).trim().toLowerCase(Locale.ROOT);
            String afterBracket = authority.substring(closeBracket + 1);
            if (!afterBracket.startsWith(":")) {
                throw new SecurityException("Explicit TCP port is required for IPv6 broker URI.");
            }
            rawPort = afterBracket.substring(1);
        } else {
            int colonIdx = authority.indexOf(':');
            if (colonIdx <= 0 || authority.indexOf(':', colonIdx + 1) >= 0) {
                throw new SecurityException("Explicit valid 'host:port' is required in broker URI.");
            }
            rawHost = authority.substring(0, colonIdx).trim().toLowerCase(Locale.ROOT);
            rawPort = authority.substring(colonIdx + 1).trim();
        }

        while (rawHost.endsWith(".")) {
            rawHost = rawHost.substring(0, rawHost.length() - 1);
        }

        if (rawHost.isEmpty() || (!rawHost.contains(":") && (rawHost.startsWith(".") || rawHost.contains("..")))) {
            throw new SecurityException("Invalid hostname in broker URI.");
        }
        if (!rawHost.contains(":") && !SAFE_HOSTNAME_PATTERN.matcher(rawHost).matches()) {
            throw new SecurityException("Illegal characters in broker hostname '" + rawHost + "'.");
        }

        Integer port = parsePortSafe(rawPort);
        if (port == null) {
            throw new SecurityException("Invalid broker port '" + rawPort + "' (must be 1..65535).");
        }

        return new ParsedEndpoint(scheme, rawHost, port);
    }

    private static Integer parsePortSafe(String val) {
        try {
            int p = Integer.parseInt(val.trim());
            return (p >= 1 && p <= 65535) ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Validates a saved Broker Profile's primary URL and optional HA/failover node list
     * before persisting to settings.json.
     */
    public void validateBrokerProfile(String brokerUrl, String additionalNodes, String customParams) {
        validateEffectiveUri(brokerUrl);

        if (additionalNodes != null && !additionalNodes.isBlank()) {
            for (String rawNode : additionalNodes.split("[,;\\r\\n]+")) {
                String node = rawNode.trim();
                if (node.isEmpty()) {
                    continue;
                }
                String candidate = node.contains("://") ? node : "tcp://" + node;
                validateEffectiveUri(candidate);
            }
        }

        if (customParams != null && !customParams.isBlank()) {
            for (int i = 0; i < customParams.length(); i++) {
                char c = customParams.charAt(i);
                if ((c <= 0x1F && c != '\n' && c != '\r' && c != '\t') || c == 0x7F) {
                    throw new SecurityException("Custom URI parameters contain illegal control characters.");
                }
            }
            if (customParams.contains("://")) {
                throw new SecurityException("Nested URIs inside custom URI parameters are not permitted.");
            }
        }
    }
}
