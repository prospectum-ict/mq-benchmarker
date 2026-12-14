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

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class LoginRateLimiter {

    private static final int MAX_TRACKED_IPS = 4_096;

    @FunctionalInterface
    public interface RateLimitAuditCallback {
        void onRateLimited(String clientIp, long retryAfterSeconds);
    }

    public record RateLimitDecision(boolean blocked, long retryAfterSeconds, boolean firstBlockInWindow) {}

    private static final class AttemptBucket {
        int failures;
        long windowStartEpochSec;
        long blockedUntilEpochSec;
        boolean auditLoggedForWindow;
        long lastTouchedEpochSec;

        AttemptBucket(long nowSec) {
            this.windowStartEpochSec = nowSec;
            this.lastTouchedEpochSec = nowSec;
        }
    }

    private final int maxAttempts;
    private final long windowSeconds;
    private final Clock clock;
    private final ConcurrentHashMap<String, AttemptBucket> buckets = new ConcurrentHashMap<>();

    @Autowired
    public LoginRateLimiter(
            @Value("${app.security.login.max-attempts:5}") int maxAttempts,
            @Value("${app.security.login.window-seconds:60}") long windowSeconds) {
        this(maxAttempts, windowSeconds, Clock.systemUTC());
    }

    public LoginRateLimiter(int maxAttempts, long windowSeconds, Clock clock) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.windowSeconds = Math.max(5L, windowSeconds);
        this.clock = clock;
    }

    public RateLimitDecision evaluateAttempt(String rawIp) {
        String ip = normalizeIp(rawIp);
        long now = clock.instant().getEpochSecond();
        AttemptBucket bucket = buckets.get(ip);
        if (bucket == null) {
            return new RateLimitDecision(false, 0L, false);
        }
        synchronized (bucket) {
            bucket.lastTouchedEpochSec = now;
            if (bucket.blockedUntilEpochSec > now) {
                boolean firstAudit = !bucket.auditLoggedForWindow;
                bucket.auditLoggedForWindow = true;
                return new RateLimitDecision(true, bucket.blockedUntilEpochSec - now, firstAudit);
            }
            if (now - bucket.windowStartEpochSec >= windowSeconds) {
                buckets.remove(ip, bucket);
            }
            return new RateLimitDecision(false, 0L, false);
        }
    }

    public void recordFailure(String rawIp) {
        String ip = normalizeIp(rawIp);
        long now = clock.instant().getEpochSecond();
        enforceCapacityBound(now);

        AttemptBucket bucket = buckets.computeIfAbsent(ip, k -> new AttemptBucket(now));
        synchronized (bucket) {
            bucket.lastTouchedEpochSec = now;
            if (bucket.blockedUntilEpochSec <= now && (now - bucket.windowStartEpochSec >= windowSeconds)) {
                bucket.failures = 0;
                bucket.windowStartEpochSec = now;
                bucket.blockedUntilEpochSec = 0L;
                bucket.auditLoggedForWindow = false;
            }
            bucket.failures++;
            if (bucket.failures >= maxAttempts) {
                bucket.blockedUntilEpochSec = now + windowSeconds;
            }
        }
    }

    public void clearFailures(String rawIp) {
        buckets.remove(normalizeIp(rawIp));
    }

    public OncePerRequestFilter createLoginFilter(RateLimitAuditCallback onFirstRateLimitAudit) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request,
                    HttpServletResponse response,
                    FilterChain filterChain) throws ServletException, IOException {

                if (isLoginPost(request)) {
                    String clientIp = request.getRemoteAddr();
                    RateLimitDecision decision = evaluateAttempt(clientIp);
                    if (decision.blocked()) {
                        if (decision.firstBlockInWindow() && onFirstRateLimitAudit != null) {
                            onFirstRateLimitAudit.onRateLimited(normalizeIp(clientIp), decision.retryAfterSeconds());
                        }
                        response.setStatus(429);
                        response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
                        response.setHeader("Cache-Control", "no-store");
                        response.setContentType("text/plain; charset=UTF-8");
                        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                        response.getWriter().write(
                                "Too many failed sign-in attempts. Please retry in "
                                        + decision.retryAfterSeconds() + " seconds.");
                        return;
                    }
                }
                filterChain.doFilter(request, response);
            }
        };
    }

    static boolean isLoginPost(HttpServletRequest request) {
        if (!HttpMethod.POST.matches(request.getMethod())) {
            return false;
        }
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI();
        }
        if (path == null) {
            return false;
        }
        int semicolon = path.indexOf(';');
        if (semicolon >= 0) {
            path = path.substring(0, semicolon);
        }
        String collapsed = path.replaceAll("/+", "/");
        if (collapsed.length() > 1 && collapsed.endsWith("/")) {
            collapsed = collapsed.substring(0, collapsed.length() - 1);
        }
        return "/login".equals(collapsed);
    }

    private void enforceCapacityBound(long nowSec) {
        if (buckets.size() < MAX_TRACKED_IPS) {
            return;
        }
        buckets.entrySet().removeIf(entry -> {
            AttemptBucket b = entry.getValue();
            synchronized (b) {
                return b.blockedUntilEpochSec <= nowSec
                        && (nowSec - b.windowStartEpochSec >= windowSeconds);
            }
        });
        if (buckets.size() >= MAX_TRACKED_IPS) {
            String oldestKey = null;
            long oldestTouch = Long.MAX_VALUE;
            for (Map.Entry<String, AttemptBucket> entry : buckets.entrySet()) {
                long touched = entry.getValue().lastTouchedEpochSec;
                if (touched < oldestTouch) {
                    oldestTouch = touched;
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey != null) {
                buckets.remove(oldestKey);
            }
        }
    }

    private static String normalizeIp(String rawIp) {
        return (rawIp == null || rawIp.isBlank()) ? "unknown" : rawIp.trim();
    }
}
