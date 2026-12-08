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

import jakarta.annotation.PreDestroy;
import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.DeliveryMode;
import jakarta.jms.Destination;
import jakarta.jms.JMSException;
import jakarta.jms.JMSSecurityException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope;
import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope.JmsProperty;
import nl.prospectumict.mqbenchmarker.envelope.CompiledXmlEnvelope.RenderedEnvelope;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig;
import nl.prospectumict.mqbenchmarker.envelope.XmlEnvelopeConfig.JmsPayloadFormat;
import nl.prospectumict.mqbenchmarker.envelope.XsdEnvelopeParser;
import nl.prospectumict.mqbenchmarker.envelope.XsdSchemaDescriptor;
import nl.prospectumict.mqbenchmarker.headers.CompiledCustomHeaders;
import nl.prospectumict.mqbenchmarker.headers.CustomHeadersConfig;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder.BuildResult;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriConfig;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.messaginghub.pooled.jms.JmsPoolConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.jms.listener.SessionAwareMessageListener;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class BenchmarkEngine implements SessionAwareMessageListener<Message> {

    private static final Logger logger = LoggerFactory.getLogger(BenchmarkEngine.class);
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_LOG_LINES = 15;
    private static final long RECONNECT_LOG_THROTTLE_MS = 5_000L;

    private final XsdEnvelopeParser xsdParser = new XsdEnvelopeParser();
    private final ConcurrentLinkedDeque<String> uiLogs = new ConcurrentLinkedDeque<>();
    private final List<DefaultMessageListenerContainer> consumerContainers = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService watchdogExecutor;

    private volatile JmsPoolConnectionFactory pooledConnectionFactory;
    private volatile ConnectionFactory underlyingConnectionFactory;
    private volatile ExecutorService producerExecutor;

    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final AtomicBoolean isPurging = new AtomicBoolean(false);
    private final AtomicBoolean isStopping = new AtomicBoolean(false);
    private final AtomicBoolean inReconnectWindow = new AtomicBoolean(false);

    private final AtomicLong producedCount = new AtomicLong(0);
    private final AtomicLong consumedCount = new AtomicLong(0);
    private final AtomicLong claimedMessages = new AtomicLong(0);
    private final AtomicLong lastReconnectLogMs = new AtomicLong(0);
    private final AtomicInteger activeProducers = new AtomicInteger(0);

    private long lastProduced = 0;
    private long lastConsumed = 0;

    private volatile long currentProducedRate = 0;
    private volatile long currentConsumedRate = 0;
    private volatile long startTime = 0;
    private volatile long endTime = 0;

    private volatile int targetDurationSec = 0;
    private volatile long targetMessageCount = 0;
    private volatile boolean isTimeBased = false;
    private volatile String currentRole = "BOTH";

    public BenchmarkEngine() {
        addUiLog("[READY] Application started successfully. Ready for use.");

        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "benchmark-watchdog");
            t.setDaemon(true);
            return t;
        });
        this.watchdogExecutor.scheduleAtFixedRate(this::runWatchdogTick, 1, 1, TimeUnit.SECONDS);
    }

    private void runWatchdogTick() {
        try {
            if ((isRunning.get() || isStopping.get()) && !isPurging.get()) {
                long p = producedCount.get();
                long c = consumedCount.get();
                currentProducedRate = Math.max(0, p - lastProduced);
                currentConsumedRate = Math.max(0, c - lastConsumed);
                lastProduced = p;
                lastConsumed = c;

                if (isTimeBased && targetDurationSec > 0 && isRunning.get()) {
                    long elapsedSec = (System.currentTimeMillis() - startTime) / 1000;
                    if (elapsedSec >= targetDurationSec) {
                        addUiLog("[LIMIT] Time limit of " + targetDurationSec + "s reached. Initiating shutdown.");
                        stop();
                    }
                }

                if (!isTimeBased && targetMessageCount > 0 && isRunning.get()) {
                    boolean targetReached = false;
                    if ("SENDER".equals(currentRole) || "BOTH".equals(currentRole) || "REQUESTER".equals(currentRole)) {
                        if (p >= targetMessageCount) {
                            targetReached = true;
                        }
                    } else if ("RECEIVER".equals(currentRole) || "RESPONDER".equals(currentRole)) {
                        if (c >= targetMessageCount) {
                            targetReached = true;
                        }
                    }

                    if (targetReached) {
                        addUiLog("[LIMIT] Target count of " + targetMessageCount + " messages reached. Initiating shutdown.");
                        stop();
                    }
                }
            } else if (!isRunning.get() && !isStopping.get() && !isPurging.get() && startTime > 0 && endTime > startTime) {
                long totalSec = Math.max(1, (endTime - startTime) / 1000);
                currentProducedRate = producedCount.get() / totalSec;
                currentConsumedRate = consumedCount.get() / totalSec;
            } else {
                currentProducedRate = 0;
                currentConsumedRate = 0;
            }
        } catch (Exception e) {
            logger.debug("Watchdog tick error: {}", e.getMessage());
        }
    }

    private void addUiLog(String message) {
        logger.info(message);
        String time = LocalTime.now().format(TIME_FORMATTER);
        uiLogs.addLast("[" + time + "] " + message);
        while (uiLogs.size() > MAX_LOG_LINES) {
            uiLogs.pollFirst();
        }
    }

    public synchronized void start(Map<String, String> config) {
        start(config, null, null);
    }

    public synchronized void start(Map<String, String> config, XmlEnvelopeConfig xmlEnvelopeConfig) {
        start(config, xmlEnvelopeConfig, null);
    }

    public synchronized void start(
            Map<String, String> config,
            XmlEnvelopeConfig xmlEnvelopeConfig,
            CustomHeadersConfig customHeadersConfig
    ) {
        String role = config.getOrDefault("role", "BOTH").trim().toUpperCase(Locale.ROOT);
        addUiLog("[INIT] Start request received for Role: " + role);

        if (isRunning.get() || isPurging.get() || isStopping.get()) {
            addUiLog("[WARN] Request ignored: Engine is already active or shutting down.");
            return;
        }

        String username = config.getOrDefault("username", "artemis");
        String password = config.getOrDefault("password", "artemis");

        ConnectionUriConfig uriConfig = ConnectionUriConfig.fromMap(config);
        BuildResult builtUri = ConnectionUriBuilder.build(uriConfig);
        final String effectiveUri = builtUri.effectiveUri();
        final String protocol = builtUri.protocol();
        for (String warning : builtUri.warnings()) {
            addUiLog("[WARN] " + warning);
        }

        final int maxProducerRecoveryAttempts = resolveMaxRecoveryAttempts(builtUri, uriConfig);

        String rawQueuePattern = config.getOrDefault("queuePattern", "benchmark.q.{n}").trim();
        if (rawQueuePattern.isEmpty()) {
            rawQueuePattern = "benchmark.q.{n}";
        }
        String rawReplyPattern = config.getOrDefault("replyQueuePattern", "benchmark.q.{n}.REPLY").trim();
        if (rawReplyPattern.isEmpty()) {
            rawReplyPattern = rawQueuePattern + ".REPLY";
        }
        final String queuePattern = rawQueuePattern;
        final String replyQueuePattern = rawReplyPattern;
        final boolean usesReplyQueues = "BOTH".equals(role) || "REQUESTER".equals(role) || "RESPONDER".equals(role);

        int queues = parseInt(config.get("queues"), 1, 1, 500);
        int maxConnections = parseInt(config.get("maxConnections"), 100, 1, 5000);
        int pThreads = parseInt(config.get("producerThreads"), 1, 1, 1000);
        int cThreads = parseInt(config.get("consumerThreads"), 1, 1, 1000);
        int payloadSize = parseInt(config.get("payloadSize"), 1024, 1, 10_485_760);
        boolean txEnabled = Boolean.parseBoolean(config.getOrDefault("txEnabled", "false"));
        boolean persistent = Boolean.parseBoolean(config.getOrDefault("persistent", "true"));
        boolean doPurge = Boolean.parseBoolean(config.getOrDefault("purgeQueues", "true"));

        final String runId = UUID.randomUUID().toString();

        final CompiledXmlEnvelope compiledEnvelope;
        if (xmlEnvelopeConfig != null && xmlEnvelopeConfig.enabled()) {
            try {
                XsdSchemaDescriptor schema = xsdParser.parse(
                        xmlEnvelopeConfig.xsdContent(),
                        xmlEnvelopeConfig.rootElement()
                );
                compiledEnvelope = CompiledXmlEnvelope.compile(schema, xmlEnvelopeConfig, runId, payloadSize);
                addUiLog("[ENV] Custom XML envelope active (<" + schema.selectedRoot()
                        + ">, " + compiledEnvelope.jmsFormat() + ", runId=" + runId + ")");
            } catch (Exception e) {
                addUiLog("[ERR] Invalid XSD envelope configuration: " + e.getMessage());
                return;
            }
        } else {
            compiledEnvelope = null;
        }

        final CompiledCustomHeaders compiledHeaders;
        if (customHeadersConfig != null && customHeadersConfig.enabled()) {
            try {
                CompiledCustomHeaders candidate = CompiledCustomHeaders.compile(customHeadersConfig, runId);
                compiledHeaders = candidate.isEmpty() ? null : candidate;
                if (compiledHeaders != null) {
                    addUiLog("[HDR] Custom JMS headers active (" + compiledHeaders.size()
                            + " header(s), runId=" + runId + ")");
                }
            } catch (Exception e) {
                addUiLog("[ERR] Invalid custom headers configuration: " + e.getMessage());
                return;
            }
        } else {
            compiledHeaders = null;
        }

        if (queues > 1 && !queuePattern.contains("{n}")) {
            addUiLog("[INFO] Pattern '" + queuePattern + "' has no {n}; appending .1.." + queues + " automatically.");
        }

        String stopCondition = config.getOrDefault("stopCondition", "time");
        isTimeBased = "time".equalsIgnoreCase(stopCondition);
        targetMessageCount = parseLong(config.get("totalMessages"), 0L, 0L, Long.MAX_VALUE);
        targetDurationSec = parseInt(config.get("duration"), 60, 1, 864_000);

        currentRole = role;
        producedCount.set(0);
        consumedCount.set(0);
        claimedMessages.set(0);
        inReconnectWindow.set(false);
        lastReconnectLogMs.set(0);
        lastProduced = 0;
        lastConsumed = 0;
        endTime = 0;

        isPurging.set(doPurge);
        isRunning.set(true);
        startTime = System.currentTimeMillis();

        Thread.ofPlatform().name("benchmark-starter").start(() -> {
            try {
                if ("AMQP".equals(protocol)) {
                    underlyingConnectionFactory = new JmsConnectionFactory(username, password, effectiveUri);
                    String modeLabel = builtUri.haActive() ? "AMQP 1.0 (Failover)" : "AMQP 1.0";
                    addUiLog("[CONN] Connecting via " + modeLabel + " -> " + ConnectionUriBuilder.maskSecrets(effectiveUri));
                } else {
                    underlyingConnectionFactory = new ActiveMQConnectionFactory(effectiveUri, username, password);
                    String modeLabel = builtUri.haActive() ? "Artemis CORE (HA)" : "Artemis CORE";
                    addUiLog("[CONN] Connecting via " + modeLabel + " -> " + ConnectionUriBuilder.maskSecrets(effectiveUri));
                }

                JmsPoolConnectionFactory pool = new JmsPoolConnectionFactory();
                pool.setConnectionFactory(underlyingConnectionFactory);
                pool.setMaxConnections(maxConnections);
                pool.setMaxSessionsPerConnection(500);
                pooledConnectionFactory = pool;

                try (Connection testConn = pool.createConnection()) {
                    testConn.start();
                }

                if (!isRunning.get()) {
                    return;
                }

                if (isPurging.get()) {
                    drainQueuesParallel(queues, queuePattern, replyQueuePattern, usesReplyQueues);
                    isPurging.set(false);
                }

                if (!isRunning.get()) {
                    return;
                }

                producedCount.set(0);
                consumedCount.set(0);
                claimedMessages.set(0);
                lastProduced = 0;
                lastConsumed = 0;
                startTime = System.currentTimeMillis();

                String firstQueue = resolveQueueName(queuePattern, 1, queues);
                addUiLog("[RUN] Starting traffic! Role: " + currentRole + " | Queue(s): " + queues + " (e.g. " + firstQueue + ")");

                if (!"SENDER".equals(currentRole)) {
                    for (int i = 1; i <= queues; i++) {
                        if (!isRunning.get()) break;
                        DefaultMessageListenerContainer container = new DefaultMessageListenerContainer();
                        container.setConnectionFactory(Objects.requireNonNull(pooledConnectionFactory));
                        String listenQueue = "REQUESTER".equals(currentRole)
                                ? resolveQueueName(replyQueuePattern, i, queues)
                                : resolveQueueName(queuePattern, i, queues);
                        container.setDestinationName(Objects.requireNonNull(listenQueue));
                        container.setConcurrentConsumers(cThreads);
                        container.setMessageListener(this);
                        container.setSessionTransacted(txEnabled);
                        container.setRecoveryInterval(1000L);
                        container.initialize();
                        container.start();
                        consumerContainers.add(container);
                    }
                }

                if ("SENDER".equals(currentRole) || "BOTH".equals(currentRole) || "REQUESTER".equals(currentRole)) {
                    int totalThreads = queues * pThreads;
                    activeProducers.set(totalThreads);
                    producerExecutor = Executors.newFixedThreadPool(totalThreads);

                    for (int q = 1; q <= queues; q++) {
                        final String reqQueueName = resolveQueueName(queuePattern, q, queues);
                        final String repQueueName = usesReplyQueues
                                ? resolveQueueName(replyQueuePattern, q, queues)
                                : null;
                        for (int t = 0; t < pThreads; t++) {
                            producerExecutor.submit(() -> produceLoop(
                                    reqQueueName,
                                    repQueueName,
                                    payloadSize,
                                    txEnabled,
                                    persistent,
                                    compiledEnvelope,
                                    compiledHeaders,
                                    maxProducerRecoveryAttempts
                            ));
                        }
                    }
                }
            } catch (Exception e) {
                addUiLog("[ERR] Error during startup: " + e.getMessage());
                stop();
            }
        });
    }

    private int resolveMaxRecoveryAttempts(BuildResult builtUri, ConnectionUriConfig uriConfig) {
        Integer configured = uriConfig.reconnectAttempts();
        if (configured != null) {
            if (configured < 0) {
                return -1; // Unlimited recovery while benchmark is running
            }
            if (configured == 0 && !builtUri.haActive()) {
                return 3;  // Absorb brief socket hiccups, then stop worker
            }
            return Math.max(10, configured * 2);
        }
        return builtUri.haActive() ? -1 : 3;
    }

    private String resolveQueueName(String pattern, int index, int totalQueues) {
        if (pattern.contains("{n}")) {
            return pattern.replace("{n}", String.valueOf(index));
        }
        if (totalQueues <= 1) {
            return pattern;
        }
        return pattern + "." + index;
    }

    private void drainQueuesParallel(int queues, String queuePattern, String replyQueuePattern, boolean includeReplyQueues) {
        Set<String> targetQueues = new LinkedHashSet<>();
        for (int i = 1; i <= queues; i++) {
            targetQueues.add(resolveQueueName(queuePattern, i, queues));
            if (includeReplyQueues) {
                targetQueues.add(resolveQueueName(replyQueuePattern, i, queues));
            }
        }

        addUiLog("[PURGE] Starting parallel purge of " + targetQueues.size() + " target queue(s)...");
        int poolSize = Math.min(Math.max(1, targetQueues.size()), 32);
        ExecutorService purgeExecutor = Executors.newFixedThreadPool(poolSize);
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        AtomicLong totalDrained = new AtomicLong(0);

        for (String qName : targetQueues) {
            futures.add(CompletableFuture.runAsync(() -> {
                JmsPoolConnectionFactory pool = pooledConnectionFactory;
                if (pool == null || !isPurging.get()) return;
                try (Connection conn = pool.createConnection();
                     Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                    conn.start();
                    Queue queue = session.createQueue(qName);
                    try (MessageConsumer consumer = session.createConsumer(queue)) {
                        long drained = 0;
                        while (isPurging.get() && consumer.receive(100) != null) {
                            drained++;
                        }
                        if (drained > 0) {
                            totalDrained.addAndGet(drained);
                        }
                    }
                } catch (Exception ignored) {
                    // Queue may not exist or may restrict consumer access; safe to ignore during purge
                }
            }, purgeExecutor));
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        purgeExecutor.shutdown();
        addUiLog("[OK] Purge complete! Total of " + totalDrained.get() + " old messages removed.");
    }

    private void produceLoop(
            String queueName,
            String replyQueueName,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxRecoveryAttempts
    ) {
        String staticPayload = (compiledEnvelope == null) ? "x".repeat(Math.max(1, payloadSize)) : null;
        int deliveryMode = persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT;
        int ackMode = txEnabled ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE;
        boolean attachReplyMeta = ("BOTH".equals(currentRole) || "REQUESTER".equals(currentRole))
                && replyQueueName != null && !replyQueueName.isBlank();
        long localSeq = 0;
        String threadPrefix = Long.toHexString(System.nanoTime()) + "-";
        int consecutiveFailures = 0;
        boolean targetExhausted = false;

        try {
            while (isRunning.get() && !isPurging.get() && !targetExhausted) {
                JmsPoolConnectionFactory pool = pooledConnectionFactory;
                if (pool == null) {
                    break;
                }

                try (Connection connection = pool.createConnection();
                     Session session = connection.createSession(txEnabled, ackMode)) {

                    Queue destination = session.createQueue(queueName);
                    Queue replyQueue = attachReplyMeta ? session.createQueue(replyQueueName) : null;

                    try (MessageProducer producer = session.createProducer(destination)) {
                        producer.setDeliveryMode(deliveryMode);

                        boolean useBytesMessage = compiledEnvelope != null
                                && compiledEnvelope.jmsFormat() == JmsPayloadFormat.BYTES_MESSAGE;

                        BytesMessage bytesMessage = useBytesMessage ? session.createBytesMessage() : null;
                        TextMessage textMessage = useBytesMessage
                                ? null
                                : (compiledEnvelope == null
                                        ? session.createTextMessage(staticPayload)
                                        : session.createTextMessage());

                        Message outboundMessage = (bytesMessage != null)
                                ? bytesMessage
                                : Objects.requireNonNull(textMessage);

                        if (replyQueue != null) {
                            outboundMessage.setJMSReplyTo(replyQueue);
                        }

                        while (isRunning.get() && !isPurging.get()) {
                            if (!isTimeBased && targetMessageCount > 0) {
                                if (claimedMessages.incrementAndGet() > targetMessageCount) {
                                    targetExhausted = true;
                                    break;
                                }
                            }

                            RenderedEnvelope rendered = (compiledEnvelope != null)
                                    ? compiledEnvelope.render(queueName)
                                    : null;

                            boolean hasCustomProps = (compiledHeaders != null)
                                    || (rendered != null && !rendered.jmsProperties().isEmpty());
                            if (hasCustomProps) {
                                outboundMessage.clearProperties();
                            }

                            if (compiledHeaders != null) {
                                compiledHeaders.applyTo(outboundMessage, queueName);
                            }

                            if (rendered != null) {
                                if (bytesMessage != null) {
                                    bytesMessage.clearBody();
                                    bytesMessage.writeBytes(rendered.toUtf8Bytes());
                                } else if (textMessage != null) {
                                    textMessage.setText(rendered.xmlPayload());
                                }
                                for (JmsProperty prop : rendered.jmsProperties()) {
                                    outboundMessage.setStringProperty(prop.name(), prop.value());
                                }
                            }

                            if (attachReplyMeta) {
                                outboundMessage.setJMSCorrelationID(threadPrefix + (++localSeq));
                            }

                            try {
                                producer.send(outboundMessage);
                                if (txEnabled) {
                                    session.commit();
                                }
                                producedCount.incrementAndGet();
                                consecutiveFailures = 0;
                                if (inReconnectWindow.compareAndSet(true, false)) {
                                    addUiLog("[OK] Failover / reconnect complete! Traffic resumed automatically.");
                                }
                            } catch (JMSException sendEx) {
                                if (!isTimeBased && targetMessageCount > 0) {
                                    claimedMessages.decrementAndGet();
                                }
                                if (txEnabled) {
                                    try {
                                        session.rollback();
                                    } catch (Exception ignored) {
                                    }
                                }
                                throw sendEx;
                            }
                        }
                    }
                } catch (JMSSecurityException secEx) {
                    if (isRunning.get()) {
                        addUiLog("[ERR] Broker authentication/authorization failed (" + queueName + "): " + secEx.getMessage());
                    }
                    break;
                } catch (Exception e) {
                    if (!isRunning.get() || isPurging.get()) {
                        break;
                    }
                    consecutiveFailures++;
                    if (maxRecoveryAttempts >= 0 && consecutiveFailures > maxRecoveryAttempts) {
                        addUiLog("[ERR] Producer aborted after " + (consecutiveFailures - 1)
                                + " reconnect attempt(s) (" + queueName + "): " + conciseReason(e));
                        break;
                    }

                    logThrottledReconnectWarning(queueName, e);
                    long backoffMs = Math.min(2_000L, 250L * (1L << Math.min(consecutiveFailures - 1, 3)));
                    if (!sleepDuringReconnect(backoffMs)) {
                        break;
                    }
                }
            }
        } finally {
            int remaining = activeProducers.decrementAndGet();
            if (remaining == 0 && "SENDER".equals(currentRole) && isRunning.get() && isTimeBased) {
                addUiLog("[WARN] All producer threads stopped unexpectedly. Initiating shutdown.");
                stop();
            }
        }
    }

    private void logThrottledReconnectWarning(String queueName, Exception e) {
        boolean enteredWindow = inReconnectWindow.compareAndSet(false, true);
        long now = System.currentTimeMillis();
        long prev = lastReconnectLogMs.get();
        if (enteredWindow || (now - prev >= RECONNECT_LOG_THROTTLE_MS && lastReconnectLogMs.compareAndSet(prev, now))) {
            lastReconnectLogMs.set(now);
            addUiLog("[WARN] Connection interrupted on " + queueName + " ("
                    + conciseReason(e) + "). Waiting for failover/reconnect...");
        }
    }

    private boolean sleepDuringReconnect(long totalMs) {
        long remaining = totalMs;
        while (remaining > 0 && isRunning.get() && !isPurging.get()) {
            long slice = Math.min(100L, remaining);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= slice;
        }
        return isRunning.get() && !isPurging.get();
    }

    private String conciseReason(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) {
            return t.getClass().getSimpleName();
        }
        int newline = msg.indexOf('\n');
        String singleLine = (newline > 0 ? msg.substring(0, newline) : msg).trim();
        return singleLine.length() > 110 ? singleLine.substring(0, 107) + "..." : singleLine;
    }

    @Override
    public void onMessage(Message message, Session session) throws JMSException {
        if ("RESPONDER".equals(currentRole)) {
            Destination replyTo = message.getJMSReplyTo();
            if (replyTo != null) {
                try (MessageProducer replyProducer = session.createProducer(null)) {
                    TextMessage replyMsg = session.createTextMessage("REPLY_OK");
                    String correlationId = message.getJMSCorrelationID();
                    if (correlationId != null) {
                        replyMsg.setJMSCorrelationID(correlationId);
                    }
                    replyProducer.send(replyTo, replyMsg);
                    producedCount.incrementAndGet();
                }
            }
        }
        consumedCount.incrementAndGet();
        if (inReconnectWindow.compareAndSet(true, false)) {
            addUiLog("[OK] Failover / reconnect complete! Consumer traffic resumed.");
        }
    }

    public synchronized void stop() {
        if (!isStopping.compareAndSet(false, true)) {
            return;
        }
        boolean wasRunning = isRunning.getAndSet(false);
        boolean wasPurging = isPurging.getAndSet(false);
        inReconnectWindow.set(false);
        if (!wasRunning && !wasPurging) {
            isStopping.set(false);
            return;
        }

        addUiLog("[STOP] Graceful shutdown initiated. Finishing active operations...");

        Thread.ofPlatform().name("benchmark-stopper").start(() -> {
            try {
                ExecutorService prodExec = producerExecutor;
                producerExecutor = null;
                if (prodExec != null) {
                    prodExec.shutdown();
                    try {
                        if (!prodExec.awaitTermination(30, TimeUnit.SECONDS)) {
                            addUiLog("[WARN] Some producer threads timed out. Forcing shutdown...");
                            prodExec.shutdownNow();
                        } else {
                            addUiLog("[OK] Producer threads gracefully finished and stopped.");
                        }
                    } catch (InterruptedException e) {
                        prodExec.shutdownNow();
                        Thread.currentThread().interrupt();
                    }
                }

                if (!consumerContainers.isEmpty()) {
                    addUiLog("[STOP] Shutting down consumers gracefully...");
                    for (DefaultMessageListenerContainer c : consumerContainers) {
                        try {
                            c.stop();
                            c.shutdown();
                        } catch (Exception ignored) {
                        }
                    }
                    consumerContainers.clear();
                    addUiLog("[OK] All consumers cleanly disconnected.");
                }

                JmsPoolConnectionFactory poolToClose = pooledConnectionFactory;
                pooledConnectionFactory = null;
                if (poolToClose != null) {
                    try {
                        poolToClose.stop();
                        addUiLog("[OK] Connection pool closed gracefully.");
                    } catch (Exception e) {
                        addUiLog("[WARN] Connection pool closed with a warning: " + e.getMessage());
                    }
                }

                ConnectionFactory rawFactory = underlyingConnectionFactory;
                underlyingConnectionFactory = null;
                if (rawFactory instanceof AutoCloseable closeable) {
                    try {
                        closeable.close();
                    } catch (Exception ignored) {
                    }
                }

                addUiLog("[DONE] Benchmark completely and cleanly shut down.");
            } finally {
                endTime = System.currentTimeMillis();
                isStopping.set(false);
            }
        });
    }

    public Map<String, Object> getStats() {
        long remaining = 0;
        if (isRunning.get() && !isPurging.get() && isTimeBased && targetDurationSec > 0) {
            long elapsed = (System.currentTimeMillis() - startTime) / 1000;
            remaining = Math.max(0, targetDurationSec - elapsed);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("running", isRunning.get());
        stats.put("purging", isPurging.get());
        stats.put("stopping", isStopping.get());
        stats.put("reconnecting", isRunning.get() && inReconnectWindow.get());
        stats.put("produced", producedCount.get());
        stats.put("consumed", consumedCount.get());
        stats.put("producedRate", currentProducedRate);
        stats.put("consumedRate", currentConsumedRate);
        stats.put("timeRemaining", remaining);
        stats.put("logs", new ArrayList<>(uiLogs));
        return stats;
    }

    @PreDestroy
    public void shutdownEngine() {
        stop();
        watchdogExecutor.shutdownNow();
    }

    private int parseInt(String value, int defaultVal, int min, int max) {
        if (value == null || value.isBlank()) {
            return defaultVal;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private long parseLong(String value, long defaultVal, long min, long max) {
        if (value == null || value.isBlank()) {
            return defaultVal;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }
}
