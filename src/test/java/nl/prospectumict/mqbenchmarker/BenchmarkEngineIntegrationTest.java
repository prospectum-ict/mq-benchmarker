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

import jakarta.jms.Connection;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.EngineLifecycleState;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.StartOutcome;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.StartStatus;
import nl.prospectumict.mqbenchmarker.reports.RunReport;
import nl.prospectumict.mqbenchmarker.reports.RunReportRepository;
import nl.prospectumict.mqbenchmarker.security.BrokerHostGuard;
import nl.prospectumict.mqbenchmarker.security.LoginRateLimiter;
import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.security.username=it-admin",
                "app.security.password=IntegrationTest#Strong2026!",
                "app.master.key=IntegrationTest#MasterKey2026!"
        }
)
class BenchmarkEngineIntegrationTest {

    private static Path springConfigDir;
    private static Path artemisWorkDir;
    private static EmbeddedActiveMQ embeddedBroker;
    private static int brokerPort;

    @Autowired
    private Environment environment;

    @Autowired
    private LoginRateLimiter loginRateLimiter;

    @Autowired
    private BenchmarkEngine springEngine;

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) throws Exception {
        if (springConfigDir == null) {
            springConfigDir = Files.createTempDirectory("mqbench-spring-it-");
        }
        registry.add("app.config.dir", () -> springConfigDir.toString());
    }

    @BeforeAll
    static void startEmbeddedArtemisBroker() throws Exception {
        artemisWorkDir = Files.createTempDirectory("mqbench-artemis-it-");
        try (ServerSocket probe = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            brokerPort = probe.getLocalPort();
        }

        Configuration config = new ConfigurationImpl()
                .setPersistenceEnabled(false)
                .setSecurityEnabled(false)
                .setJMXManagementEnabled(false)
                .setJournalDirectory(artemisWorkDir.resolve("journal").toString())
                .setBindingsDirectory(artemisWorkDir.resolve("bindings").toString())
                .setLargeMessagesDirectory(artemisWorkDir.resolve("largemessages").toString())
                .setPagingDirectory(artemisWorkDir.resolve("paging").toString())
                .addAcceptorConfiguration("tcp-multi", "tcp://127.0.0.1:" + brokerPort)
                .addAddressSetting("#", new AddressSettings()
                        .setAutoCreateAddresses(true)
                        .setAutoCreateQueues(true));

        embeddedBroker = new EmbeddedActiveMQ();
        embeddedBroker.setConfiguration(config);
        embeddedBroker.start();
    }

    @AfterEach
    void resetSharedState() {
        loginRateLimiter.clearFailures("127.0.0.1");
        loginRateLimiter.clearFailures("0:0:0:0:0:0:0:1");
        loginRateLimiter.clearFailures("::1");
        springEngine.shutdownEngine();
    }

    @AfterAll
    static void stopEmbeddedArtemisBroker() throws Exception {
        if (embeddedBroker != null) {
            embeddedBroker.stop();
        }
    }

    @Test
    void defaultPurgeIsFalseAndReceiverRecordsWallClockMillis(@TempDir Path tempDir) throws Exception {
        String queueName = "benchmark.it.nopurge";

        // Pre-seed 5 messages onto the broker queue before starting SENDER
        try (ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory("tcp://127.0.0.1:" + brokerPort);
             Connection conn = cf.createConnection();
             Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            Queue q = session.createQueue(queueName);
            try (MessageProducer prod = session.createProducer(q)) {
                for (int i = 0; i < 5; i++) {
                    prod.send(session.createTextMessage("pre-existing-" + i));
                }
            }
        }

        RunReportRepository repo = new RunReportRepository(new ObjectMapper(), tempDir.toString(), 20);
        BenchmarkEngine engine = new BenchmarkEngine(repo, new BrokerHostGuard());
        try {
            // Omit 'purgeQueues' completely — Finding 5 requires pre-existing 5 messages to survive
            StartOutcome sendStart = engine.start(Map.ofEntries(
                    entry("brokerUrl", "tcp://127.0.0.1:" + brokerPort),
                    entry("protocol", "CORE"),
                    entry("role", "SENDER"),
                    entry("queuePattern", queueName),
                    entry("queues", "1"),
                    entry("producerThreads", "1"),
                    entry("stopCondition", "messages"),
                    entry("totalMessages", "15"),
                    entry("payloadSize", "256"),
                    entry("persistent", "false")
            ));
            assertThat(sendStart.isStarted()).isTrue();
            awaitEngineIdle(engine, Duration.ofSeconds(10));
            assertThat((Long) engine.getStats().get("produced")).isEqualTo(15L);

            // Consume all 5 + 15 = 20 messages via RECEIVER role and inspect saved RunReport
            StartOutcome recvStart = engine.start(Map.ofEntries(
                    entry("brokerUrl", "tcp://127.0.0.1:" + brokerPort),
                    entry("protocol", "CORE"),
                    entry("role", "RECEIVER"),
                    entry("queuePattern", queueName),
                    entry("queues", "1"),
                    entry("consumerThreads", "1"),
                    entry("stopCondition", "messages"),
                    entry("totalMessages", "20")
            ));
            assertThat(recvStart.isStarted()).isTrue();
            awaitEngineIdle(engine, Duration.ofSeconds(10));
            assertThat((Long) engine.getStats().get("consumed")).isGreaterThanOrEqualTo(20L);

            String runId = (String) engine.getStats().get("lastCompletedRunId");
            assertThat(runId).isNotBlank();
            RunReport saved = repo.findById(runId).orElseThrow();
            assertThat(saved.workload().latencyUnit()).isEqualTo("ms");
            assertThat(saved.workload().latencyMetric()).isEqualTo("JMS_TIMESTAMP_TRANSIT_WALLCLOCK_MS");
        } finally {
            engine.shutdownEngine();
        }
    }

    @Test
    void amqpRequesterAndResponderWithSessionCachedProducerCompleteRoundTrips(@TempDir Path tempDir) throws Exception {
        RunReportRepository reqRepo = new RunReportRepository(new ObjectMapper(), tempDir.toString(), 20);
        BenchmarkEngine responderEngine = new BenchmarkEngine(null, new BrokerHostGuard());
        BenchmarkEngine requesterEngine = new BenchmarkEngine(reqRepo, new BrokerHostGuard());

        try {
            // Start RESPONDER with 1 consumer session over AMQP 1.0 to exercise CachedReplySender reuse (Finding 9)
            StartOutcome respStart = responderEngine.start(Map.ofEntries(
                    entry("brokerUrl", "amqp://127.0.0.1:" + brokerPort),
                    entry("protocol", "AMQP"),
                    entry("role", "RESPONDER"),
                    entry("queuePattern", "benchmark.it.amqp.rr"),
                    entry("replyQueuePattern", "benchmark.it.amqp.rr.REPLY"),
                    entry("queues", "1"),
                    entry("consumerThreads", "1"),
                    entry("stopCondition", "time"),
                    entry("duration", "15")
            ));
            assertThat(respStart.isStarted()).isTrue();

            StartOutcome reqStart = requesterEngine.start(Map.ofEntries(
                    entry("brokerUrl", "amqp://127.0.0.1:" + brokerPort),
                    entry("protocol", "AMQP"),
                    entry("role", "REQUESTER"),
                    entry("queuePattern", "benchmark.it.amqp.rr"),
                    entry("replyQueuePattern", "benchmark.it.amqp.rr.REPLY"),
                    entry("queues", "1"),
                    entry("producerThreads", "1"),
                    entry("consumerThreads", "1"),
                    entry("stopCondition", "time"),
                    entry("duration", "2"),
                    entry("targetRateMsgPerSec", "25"),
                    entry("payloadSize", "256"),
                    entry("persistent", "false")
            ));
            assertThat(reqStart.isStarted()).isTrue();

            awaitEngineIdle(requesterEngine, Duration.ofSeconds(12));
            responderEngine.stop();
            awaitEngineIdle(responderEngine, Duration.ofSeconds(10));

            long repliesReceived = (Long) requesterEngine.getStats().get("consumed");
            long repliesSent = (Long) responderEngine.getStats().get("produced");
            assertThat(repliesSent).isGreaterThanOrEqualTo(5L);
            assertThat(repliesReceived).isGreaterThanOrEqualTo(5L);

            String reqRunId = (String) requesterEngine.getStats().get("lastCompletedRunId");
            RunReport report = reqRepo.findById(reqRunId).orElseThrow();
            assertThat(report.workload().pacingMode()).isEqualTo("OPEN_LOOP");
            assertThat(report.workload().latencyMetric()).isEqualTo("REQUEST_REPLY_RTT_US");
            assertThat(report.stepSummaries().getFirst().p50Micros()).isGreaterThan(0.0);
        } finally {
            requesterEngine.shutdownEngine();
            responderEngine.shutdownEngine();
        }
    }

    @Test
    void stopIsNonBlockingDuringHangingBrokerHandshakeAndPreventsStartStopRace() throws Exception {
        List<Socket> acceptedBlackholeSockets = new CopyOnWriteArrayList<>();
        try (ServerSocket blackhole = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            int blackholePort = blackhole.getLocalPort();
            Thread acceptor = Thread.ofVirtual().start(() -> {
                while (!blackhole.isClosed()) {
                    try {
                        acceptedBlackholeSockets.add(blackhole.accept());
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });

            BenchmarkEngine engine = new BenchmarkEngine(null, new BrokerHostGuard());
            try {
                StartOutcome firstStart = engine.start(Map.of(
                        "brokerUrl", "tcp://127.0.0.1:" + blackholePort,
                        "protocol", "CORE",
                        "role", "SENDER",
                        "stopCondition", "time",
                        "duration", "30"
                ));
                assertThat(firstStart.isStarted()).isTrue();

                // Wait briefly until the TCP socket is accepted and createConnection() is mid-handshake
                Thread.sleep(120L);

                // Finding 14: Concurrent start while active must immediately return CONFLICT
                StartOutcome duplicateStart = engine.start(Map.of(
                        "brokerUrl", "tcp://127.0.0.1:" + brokerPort,
                        "protocol", "CORE"
                ));
                assertThat(duplicateStart.status()).isEqualTo(StartStatus.CONFLICT);

                // Finding 11: stop() must return immediately without blocking on the handshake monitor
                long t0 = System.nanoTime();
                engine.stop();
                long stopElapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                assertThat(stopElapsedMs).isLessThan(300L);

                for (Socket s : acceptedBlackholeSockets) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
                blackhole.close();
                acceptor.join(1_000L);

                awaitEngineIdle(engine, Duration.ofSeconds(8));

                // Finding 12: Subsequent valid run right after teardown must succeed cleanly without interference
                StartOutcome cleanFollowUp = engine.start(Map.ofEntries(
                        entry("brokerUrl", "tcp://127.0.0.1:" + brokerPort),
                        entry("protocol", "CORE"),
                        entry("role", "BOTH"),
                        entry("queuePattern", "benchmark.it.followup"),
                        entry("queues", "1"),
                        entry("producerThreads", "1"),
                        entry("consumerThreads", "1"),
                        entry("stopCondition", "messages"),
                        entry("totalMessages", "10"),
                        entry("persistent", "false")
                ));
                assertThat(cleanFollowUp.isStarted()).isTrue();
                awaitEngineIdle(engine, Duration.ofSeconds(10));
                assertThat((Long) engine.getStats().get("produced")).isEqualTo(10L);
            } finally {
                for (Socket s : acceptedBlackholeSockets) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
                engine.shutdownEngine();
            }
        }
    }

    @Test
    void httpFilterChainEnforcesCsrfRateLimitingAndIgnoresSpoofedForwardedFor() throws Exception {
        int httpPort = Integer.parseInt(environment.getRequiredProperty("local.server.port"));
        String baseUrl = "http://127.0.0.1:" + httpPort;
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        SimpleCookieJar jar = new SimpleCookieJar();

        // 1. Pre-login GET /login.html issues XSRF-TOKEN cookie
        HttpResponse<String> loginPage = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/login.html")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        jar.absorb(loginPage);
        String csrf = jar.get("XSRF-TOKEN");
        assertThat(csrf).isNotBlank();

        // 2. Five failed logins with DIFFERENT spoofed X-Forwarded-For headers must still bucket under 127.0.0.1
        for (int attempt = 1; attempt <= 5; attempt++) {
            HttpResponse<String> failRes = postFormLogin(
                    client, baseUrl, jar, csrf, "it-admin", "wrong-pass-" + attempt, "198.51.100." + attempt);
            jar.absorb(failRes);
            if (!jar.get("XSRF-TOKEN").isEmpty()) {
                csrf = jar.get("XSRF-TOKEN");
            }
            assertThat(failRes.statusCode()).isEqualTo(302);
        }

        // 3. Sixth attempt is rate-limited with HTTP 429 despite fresh spoofed X-Forwarded-For header (Findings 1 & 2)
        HttpResponse<String> throttledRes = postFormLogin(
                client, baseUrl, jar, csrf, "it-admin", "wrong-pass-6", "203.0.113.250");
        assertThat(throttledRes.statusCode()).isEqualTo(429);
        assertThat(throttledRes.headers().firstValue("Retry-After")).isPresent();

        // 4. Clear throttle, sign in validly, verify CSRF enforcement (403) and locked driver API (409)
        loginRateLimiter.clearFailures("127.0.0.1");
        HttpResponse<String> okLogin = postFormLogin(
                client, baseUrl, jar, csrf, "it-admin", "IntegrationTest#Strong2026!", null);
        jar.absorb(okLogin);
        assertThat(okLogin.statusCode()).isEqualTo(302);
        assertThat(okLogin.headers().firstValue("Location").orElse("")).contains("index.html");

        HttpResponse<String> settingsGet = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/settings"))
                        .header("Cookie", jar.cookieHeader())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        jar.absorb(settingsGet);
        assertThat(settingsGet.statusCode()).isEqualTo(200);
        String postLoginCsrf = jar.get("XSRF-TOKEN");
        assertThat(postLoginCsrf).isNotBlank();

        HttpResponse<String> noCsrfPost = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/benchmark/stop"))
                        .header("Cookie", jar.cookieHeader())
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(noCsrfPost.statusCode()).isEqualTo(403);

        HttpResponse<String> lockedDriverToggle = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/drivers/jms-artemis-core/toggle"))
                        .header("Cookie", jar.cookieHeader())
                        .header("X-XSRF-TOKEN", postLoginCsrf)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"enabled\":false}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(lockedDriverToggle.statusCode()).isEqualTo(409);
    }

    private static HttpResponse<String> postFormLogin(
            HttpClient client,
            String baseUrl,
            SimpleCookieJar jar,
            String csrf,
            String user,
            String pass,
            String spoofedXff
    ) throws Exception {
        String form = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(pass, StandardCharsets.UTF_8);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Cookie", jar.cookieHeader())
                .header("X-XSRF-TOKEN", csrf);
        if (spoofedXff != null) {
            builder.header("X-Forwarded-For", spoofedXff);
        }
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitEngineIdle(BenchmarkEngine engine, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (engine.getLifecycleState() != EngineLifecycleState.IDLE && System.nanoTime() < deadline) {
            Thread.sleep(25L);
        }
        assertThat(engine.getLifecycleState()).isEqualTo(EngineLifecycleState.IDLE);
    }

    private static final class SimpleCookieJar {
        private final Map<String, String> cookies = new LinkedHashMap<>();

        void absorb(HttpResponse<?> response) {
            for (String header : response.headers().allValues("Set-Cookie")) {
                int semi = header.indexOf(';');
                String pair = semi >= 0 ? header.substring(0, semi) : header;
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || header.toLowerCase().contains("max-age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }

        String get(String name) {
            return cookies.getOrDefault(name, "");
        }

        String cookieHeader() {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, String> entry : cookies.entrySet()) {
                parts.add(entry.getKey() + "=" + entry.getValue());
            }
            return String.join("; ", parts);
        }
    }
}
