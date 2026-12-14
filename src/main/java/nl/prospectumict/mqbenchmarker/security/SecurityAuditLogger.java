/*
 * Copyright 2026 Prospectum ICT B.V.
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
    private final LoginRateLimiter loginRateLimiter;

    public SecurityAuditLogger(
            @Value("${app.security.enabled:true}") boolean securityEnabled,
            LoginRateLimiter loginRateLimiter) {
        this.securityEnabled = securityEnabled;
        this.loginRateLimiter = loginRateLimiter;
    }

    @PostConstruct
    void verifyStartupPosture() {
        if (!securityEnabled) {
            logStartupPostureEvent("UI_AUTH_DISABLED", "WARNING",
                    "UI authentication is disabled (APP_SECURITY_ENABLED=false).");
        }
    }

    public void logStartupPostureEvent(String event, String outcome, String detail) {
        String ts = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        auditLog.warn("{\"timestamp\":\"{}\",\"event\":\"{}\",\"outcome\":\"{}\",\"detail\":\"{}\"}",
                ts, escapeJson(event), escapeJson(outcome), escapeJson(detail));
    }

    public void logRateLimitedLogin(String clientIp, long retryAfterSeconds) {
        writeAuditRecord("UI_LOGIN", "throttled", clientIp, "web-ui",
                "RATE_LIMITED:retry_after_" + retryAfterSeconds + "s");
    }

    @EventListener
    public void onAuthenticationSuccess(AuthenticationSuccessEvent event) {
        Authentication auth = event.getAuthentication();
        String ip = extractIp(auth);
        if (loginRateLimiter != null) {
            loginRateLimiter.clearFailures(ip);
        }
        writeAuditRecord("UI_LOGIN", auth.getName(), ip, "web-ui", "SUCCESS");
    }

    @EventListener
    public void onAuthenticationFailure(AbstractAuthenticationFailureEvent event) {
        Authentication auth = event.getAuthentication();
        String user = (auth != null && auth.getName() != null) ? auth.getName() : "unknown";
        String ip = extractIp(auth);
        if (loginRateLimiter != null) {
            loginRateLimiter.recordFailure(ip);
        }
        writeAuditRecord("UI_LOGIN", user, ip, "web-ui",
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
