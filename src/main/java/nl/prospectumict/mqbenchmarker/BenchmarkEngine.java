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
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.DeliveryMode;
import jakarta.jms.Destination;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

    private final ConcurrentLinkedDeque<String> uiLogs = new ConcurrentLinkedDeque<>();
    private final List<DefaultMessageListenerContainer> consumerContainers = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService watchdogExecutor;

    private volatile JmsPoolConnectionFactory pooledConnectionFactory;
    private volatile ConnectionFactory underlyingConnectionFactory;
    private volatile ExecutorService producerExecutor;

    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final AtomicBoolean isPurging = new AtomicBoolean(false);
    private final AtomicBoolean isStopping = new AtomicBoolean(false);

    private final AtomicLong producedCount = new AtomicLong(0);
    private final AtomicLong consumedCount = new AtomicLong(0);
    private final AtomicLong claimedMessages = new AtomicLong(0);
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
        String role = config.getOrDefault("role", "BOTH").trim().toUpperCase(Locale.ROOT);
        addUiLog("[INIT] Start request received for Role: " + role);

        if (isRunning.get() || isPurging.get() || isStopping.get()) {
            addUiLog("[WARN] Request ignored: Engine is already active or shutting down.");
            return;
        }

        String brokerUrl = config.getOrDefault("brokerUrl", "tcp://localhost:61616").trim();
        String username = config.getOrDefault("username", "artemis");
        String password = config.getOrDefault("password", "artemis");
        String protocol = config.getOrDefault("protocol", "CORE").trim().toUpperCase(Locale.ROOT);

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
        lastProduced = 0;
        lastConsumed = 0;
        endTime = 0;

        isPurging.set(doPurge);
        isRunning.set(true);
        startTime = System.currentTimeMillis();

        Thread.ofPlatform().name("benchmark-starter").start(() -> {
            try {
                if ("AMQP".equals(protocol)) {
                    String amqpUrl = buildAmqpUrl(brokerUrl);
                    underlyingConnectionFactory = new JmsConnectionFactory(username, password, amqpUrl);
                    addUiLog("[CONN] Connecting via AMQP 1.0 -> " + maskUrlSecrets(amqpUrl));
                } else {
                    underlyingConnectionFactory = new ActiveMQConnectionFactory(brokerUrl, username, password);
                    addUiLog("[CONN] Connecting via Artemis CORE -> " + maskUrlSecrets(brokerUrl));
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
                            producerExecutor.submit(() ->
                                produceLoop(reqQueueName, repQueueName, payloadSize, txEnabled, persistent)
                            );
                        }
                    }
                }
            } catch (Exception e) {
                addUiLog("[ERR] Error during startup: " + e.getMessage());
                stop();
            }
        });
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

    private void produceLoop(String queueName, String replyQueueName, int payloadSize, boolean txEnabled, boolean persistent) {
        JmsPoolConnectionFactory pool = pooledConnectionFactory;
        if (pool == null) {
            return;
        }

        String payload = "x".repeat(Math.max(1, payloadSize));
        int deliveryMode = persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT;
        int ackMode = txEnabled ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE;
        boolean attachReplyMeta = ("BOTH".equals(currentRole) || "REQUESTER".equals(currentRole))
                && replyQueueName != null && !replyQueueName.isBlank();
        long localSeq = 0;
        String threadPrefix = Long.toHexString(System.nanoTime()) + "-";

        try (Connection connection = pool.createConnection();
             Session session = connection.createSession(txEnabled, ackMode)) {

            Queue destination = session.createQueue(queueName);
            Queue replyQueue = attachReplyMeta ? session.createQueue(replyQueueName) : null;

            try (MessageProducer producer = session.createProducer(destination)) {
                producer.setDeliveryMode(deliveryMode);
                TextMessage message = session.createTextMessage(payload);
                if (replyQueue != null) {
                    message.setJMSReplyTo(replyQueue);
                }

                while (isRunning.get() && !isPurging.get()) {
                    if (!isTimeBased && targetMessageCount > 0) {
                        if (claimedMessages.incrementAndGet() > targetMessageCount) {
                            break;
                        }
                    }

                    if (attachReplyMeta) {
                        message.setJMSCorrelationID(threadPrefix + (++localSeq));
                    }

                    try {
                        producer.send(message);
                        if (txEnabled) {
                            session.commit();
                        }
                        producedCount.incrementAndGet();
                    } catch (JMSException sendEx) {
                        if (!isTimeBased && targetMessageCount > 0) {
                            claimedMessages.decrementAndGet();
                        }
                        throw sendEx;
                    }
                }
            }
        } catch (Exception e) {
            if (isRunning.get()) {
                addUiLog("[ERR] Producer error (" + queueName + "): " + e.getMessage());
            }
        } finally {
            int remaining = activeProducers.decrementAndGet();
            if (remaining == 0 && "SENDER".equals(currentRole) && isRunning.get() && isTimeBased) {
                addUiLog("[WARN] All producer threads stopped unexpectedly. Initiating shutdown.");
                stop();
            }
        }
    }

    @Override
    public void onMessage(Message message, Session session) throws JMSException {
        consumedCount.incrementAndGet();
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
    }

    public synchronized void stop() {
        if (!isStopping.compareAndSet(false, true)) {
            return;
        }
        boolean wasRunning = isRunning.getAndSet(false);
        boolean wasPurging = isPurging.getAndSet(false);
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

        return Map.of(
            "running", isRunning.get(),
            "purging", isPurging.get(),
            "stopping", isStopping.get(),
            "produced", producedCount.get(),
            "consumed", consumedCount.get(),
            "producedRate", currentProducedRate,
            "consumedRate", currentConsumedRate,
            "timeRemaining", remaining,
            "logs", new ArrayList<>(uiLogs)
        );
    }

    @PreDestroy
    public void shutdownEngine() {
        stop();
        watchdogExecutor.shutdownNow();
    }

    private String buildAmqpUrl(String rawUrl) {
        String converted = rawUrl
            .replaceFirst("(?i)^tcp://", "amqp://")
            .replaceFirst("(?i)^ssl://", "amqps://");
        if (converted.toLowerCase(Locale.ROOT).contains("jms.closetimeout=")) {
            return converted;
        }
        return converted + (converted.contains("?") ? "&" : "?") + "jms.closeTimeout=5000";
    }

    private String maskUrlSecrets(String url) {
        return url.replaceAll("(?i)(password|passcode|secret)=([^&;]+)", "$1=***");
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
