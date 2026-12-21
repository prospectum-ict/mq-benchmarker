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

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.EngineLifecycleState;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.StartOutcome;
import nl.prospectumict.mqbenchmarker.BenchmarkEngine.StartStatus;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector;
import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeasurementAccuracyIntegrationTest {

    private static EmbeddedActiveMQ embeddedBroker;
    private static int brokerPort;
    private static String brokerUri;

    @BeforeAll
    static void startEmbeddedBroker(@TempDir Path tempDir) throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            brokerPort = socket.getLocalPort();
        }
        brokerUri = "tcp://127.0.0.1:" + brokerPort;

        Configuration config = new ConfigurationImpl()
                .setPersistenceEnabled(false)
                .setSecurityEnabled(false)
                .setJournalDirectory(tempDir.resolve("journal").toString())
                .setBindingsDirectory(tempDir.resolve("bindings").toString())
                .setLargeMessagesDirectory(tempDir.resolve("largemessages").toString())
                .setPagingDirectory(tempDir.resolve("paging").toString())
                .addAcceptorConfiguration("tcp", brokerUri);

        embeddedBroker = new EmbeddedActiveMQ();
        embeddedBroker.setConfiguration(config);
        embeddedBroker.start();
    }

    @AfterAll
    static void stopEmbeddedBroker() throws Exception {
        if (embeddedBroker != null) {
            embeddedBroker.stop();
        }
    }

    @Test
    void defaultRawPayloadUsesExactBytesMessageWhileTextOptInRemainsAvailable() throws Exception {
        BenchmarkEngine engine = new BenchmarkEngine();

        Map<String, String> bytesConfig = baseBrokerConfig();
        bytesConfig.put("role", "SENDER");
        bytesConfig.put("queuePattern", "accuracy.parity.bytes");
        bytesConfig.put("queues", "1");
        bytesConfig.put("producerThreads", "1");
        bytesConfig.put("payloadSize", "384");
        bytesConfig.put("persistent", "false");

        StartOutcome startedBytes = engine.start(bytesConfig);
        assertTrue(startedBytes.isStarted(), startedBytes.message());
        try {
            awaitCondition(5_000L, () -> statLong(engine, "produced") >= 3L);
        } finally {
            stopAndAwaitIdle(engine);
        }

        try (ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(brokerUri);
             Connection conn = cf.createConnection();
             Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            conn.start();
            Queue q = session.createQueue("accuracy.parity.bytes");
            try (MessageConsumer consumer = session.createConsumer(q)) {
                Message received = consumer.receive(3_000L);
                assertNotNull(received, "Expected produced message on accuracy.parity.bytes");
                BytesMessage bm = assertInstanceOf(BytesMessage.class, received);
                assertEquals(384L, bm.getBodyLength(), "Default raw payload must carry exact byte length");
            }
        }

        Map<String, String> textConfig = baseBrokerConfig();
        textConfig.put("role", "SENDER");
        textConfig.put("queuePattern", "accuracy.parity.text");
        textConfig.put("queues", "1");
        textConfig.put("producerThreads", "1");
        textConfig.put("payloadSize", "384");
        textConfig.put("payloadFormat", "TEXT");
        textConfig.put("persistent", "false");

        StartOutcome startedText = engine.start(textConfig);
        assertTrue(startedText.isStarted(), startedText.message());
        try {
            awaitCondition(5_000L, () -> statLong(engine, "produced") >= 3L);
        } finally {
            stopAndAwaitIdle(engine);
        }

        try (ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(brokerUri);
             Connection conn = cf.createConnection();
             Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            conn.start();
            Queue q = session.createQueue("accuracy.parity.text");
            try (MessageConsumer consumer = session.createConsumer(q)) {
                Message received = consumer.receive(3_000L);
                assertNotNull(received, "Expected produced message on accuracy.parity.text");
                TextMessage tm = assertInstanceOf(TextMessage.class, received);
                String body = tm.getText();
                assertNotNull(body);
                assertEquals(384, body.length());
            }
        }
    }

    @Test
    void selfContainedRoundtripExecutesClosedLoopRttWithBoundedInFlightCount() throws Exception {
        BenchmarkEngine engine = new BenchmarkEngine();

        Map<String, String> rtConfig = baseBrokerConfig();
        rtConfig.put("role", "ROUNDTRIP");
        rtConfig.put("queuePattern", "accuracy.rt.req.{n}");
        rtConfig.put("replyQueuePattern", "accuracy.rt.rep.{n}");
        rtConfig.put("queues", "2");
        rtConfig.put("producerThreads", "4");
        rtConfig.put("consumerThreads", "2");
        rtConfig.put("maxConnections", "2");
        rtConfig.put("payloadSize", "256");
        rtConfig.put("replyPayloadSize", "128");
        rtConfig.put("persistent", "false");

        StartOutcome outcome = engine.start(rtConfig);
        assertTrue(outcome.isStarted(), outcome.message());
        try {
            awaitCondition(8_000L, () ->
                    statLong(engine, "consumed") >= 25L && statLong(engine, "elapsedSec") >= 1L);

            assertEquals("REQUEST_REPLY_RTT_US", engine.getStats().get("latencyMetric"));
            assertTrue(statDouble(engine, "p50Micros") > 0.0,
                    "Expected positive closed-loop RTT p50 latency in microseconds");
            assertTrue(statInt(engine, "activeProducerConnections") <= 2);
            assertTrue(statInt(engine, "activeConsumerConnections") <= 2);
            assertTrue(statInt(engine, "activeResponderConnections") <= 2);
        } finally {
            stopAndAwaitIdle(engine);
        }

        long produced = statLong(engine, "produced");
        long consumed = statLong(engine, "consumed");
        assertTrue(consumed >= 25L, "Expected at least 25 completed round-trips");
        assertTrue(produced >= consumed && (produced - consumed) <= 4L,
                "Closed-loop ROUNDTRIP with 4 requester workers must bound in-flight delta to <= 4 (produced="
                        + produced + ", consumed=" + consumed + ")");
    }

    @Test
    void responderHonorsConfiguredPersistenceReplySizeAndTelemetrySentRate() throws Exception {
        BenchmarkEngine engine = new BenchmarkEngine();

        Map<String, String> respConfig = baseBrokerConfig();
        respConfig.put("role", "RESPONDER");
        respConfig.put("queuePattern", "accuracy.responder.req");
        respConfig.put("replyQueuePattern", "accuracy.responder.rep");
        respConfig.put("queues", "1");
        respConfig.put("consumerThreads", "1");
        respConfig.put("payloadSize", "512");
        respConfig.put("replyPayloadSize", "320");
        respConfig.put("persistent", "true");
        respConfig.put("txEnabled", "true");

        StartOutcome outcome = engine.start(respConfig);
        assertTrue(outcome.isStarted(), outcome.message());
        try (ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(brokerUri);
             Connection conn = cf.createConnection();
             Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            conn.start();
            Queue reqQueue = session.createQueue("accuracy.responder.req");
            Queue repQueue = session.createQueue("accuracy.responder.rep");

            try (MessageProducer reqProducer = session.createProducer(reqQueue);
                 MessageConsumer repConsumer = session.createConsumer(repQueue)) {
                BytesMessage request = session.createBytesMessage();
                request.writeBytes(new byte[512]);
                request.setJMSReplyTo(repQueue);
                request.setJMSCorrelationID("corr-accuracy-1");
                reqProducer.send(request);

                Message rawReply = repConsumer.receive(5_000L);
                assertNotNull(rawReply, "Expected reply from transactional RESPONDER");
                BytesMessage reply = assertInstanceOf(BytesMessage.class, rawReply);
                assertEquals("corr-accuracy-1", reply.getJMSCorrelationID());
                assertEquals(320L, reply.getBodyLength(), "RESPONDER must honor configured replyPayloadSize");
                assertEquals(DeliveryMode.PERSISTENT, reply.getJMSDeliveryMode(),
                        "RESPONDER must honor configured persistent DeliveryMode");
            }
        } finally {
            stopAndAwaitIdle(engine);
        }
    }

    @Test
    void consumerPoolStrictlyHonorsMaxConnectionsCapAcrossManyShardedQueues() throws Exception {
        BenchmarkEngine engine = new BenchmarkEngine();

        Map<String, String> capConfig = baseBrokerConfig();
        capConfig.put("role", "BOTH");
        capConfig.put("queuePattern", "accuracy.cap.q.{n}");
        capConfig.put("queues", "12");
        capConfig.put("producerThreads", "6");
        capConfig.put("consumerThreads", "1");
        capConfig.put("maxConnections", "2");
        capConfig.put("payloadSize", "128");
        capConfig.put("persistent", "false");
        capConfig.put("targetRateMsgPerSec", "400");

        StartOutcome outcome = engine.start(capConfig);
        assertTrue(outcome.isStarted(), outcome.message());
        try {
            awaitCondition(8_000L, () -> {
                Map<String, Object> s = engine.getStats();
                Object phase = s.get("phase");
                long consumed = s.get("consumed") instanceof Number n ? n.longValue() : 0L;
                return Boolean.TRUE.equals(s.get("running"))
                        && !"CONNECTING".equals(phase)
                        && !"SCALING".equals(phase)
                        && consumed >= 20L;
            });

            int prodConns = statInt(engine, "activeProducerConnections");
            int consConns = statInt(engine, "activeConsumerConnections");
            int totalConns = statInt(engine, "activeTotalConnections");

            assertEquals(2, prodConns, "Producer connections must cap at maxConnections=2");
            assertEquals(2, consConns,
                    "Consumer connections across 12 sharded queues must multiplex onto maxConnections=2");
            assertEquals(4, totalConns, "Total connections must equal producer + consumer physical slots");
            awaitCondition(3_000L, () -> embeddedBroker.getActiveMQServer().getConnectionCount() <= 4);
        } finally {
            stopAndAwaitIdle(engine);
        }
    }

    @Test
    void replyDrivenTelemetryAndConfigGuardRejectUnansweredOrIdenticalReplyQueues() throws Exception {
        BenchmarkEngine engine = new BenchmarkEngine();
        Map<String, String> badConfig = baseBrokerConfig();
        badConfig.put("role", "ROUNDTRIP");
        badConfig.put("queuePattern", "same.queue.{n}");
        badConfig.put("replyQueuePattern", "same.queue.{n}");

        StartOutcome rejected = engine.start(badConfig);
        assertEquals(StartStatus.INVALID_CONFIG, rejected.status());
        assertEquals("REQUEST_REPLY_RTT_US", BenchmarkEngine.resolveLatencyMetric("ROUNDTRIP", false));

        for (String replyRole : new String[]{"REQUESTER", "ROUNDTRIP"}) {
            RunTelemetryCollector collector = new RunTelemetryCollector(replyRole);
            collector.beginStepMeasurement();
            collector.recordProduced(1024, 0L);
            collector.recordProduced(1024, 0L);
            Thread.sleep(15L);
            collector.harvestTick(1, "MEASURING", 1, 2, 2);

            SweepStepSummary summary = collector.summarizeStep(0, 2, 2);
            assertEquals(0.0, summary.primaryMsgPerSec(),
                    replyRole + " must report 0.0 primary msg/s when zero replies were received");
            assertEquals(0L, collector.getStepPrimaryBytesTotal(),
                    replyRole + " must accumulate 0 primary bytes when zero replies were received");
        }
    }

    private static Map<String, String> baseBrokerConfig() {
        Map<String, String> cfg = new LinkedHashMap<>();
        cfg.put("protocol", "CORE");
        cfg.put("host", "127.0.0.1");
        cfg.put("port", String.valueOf(brokerPort));
        cfg.put("brokerUrl", brokerUri);
        cfg.put("username", "artemis");
        cfg.put("password", "artemis");
        return cfg;
    }

    private static long statLong(BenchmarkEngine engine, String key) {
        Object val = engine.getStats().get(key);
        return val instanceof Number n ? n.longValue() : 0L;
    }

    private static int statInt(BenchmarkEngine engine, String key) {
        Object val = engine.getStats().get(key);
        return val instanceof Number n ? n.intValue() : 0;
    }

    private static double statDouble(BenchmarkEngine engine, String key) {
        Object val = engine.getStats().get(key);
        return val instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static void awaitCondition(long timeoutMs, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25L);
        }
        assertTrue(condition.getAsBoolean(), "Timed out after " + timeoutMs + " ms awaiting benchmark condition");
    }

    private static void stopAndAwaitIdle(BenchmarkEngine engine) throws InterruptedException {
        engine.stop();
        awaitCondition(8_000L, () -> engine.getLifecycleState() == EngineLifecycleState.IDLE);
    }
}
