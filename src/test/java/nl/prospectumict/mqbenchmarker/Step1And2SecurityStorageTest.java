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

import jakarta.servlet.FilterChain;
import nl.prospectumict.mqbenchmarker.security.BrokerHostGuard;
import nl.prospectumict.mqbenchmarker.security.LoginRateLimiter;
import nl.prospectumict.mqbenchmarker.security.SecurityAuditLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Step1And2SecurityStorageTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void startupRejectsWeakOrDefaultPasswordsUnlessExplicitlyAllowed() {
        LoginRateLimiter limiter = new LoginRateLimiter(5, 60);
        SecurityAuditLogger audit = new SecurityAuditLogger(true, limiter);

        SecurityConfig defaultBlocked = new SecurityConfig(
                true, "admin", "benchmark", false, limiter, audit);
        assertThatThrownBy(defaultBlocked::enforceStartupCredentialPolicy)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_SECURITY_PASSWORD");

        SecurityConfig placeholderBlocked = new SecurityConfig(
                true, "admin", "change-me-immediately", false, limiter, audit);
        assertThatThrownBy(placeholderBlocked::enforceStartupCredentialPolicy)
                .isInstanceOf(IllegalStateException.class);

        SecurityConfig optInDemo = new SecurityConfig(
                true, "admin", "benchmark", true, limiter, audit);
        optInDemo.enforceStartupCredentialPolicy();

        SecurityConfig strongProd = new SecurityConfig(
                true, "admin", "Prod#StrongPassphrase2026!", false, limiter, audit);
        strongProd.enforceStartupCredentialPolicy();
    }

    @Test
    void loginRateLimiterBlocksAfterFiveFailuresAndPreventsMatrixParamBypass() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(5, 60, fixedClock);
        AtomicInteger auditCount = new AtomicInteger();
        OncePerRequestFilter filter = limiter.createLoginFilter((ip, retrySec) -> auditCount.incrementAndGet());
        FilterChain passChain = (req, res) -> {};

        for (int i = 0; i < 5; i++) {
            limiter.recordFailure("10.0.0.42");
        }

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/login;jsessionid=1234");
        req.setServletPath("/login");
        req.setRemoteAddr("10.0.0.42");
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, passChain);
        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isEqualTo("60");
        assertThat(auditCount.get()).isEqualTo(1);
    }

    @Test
    void corruptConfigCreatesSingleForensicBackupAndLocksWrites(@TempDir Path tempDir) throws Exception {
        SecretCryptoService crypto = new SecretCryptoService(tempDir.toString(), "test-master-key-123456");
        Path configFile = tempDir.resolve("benchmarker-config.json");
        String corruptPayload = "{ \"brokenJson\": true, ";
        Files.writeString(configFile, corruptPayload, StandardCharsets.UTF_8);

        ConfigStorageService storage = new ConfigStorageService(mapper, crypto, tempDir.toString());

        assertThatThrownBy(storage::getPublicSettings)
                .isInstanceOf(ConfigurationCorruptException.class)
                .hasMessageContaining("corrupt");

        assertThatThrownBy(() -> storage.saveAuthProfile(Map.of("name", "New", "username", "user")))
                .isInstanceOf(ConfigurationCorruptException.class);

        // Original file must NEVER be overwritten with defaults
        assertThat(Files.readString(configFile, StandardCharsets.UTF_8)).isEqualTo(corruptPayload);

        try (Stream<Path> files = Files.list(tempDir)) {
            List<Path> backups = files
                    .filter(p -> p.getFileName().toString().startsWith("benchmarker-config.json.corrupt-"))
                    .toList();
            assertThat(backups).hasSize(1);
            assertThat(Files.readString(backups.getFirst(), StandardCharsets.UTF_8)).isEqualTo(corruptPayload);
        }
    }

    @Test
    void wrongMasterKeyThrowsCredentialDecryptionExceptionInsteadOfEmptyString(@TempDir Path tempDir) {
        SecretCryptoService writerCrypto = new SecretCryptoService(tempDir.toString(), "first-master-key-123");
        String ciphertext = writerCrypto.encrypt("TopSecretBrokerPass!");

        SecretCryptoService wrongKeyCrypto = new SecretCryptoService(tempDir.toString(), "different-master-key-456");
        assertThatThrownBy(() -> wrongKeyCrypto.decrypt(ciphertext))
                .isInstanceOf(CredentialDecryptionException.class);
    }

    @Test
    void resolveRuntimeConfigPreventsStoredCredentialExfiltrationToArbitraryHosts(@TempDir Path tempDir) {
        SecretCryptoService crypto = new SecretCryptoService(tempDir.toString(), "prod-master-key-12345");
        ConfigStorageService storage = new ConfigStorageService(mapper, crypto, tempDir.toString());

        storage.saveAuthProfile(Map.of(
                "id", "auth-prod",
                "name", "Prod Auth",
                "username", "prod-user",
                "password", "SuperSecretProdPass!"
        ));
        storage.saveBrokerProfile(Map.of(
                "id", "brk-prod",
                "name", "Prod Broker",
                "brokerType", "ARTEMIS",
                "protocol", "CORE",
                "brokerUrl", "ssl://prod-broker.internal:61617",
                "authProfileId", "auth-prod"
        ));

        // 4A: Ad-hoc URL trying to steal auth-prod without brokerProfileId
        Map<String, String> attackAdHoc = new LinkedHashMap<>(Map.of(
                "authProfileId", "auth-prod",
                "brokerUrl", "tcp://attacker.evil.test:61616"
        ));
        assertThatThrownBy(() -> storage.resolveRuntimeConfig(attackAdHoc))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(attackAdHoc).doesNotContainKey("password");

        // 4B: Saved brokerProfileId with overridden brokerUrl
        Map<String, String> attackUrlOverride = new LinkedHashMap<>(Map.of(
                "brokerProfileId", "brk-prod",
                "brokerUrl", "tcp://attacker.evil.test:61616"
        ));
        assertThatThrownBy(() -> storage.resolveRuntimeConfig(attackUrlOverride))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(attackUrlOverride).doesNotContainKey("password");

        // 4C: Saved brokerProfileId with injected HA failover node or TLS verifyHost=false downgrade
        Map<String, String> attackFailoverNode = new LinkedHashMap<>(Map.of(
                "brokerProfileId", "brk-prod",
                "haEnabled", "true",
                "additionalNodes", "tcp://attacker.evil.test:61616"
        ));
        assertThatThrownBy(() -> storage.resolveRuntimeConfig(attackFailoverNode))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, String> attackTlsDowngrade = new LinkedHashMap<>(Map.of(
                "brokerProfileId", "brk-prod",
                "verifyHost", "false"
        ));
        assertThatThrownBy(() -> storage.resolveRuntimeConfig(attackTlsDowngrade))
                .isInstanceOf(IllegalArgumentException.class);

        // Legitimate execution using saved profile + safe ad-hoc tuning succeeds
        Map<String, String> validRun = new LinkedHashMap<>(Map.of(
                "brokerProfileId", "brk-prod",
                "reconnectAttempts", "10"
        ));
        storage.resolveRuntimeConfig(validRun);
        assertThat(validRun.get("brokerUrl")).isEqualTo("ssl://prod-broker.internal:61617");
        assertThat(validRun.get("username")).isEqualTo("prod-user");
        assertThat(validRun.get("password")).isEqualTo("SuperSecretProdPass!");
    }

    @Test
    void brokerHostGuardBlocksAzureOciNat64AndUnresolvableHostsWhenRequired() {
        BrokerHostGuard.HostResolver testResolver = host -> switch (host) {
            case "azure-wire.test" -> new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte) 168, 63, (byte) 129, 16})};
            case "oci-imds.test" -> new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte) 192, 0, 0, (byte) 192})};
            case "unresolvable.test" -> throw new UnknownHostException(host);
            default -> InetAddress.getAllByName(host);
        };

        BrokerHostGuard strictGuard = new BrokerHostGuard(testResolver, true, false, false);

        assertThatThrownBy(() -> strictGuard.validateEffectiveUri("tcp://azure-wire.test:80"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> strictGuard.validateEffectiveUri("tcp://oci-imds.test:80"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> strictGuard.validateEffectiveUri("tcp://[64:ff9b::a9fe:a9fe]:80"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> strictGuard.validateEffectiveUri("tcp://unresolvable.test:61616"))
                .isInstanceOf(SecurityException.class);
    }
}
