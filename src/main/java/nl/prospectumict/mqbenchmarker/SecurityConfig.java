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
package nl.prospectumict.mqbenchmarker;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import nl.prospectumict.mqbenchmarker.security.LoginRateLimiter;
import nl.prospectumict.mqbenchmarker.security.SecurityAuditLogger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.CrossOriginOpenerPolicyHeaderWriter.CrossOriginOpenerPolicy;
import org.springframework.security.web.header.writers.CrossOriginResourcePolicyHeaderWriter.CrossOriginResourcePolicy;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.security.Security;
import java.util.Locale;
import java.util.Set;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final int MIN_PASSWORD_LENGTH = 12;
    private static final Set<String> FORBIDDEN_PASSWORDS = Set.of(
            "benchmark",
            "admin",
            "artemis",
            "password",
            "changeme",
            "change-me-immediately",
            "replace-with-strong-passphrase"
    );

    private static final String CSP_DIRECTIVES = String.join("; ",
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "connect-src 'self'",
            "object-src 'none'",
            "base-uri 'self'",
            "frame-ancestors 'none'",
            "form-action 'self'"
    );

    static {
        hardenJvmDnsCacheTtl();
    }

    private final boolean securityEnabled;
    private final String adminUsername;
    private final String adminPassword;
    private final boolean allowInsecureDefaults;
    private final LoginRateLimiter loginRateLimiter;
    private final SecurityAuditLogger auditLogger;

    public SecurityConfig(
            @Value("${app.security.enabled:true}") boolean securityEnabled,
            @Value("${app.security.username:admin}") String adminUsername,
            @Value("${app.security.password:benchmark}") String adminPassword,
            @Value("${app.security.allow-insecure-defaults:false}") boolean allowInsecureDefaults,
            LoginRateLimiter loginRateLimiter,
            SecurityAuditLogger auditLogger) {
        this.securityEnabled = securityEnabled;
        this.adminUsername = adminUsername;
        this.adminPassword = adminPassword;
        this.allowInsecureDefaults = allowInsecureDefaults;
        this.loginRateLimiter = loginRateLimiter;
        this.auditLogger = auditLogger;
    }

    @PostConstruct
    public void enforceStartupCredentialPolicy() {
        if (!securityEnabled) {
            return;
        }
        if (isWeakOrDefaultPassword(adminUsername, adminPassword)) {
            if (!allowInsecureDefaults) {
                String detail = "Refusing to start with default, placeholder, or short (fewer than "
                        + MIN_PASSWORD_LENGTH + " chars) admin password. Configure a strong APP_SECURITY_PASSWORD "
                        + "(or APP_ADMIN_PASS), or explicitly set APP_ALLOW_INSECURE_DEFAULTS=true for local sandbox evaluation.";
                auditLogger.logStartupPostureEvent("WEAK_DEFAULT_CREDENTIALS", "STARTUP_ABORTED", detail);
                throw new IllegalStateException(detail);
            }
            auditLogger.logStartupPostureEvent("WEAK_DEFAULT_CREDENTIALS", "INSECURE_OPT_IN",
                    "Weak or default admin password permitted solely because APP_ALLOW_INSECURE_DEFAULTS=true is set.");
        }
    }

    public static boolean isWeakOrDefaultPassword(String username, String password) {
        if (password == null || password.isBlank()) {
            return true;
        }
        String trimmed = password.trim();
        if (trimmed.length() < MIN_PASSWORD_LENGTH) {
            return true;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (FORBIDDEN_PASSWORDS.contains(lower)) {
            return true;
        }
        return username != null && lower.equals(username.trim().toLowerCase(Locale.ROOT));
    }

    private static void hardenJvmDnsCacheTtl() {
        try {
            String positiveTtl = Security.getProperty("networkaddress.cache.ttl");
            if (positiveTtl == null || positiveTtl.isBlank() || "0".equals(positiveTtl.trim())) {
                Security.setProperty("networkaddress.cache.ttl", "30");
            }
            String negativeTtl = Security.getProperty("networkaddress.cache.negative.ttl");
            if (negativeTtl == null || negativeTtl.isBlank() || "0".equals(negativeTtl.trim())) {
                Security.setProperty("networkaddress.cache.negative.ttl", "10");
            }
        } catch (Exception ignored) {
        }
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();

        http
            .csrf(csrf -> csrf
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(requestHandler)
            )
            .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
            .headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                .contentSecurityPolicy(csp -> csp.policyDirectives(CSP_DIRECTIVES))
                .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                .permissionsPolicyHeader(permissions ->
                    permissions.policy("camera=(), microphone=(), geolocation=(), payment=()"))
                .crossOriginOpenerPolicy(coop -> coop.policy(CrossOriginOpenerPolicy.SAME_ORIGIN))
                .crossOriginResourcePolicy(corp -> corp.policy(CrossOriginResourcePolicy.SAME_ORIGIN))
            );

        if (!securityEnabled) {
            // Never permit unauthenticated JVM JAR loading even when UI auth is disabled behind a proxy
            http.authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.POST, "/api/drivers/**").denyAll()
                .requestMatchers(HttpMethod.PUT, "/api/drivers/**").denyAll()
                .requestMatchers(HttpMethod.DELETE, "/api/drivers/**").denyAll()
                .anyRequest().permitAll()
            );
            return http.build();
        }

        http
            .addFilterAfter(
                loginRateLimiter.createLoginFilter((ip, retrySec) -> auditLogger.logRateLimitedLogin(ip, retrySec)),
                CsrfFilter.class
            )
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/login.html", "/api/csrf", "/api/info", "/error", "/logos/**", "/favicon.ico", "/css/**", "/js/**").permitAll()
                .requestMatchers("/actuator/health", "/actuator/health/**", "/health").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/drivers").authenticated()
                .requestMatchers("/api/drivers/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            )
            .formLogin(form -> form
                .loginPage("/login.html")
                .loginProcessingUrl("/login")
                .defaultSuccessUrl("/index.html", true)
                .permitAll()
            )
            .logout(logout -> logout
                .logoutUrl("/logout")
                .logoutSuccessUrl("/login.html?logout")
                .permitAll()
            );

        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService(PasswordEncoder passwordEncoder) {
        UserDetails admin = User.builder()
            .username(adminUsername)
            .password(passwordEncoder.encode(adminPassword))
            .roles("ADMIN", "USER")
            .build();
        return new InMemoryUserDetailsManager(admin);
    }

    private static final class CsrfCookieFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(
                HttpServletRequest request,
                HttpServletResponse response,
                FilterChain filterChain) throws ServletException, IOException {
            CsrfToken csrfToken = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
            if (csrfToken != null) {
                csrfToken.getToken();
            }
            filterChain.doFilter(request, response);
        }
    }
}
