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

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;

@Component
public class SecurityAuditLogger {

    private static final Logger auditLog = LoggerFactory.getLogger("SECURITY_AUDIT");
    private static final int MAX_FIELD_LEN = 512;

    private final boolean securityEnabled;
    private final String configuredPassword;

    public SecurityAuditLogger(
            @Value("${app.security.enabled:true}") boolean securityEnabled,
            @Value("${app.security.password:benchmark}") String configuredPassword) {
        this.securityEnabled = securityEnabled;
        this.configuredPassword = configuredPassword;
    }

    @PostConstruct
    void verifyStartupPosture() {
        String ts = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        if (!securityEnabled) {
            auditLog.warn("{\"timestamp\":\"{}\",\"event\":\"UI_AUTH_DISABLED\",\"outcome\":\"WARNING\","
                    + "\"detail\":\"UI authentication is disabled (SECURITY_ENABLED=false).\"}", ts);
        } else if ("benchmark".equals(configuredPassword) || configuredPassword.length() < 12) {
            auditLog.warn("{\"timestamp\":\"{}\",\"event\":\"WEAK_DEFAULT_CREDENTIALS\",\"outcome\":\"WARNING\","
                    + "\"detail\":\"Default or short admin password active; set APP_SECURITY_PASSWORD in shared environments.\"}", ts);
        }
    }

    @EventListener
    public void onAuthenticationSuccess(AuthenticationSuccessEvent event) {
        Authentication auth = event.getAuthentication();
        writeAuditRecord("UI_LOGIN", auth.getName(), extractIp(auth), "web-ui", "SUCCESS");
    }

    @EventListener
    public void onAuthenticationFailure(AbstractAuthenticationFailureEvent event) {
        Authentication auth = event.getAuthentication();
        String user = (auth != null && auth.getName() != null) ? auth.getName() : "unknown";
        writeAuditRecord("UI_LOGIN", user, extractIp(auth), "web-ui",
                "FAILURE:" + event.getException().getClass().getSimpleName());
    }

    public void logEvent(String action, HttpServletRequest request, String target, String outcome) {
        String clientIp = (request != null && request.getRemoteAddr() != null)
                ? request.getRemoteAddr()
                : "internal";
        String principal = (request != null && request.getRemoteUser() != null)
                ? request.getRemoteUser()
                : "anonymous";
        writeAuditRecord(action, principal, clientIp, target, outcome);
    }

    private void writeAuditRecord(String action, String principal, String clientIp, String target, String outcome) {
        String ts = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        auditLog.info("{\"timestamp\":\"{}\",\"event\":\"{}\",\"principal\":\"{}\",\"clientIp\":\"{}\",\"target\":\"{}\",\"outcome\":\"{}\"}",
                ts, escapeJson(action), escapeJson(principal), escapeJson(clientIp), escapeJson(target), escapeJson(outcome));
    }

    private static String extractIp(Authentication auth) {
        if (auth != null && auth.getDetails() instanceof WebAuthenticationDetails details
                && details.getRemoteAddress() != null) {
            return details.getRemoteAddress();
        }
        return "unknown";
    }

    static String escapeJson(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String bounded = input.length() > MAX_FIELD_LEN ? input.substring(0, MAX_FIELD_LEN) + "..." : input;
        StringBuilder sb = new StringBuilder(bounded.length() + 16);
        for (int i = 0; i < bounded.length(); i++) {
            char c = bounded.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u").append(HexFormat.of().toHexDigits(c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
