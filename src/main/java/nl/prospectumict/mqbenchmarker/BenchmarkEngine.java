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
import nl.prospectumict.mqbenchmarker.reports.RunReport;
import nl.prospectumict.mqbenchmarker.reports.RunReport.BrokerMetadata;
import nl.prospectumict.mqbenchmarker.reports.RunReport.TelemetryTick;
import nl.prospectumict.mqbenchmarker.reports.RunReport.WorkloadMetadata;
import nl.prospectumict.mqbenchmarker.reports.RunReportRepository;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector;
import nl.prospectumict.mqbenchmarker.security.BrokerHostGuard;
import nl.prospectumict.mqbenchmarker.sweep.SweepOrchestrator;
import nl.prospectumict.mqbenchmarker.sweep.SweepOrchestrator.WorkloadStepController;
import nl.prospectumict.mqbenchmarker.sweep.SweepPlan;
import nl.prospectumict.mqbenchmarker.sweep.SweepPlan.ConsumerSweepPolicy;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder.BuildResult;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriConfig;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.jms.listener.SessionAwareMessageListener;
import org.springframework.stereotype.Service;
import org.springframework.util.backoff.FixedBackOff;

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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class BenchmarkEngine implements SessionAwareMessageListener<Message> {

    private static final Logger logger = LoggerFactory.getLogger(BenchmarkEngine.class);
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_LOG_LINES = 15;
    private static final int MAX_TRACKED_INFLIGHT_REQUESTS = 200_000;
    private static final long RECONNECT_LOG_THROTTLE_MS = 5_000L;

    private record ProducerWorkerHandle(Thread thread, AtomicBoolean active) {}

    /**
     * Dedicated physical JMS connection slot so N producer threads deterministically
     * distribute across M real TCP connections without LIFO idle-pool collapse.
     */
    private static final class ProducerConnectionSlot {
        private final ConnectionFactory factory;
        private Connection connection;
        private boolean closed;

        ProducerConnectionSlot(ConnectionFactory factory) {
            this.factory = factory;
        }

        synchronized Connection acquire() throws JMSException {
            if (closed) {
                throw new JMSException("Connection slot has been closed");
            }
            if (connection == null) {
                connection = factory.createConnection();
            }
            return connection;
        }

        synchronized void invalidate(Connection failedConnection) {
            if (connection != null && connection == failedConnection) {
                Connection stale = connection;
                connection = null;
                try {
                    stale.close();
                } catch (Exception ignored) {
                }
            }
        }

        synchronized void close() {
            closed = true;
            Connection active = connection;
            connection = null;
            if (active != null) {
                try {
                    active.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private final RunReportRepository reportRepository;
    private final BrokerHostGuard brokerHostGuard;
    private final XsdEnvelopeParser xsdParser = new XsdEnvelopeParser();
    private final ConcurrentLinkedDeque<String> uiLogs = new ConcurrentLinkedDeque<>();
    private final ConcurrentHashMap<String, Long> inFlightRequestNanos = new ConcurrentHashMap<>();

    private final List<DefaultMessageListenerContainer> consumerContainers = new ArrayList<>();
    private final List<ProducerConnectionSlot> producerConnectionSlots = new ArrayList<>();
    private final List<ProducerWorkerHandle> producerWorkers = new ArrayList<>();

    private volatile ConnectionFactory underlyingConnectionFactory;
    private volatile SweepOrchestrator activeOrchestrator;
    private volatile RunTelemetryCollector activeTelemetry;
    private volatile TelemetryTick latestTick;
    private volatile Thread runnerThread;

    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final AtomicBoolean isPurging = new AtomicBoolean(false);
    private final AtomicBoolean isStopping = new AtomicBoolean(false);
    private final AtomicBoolean inReconnectWindow = new AtomicBoolean(false);

    private final AtomicLong producedCount = new AtomicLong(0);
    private final AtomicLong consumedCount = new AtomicLong(0);
    private final AtomicLong claimedMessages = new AtomicLong(0);
    private final AtomicLong lastReconnectLogMs = new AtomicLong(0);

    private volatile long currentProducedRate = 0;
    private volatile long currentConsumedRate = 0;
    private volatile long measureStartTimeMs = 0;
    private volatile long endTimeMs = 0;
    private volatile int plannedTotalDurationSec = 0;
    private volatile long targetMessageCount = 0;
    private volatile boolean isCountBased = false;

    private volatile String currentRole = "BOTH";
    private volatile String currentRunMode = "SINGLE_RUN";
    private volatile String currentPhase = "IDLE";
    private volatile int currentStepIndex = 0;
    private volatile int currentTotalSteps = 0;
    private volatile int currentActiveThreads = 0;
    private volatile int currentActiveProducerThreads = 0;
    private volatile int currentActiveConsumerThreads = 0;
    private volatile int currentActiveConnections = 0;
    private volatile int currentActiveQueues = 0;
    private volatile int currentPayloadSize = 1024;
    private volatile boolean currentXsdEnabled = false;
    private volatile String lastCompletedRunId = null;

    /** No-arg constructor retained for standalone unit tests. */
    public BenchmarkEngine() {
        this(null, new BrokerHostGuard());
    }

    /** Single-arg constructor retained for existing repository tests. */
    public BenchmarkEngine(RunReportRepository reportRepository) {
        this(reportRepository, new BrokerHostGuard());
    }

    @Autowired
    public BenchmarkEngine(RunReportRepository reportRepository, BrokerHostGuard brokerHostGuard) {
        this.reportRepository = reportRepository;
        this.brokerHostGuard = brokerHostGuard != null ? brokerHostGuard : new BrokerHostGuard();
        addUiLog("[READY] Application started successfully. Ready for use.");
    }

    private void addUiLog(String message) {
        logger.info(message);
        String time = LocalTime.now().format(TIME_FORMATTER);
        uiLogs.addLast("[" + time + "] " + message);
        while (uiLogs.size() > MAX_LOG_LINES) {
            uiLogs.pollFirst();
        }
    }

    public void recordSecurityBlock(String maskedUri, String reason) {
        addUiLog("[ERR] Security policy blocked target URI (" + maskedUri + "): " + reason);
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
        final String maskedUri = ConnectionUriBuilder.maskSecrets(effectiveUri);
        final String protocol = builtUri.protocol();
        for (String warning : builtUri.warnings()) {
            addUiLog("[WARN] " + warning);
        }

        // Defense-in-depth URI & SSRF validation before opening any broker connection
        try {
            brokerHostGuard.validateEffectiveUri(effectiveUri);
        } catch (SecurityException secEx) {
            recordSecurityBlock(maskedUri, secEx.getMessage());
            return;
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
        // Reply queues & correlation headers are only required for true Request/Reply roles
        final boolean usesReplyQueues = "REQUESTER".equals(role) || "RESPONDER".equals(role);

        final int configuredQueues = parseInt(config.get("queues"), 1, 1, 500);
        final int configuredMaxConnections = parseInt(config.get("maxConnections"), 100, 1, 5000);
        final int pThreads = parseInt(config.get("producerThreads"), 1, 1, 1000);
        final int cThreads = parseInt(config.get("consumerThreads"), 1, 1, 1000);
        final int payloadSize = parseInt(config.get("payloadSize"), 1024, 1, 10_485_760);
        final boolean txEnabled = Boolean.parseBoolean(config.getOrDefault("txEnabled", "false"));
        final boolean persistent = Boolean.parseBoolean(config.getOrDefault("persistent", "true"));
        final boolean doPurge = Boolean.parseBoolean(config.getOrDefault("purgeQueues", "true"));

        final String tokenRunId = UUID.randomUUID().toString();

        final CompiledXmlEnvelope compiledEnvelope;
        if (xmlEnvelopeConfig != null && xmlEnvelopeConfig.enabled()) {
            try {
                XsdSchemaDescriptor schema = xsdParser.parse(
                        xmlEnvelopeConfig.xsdContent(),
                        xmlEnvelopeConfig.rootElement()
                );
                compiledEnvelope = CompiledXmlEnvelope.compile(schema, xmlEnvelopeConfig, tokenRunId, payloadSize);
                addUiLog("[ENV] Custom XML envelope active (<" + schema.selectedRoot()
                        + ">, " + compiledEnvelope.jmsFormat() + ", runId=" + tokenRunId + ")");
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
                CompiledCustomHeaders candidate = CompiledCustomHeaders.compile(customHeadersConfig, tokenRunId);
                compiledHeaders = candidate.isEmpty() ? null : candidate;
                if (compiledHeaders != null) {
                    addUiLog("[HDR] Custom JMS headers active (" + compiledHeaders.size()
                            + " header(s), runId=" + tokenRunId + ")");
                }
            } catch (Exception e) {
                addUiLog("[ERR] Invalid custom headers configuration: " + e.getMessage());
                return;
            }
        } else {
            compiledHeaders = null;
        }

        final SweepPlan plan = SweepPlan.fromConfig(
                config, protocol, role, configuredQueues, pThreads, cThreads,
                configuredMaxConnections, payloadSize, compiledEnvelope != null);

        // Support multi-queue Stepped Benchmarks via 'sweepQueues' or 'queues', plus optional 'sweepMaxConnections'
        final int queues = plan.isStepped()
                ? parseOptionalInt(config.get("sweepQueues"), configuredQueues, 1, 500)
                : Math.max(1, configuredQueues);
        final int maxConnections = plan.isStepped()
                ? parseOptionalInt(config.get("sweepMaxConnections"), plan.configuredMaxConnections(), 1, 5000)
                : configuredMaxConnections;

        if (queues > 1 && !queuePattern.contains("{n}")) {
            addUiLog("[INFO] Pattern '" + queuePattern + "' has no {n}; appending .1.." + queues + " automatically.");
        }

        final BrokerMetadata brokerMeta = new BrokerMetadata(
                config.getOrDefault("brokerProfileName", config.getOrDefault("brokerUrl", "Custom Broker")),
                config.getOrDefault("brokerType", "ARTEMIS"),
                protocol,
                maskedUri
        );

        final WorkloadMetadata workloadMeta = new WorkloadMetadata(
                role,
                queues,
                payloadSize,
                compiledEnvelope != null,
                compiledHeaders != null ? compiledHeaders.size() : 0,
                persistent,
                txEnabled,
                plan.connectionScaling().name(),
                plan.threadSteps(),
                plan.warmupSecPerStep(),
                plan.measureSecPerStep()
        );

        currentRole = role;
        currentPayloadSize = payloadSize;
        currentXsdEnabled = (compiledEnvelope != null);
        currentRunMode = plan.mode();
        currentPhase = doPurge ? "PURGING" : "INIT";
        currentStepIndex = 0;
        currentTotalSteps = plan.threadSteps().size();
        currentActiveThreads = 0;
        currentActiveProducerThreads = 0;
        currentActiveConsumerThreads = 0;
        currentActiveConnections = 0;
        currentActiveQueues = queues;
        plannedTotalDurationSec = plan.totalPlannedDurationSec();
        isCountBased = plan.countBased();
        targetMessageCount = plan.targetMessageCount();

        producedCount.set(0);
        consumedCount.set(0);
        claimedMessages.set(0);
        inFlightRequestNanos.clear();
        inReconnectWindow.set(false);
        lastReconnectLogMs.set(0);
        currentProducedRate = 0;
        currentConsumedRate = 0;
        latestTick = null;
        measureStartTimeMs = 0;
        endTimeMs = 0;

        final RunTelemetryCollector telemetry = new RunTelemetryCollector(role);
        final SweepOrchestrator orchestrator = new SweepOrchestrator();
        this.activeTelemetry = telemetry;
        this.activeOrchestrator = orchestrator;

        isPurging.set(doPurge);
        isRunning.set(true);

        runnerThread = Thread.ofPlatform().name("benchmark-runner").start(() -> {
            RunReport completedReport = null;
            try {
                if ("AMQP".equals(protocol)) {
                    underlyingConnectionFactory = new JmsConnectionFactory(username, password, effectiveUri);
                    String modeLabel = builtUri.haActive() ? "AMQP 1.0 (Failover)" : "AMQP 1.0";
                    addUiLog("[CONN] Connecting via " + modeLabel + " -> " + maskedUri);
                } else {
                    underlyingConnectionFactory = new ActiveMQConnectionFactory(effectiveUri, username, password);
                    String modeLabel = builtUri.haActive() ? "Artemis CORE (HA)" : "Artemis CORE";
                    addUiLog("[CONN] Connecting via " + modeLabel + " -> " + maskedUri);
                }

                // Verify broker connectivity & credentials up front
                try (Connection testConn = underlyingConnectionFactory.createConnection()) {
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
                inFlightRequestNanos.clear();
                measureStartTimeMs = System.currentTimeMillis();

                String firstQueue = resolveQueueName(queuePattern, 1, queues);
                String queueDesc = queues == 1
                        ? "1 (" + firstQueue + ")"
                        : queues + " (" + firstQueue + " .. " + resolveQueueName(queuePattern, queues, queues) + ")";
                String runTypeLabel = plan.isStepped() ? "Stepped Benchmark" : "Single Run";
                addUiLog("[RUN] Starting " + runTypeLabel + "! Role: " + currentRole + " | Queue(s): " + queueDesc);

                WorkloadStepController stepController = new WorkloadStepController() {
                    @Override
                    public void applyStepScaling(int stepThreads, int targetConnections) {
                        int cappedConns = Math.min(stepThreads, maxConnections);
                        int effectiveTargetConns = plan.isStepped() ? cappedConns : Math.min(targetConnections, maxConnections);
                        scaleRuntimeWorkload(
                                plan, role, queues, maxConnections, cThreads, stepThreads, effectiveTargetConns,
                                queuePattern, replyQueuePattern, usesReplyQueues,
                                payloadSize, txEnabled, persistent,
                                compiledEnvelope, compiledHeaders, maxProducerRecoveryAttempts,
                                telemetry, orchestrator);
                    }

                    @Override
                    public int currentActiveThreads() {
                        return currentActiveThreads;
                    }

                    @Override
                    public int currentActiveConnections() {
                        return currentActiveConnections;
                    }

                    @Override
                    public String describeActiveConcurrency() {
                        int p = currentActiveProducerThreads;
                        int c = currentActiveConsumerThreads;
                        if (p > 0 && c > 0) {
                            return p + " P / " + c + " C";
                        } else if (p > 0) {
                            return p + (p == 1 ? " producer" : " producers");
                        } else if (c > 0) {
                            return c + (c == 1 ? " consumer" : " consumers");
                        }
                        return "0 threads";
                    }

                    @Override
                    public boolean isCountTargetReached() {
                        if (!plan.countBased()) {
                            return false;
                        }
                        if ("RECEIVER".equals(role) || "RESPONDER".equals(role)) {
                            return consumedCount.get() >= plan.targetMessageCount();
                        }
                        return producedCount.get() >= plan.targetMessageCount();
                    }

                    @Override
                    public void onStepTransitionLog(String message) {
                        addUiLog(message);
                    }
                };

                completedReport = orchestrator.execute(
                        plan,
                        brokerMeta,
                        workloadMeta,
                        telemetry,
                        stepController,
                        tick -> {
                            latestTick = tick;
                            currentPhase = tick.phase();
                            currentStepIndex = tick.stepIndex();
                            currentProducedRate = tick.sentPerSec();
                            currentConsumedRate = tick.recvPerSec();
                        }
                );
            } catch (Exception e) {
                if (isRunning.get()) {
                    addUiLog("[ERR] Error during benchmark execution: " + conciseReason(e));
                }
            } finally {
                isRunning.set(false);
                isPurging.set(false);
                isStopping.set(true);
                currentPhase = "STOPPING";
                inReconnectWindow.set(false);

                cleanupRuntimeResources();

                endTimeMs = System.currentTimeMillis();
                if (measureStartTimeMs > 0 && endTimeMs > measureStartTimeMs) {
                    long totalSec = Math.max(1L, (endTimeMs - measureStartTimeMs) / 1_000L);
                    currentProducedRate = producedCount.get() / totalSec;
                    currentConsumedRate = consumedCount.get() / totalSec;
                }

                if (completedReport != null && !completedReport.stepSummaries().isEmpty() && reportRepository != null) {
                    reportRepository.save(completedReport);
                    lastCompletedRunId = completedReport.runId();
                    addUiLog("[REPORT] Saved run report " + completedReport.runId()
                            + " (peak " + completedReport.highlights().peakMsgPerSec() + " msg/s).");
                }

                activeOrchestrator = null;
                activeTelemetry = null;
                currentActiveThreads = 0;
                currentActiveProducerThreads = 0;
                currentActiveConsumerThreads = 0;
                currentActiveConnections = 0;
                currentActiveQueues = 0;
                currentPhase = "IDLE";
                isStopping.set(false);
                addUiLog("[DONE] Benchmark completely and cleanly shut down.");
            }
        });
    }

    private synchronized void scaleRuntimeWorkload(
            SweepPlan plan,
            String role,
            int queues,
            int maxConnectionsCeiling,
            int configuredConsumerThreadsPerQueue,
            int stepThreads,
            int targetConnections,
            String queuePattern,
            String replyQueuePattern,
            boolean usesReplyQueues,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxProducerRecoveryAttempts,
            RunTelemetryCollector telemetry,
            SweepOrchestrator orchestrator) {

        boolean hasProducers = "SENDER".equals(role) || "BOTH".equals(role) || "REQUESTER".equals(role);
        boolean hasConsumers = !"SENDER".equals(role);

        int activeConsumerConns = 0;
        if (hasConsumers) {
            String listenPattern = "REQUESTER".equals(role) ? replyQueuePattern : queuePattern;
            int desiredConsumerThreads;
            int desiredConsumerConnections;

            if ("RECEIVER".equals(role) || "RESPONDER".equals(role)) {
                desiredConsumerThreads = stepThreads;
                desiredConsumerConnections = targetConnections;
            } else if (plan.isStepped()) {
                if (plan.consumerSweepPolicy() == ConsumerSweepPolicy.MATCH_STEPS) {
                    desiredConsumerThreads = stepThreads;
                    desiredConsumerConnections = targetConnections;
                } else {
                    desiredConsumerThreads = Math.max(queues * configuredConsumerThreadsPerQueue,
                            Math.min(plan.maxThreadsInPlan(), 64));
                    desiredConsumerConnections = Math.max(queues, Math.min(maxConnectionsCeiling, 32));
                }
            } else {
                desiredConsumerThreads = queues * configuredConsumerThreadsPerQueue;
                desiredConsumerConnections = Math.min(maxConnectionsCeiling, desiredConsumerThreads);
            }

            activeConsumerConns = scaleConsumerContainers(
                    listenPattern, queues, desiredConsumerThreads,
                    desiredConsumerConnections, txEnabled);
            currentActiveConsumerThreads = desiredConsumerThreads;
        } else {
            currentActiveConsumerThreads = 0;
        }

        int activeProducerConns = 0;
        if (hasProducers) {
            int desiredProducerConns = Math.max(1, Math.min(stepThreads, Math.min(targetConnections, maxConnectionsCeiling)));
            // If scaling down, stop excess workers first so no active worker references trimmed connection slots
            if (producerWorkers.size() > stepThreads) {
                trimProducerWorkers(stepThreads);
            }
            activeProducerConns = scaleProducerConnectionSlots(desiredProducerConns);
            scaleProducerWorkers(
                    stepThreads, queues, maxConnectionsCeiling,
                    queuePattern, replyQueuePattern, usesReplyQueues,
                    payloadSize, txEnabled, persistent, compiledEnvelope, compiledHeaders,
                    maxProducerRecoveryAttempts, telemetry, orchestrator);
            currentActiveProducerThreads = stepThreads;
        } else {
            currentActiveProducerThreads = 0;
        }

        currentActiveThreads = stepThreads;
        currentActiveConnections = hasProducers && hasConsumers
                ? Math.max(activeProducerConns, activeConsumerConns)
                : (hasProducers ? activeProducerConns : activeConsumerConns);
    }

    private int scaleProducerConnectionSlots(int desiredConnections) {
        ConnectionFactory rawFactory = underlyingConnectionFactory;
        if (rawFactory == null || desiredConnections <= 0) {
            return 0;
        }

        List<ProducerConnectionSlot> newlyAdded = new ArrayList<>();
        while (producerConnectionSlots.size() < desiredConnections && isRunning.get()) {
            ProducerConnectionSlot slot = new ProducerConnectionSlot(rawFactory);
            producerConnectionSlots.add(slot);
            newlyAdded.add(slot);
        }

        // Pre-establish physical TCP connections in parallel so step warmups don't stall on handshakes
        if (!newlyAdded.isEmpty()) {
            newlyAdded.parallelStream().forEach(slot -> {
                if (!isRunning.get()) return;
                try {
                    slot.acquire();
                } catch (Exception ignored) {
                    // Lazy reconnect inside produceLoop will handle transient failover windows
                }
            });
        }

        List<ProducerConnectionSlot> excess = new ArrayList<>();
        while (producerConnectionSlots.size() > desiredConnections) {
            excess.add(producerConnectionSlots.removeLast());
        }
        if (!excess.isEmpty()) {
            excess.parallelStream().forEach(slot -> slot.close());
        }

        return producerConnectionSlots.size();
    }

    private int scaleConsumerContainers(
            String listenPattern,
            int queues,
            int totalConsumerThreads,
            int maxConnections,
            boolean txEnabled) {

        ConnectionFactory rawFactory = underlyingConnectionFactory;
        if (rawFactory == null || totalConsumerThreads <= 0) {
            return 0;
        }

        int activeQueuesAtStep = Math.min(totalConsumerThreads, queues);
        // Each DMLC binds to 1 destination queue, so we need at least 1 container per active queue
        int effectiveMaxConns = Math.max(activeQueuesAtStep, maxConnections);
        int desiredContainers = Math.max(1, Math.min(totalConsumerThreads, effectiveMaxConns));

        List<DefaultMessageListenerContainer> newlyCreated = new ArrayList<>();
        while (consumerContainers.size() < desiredContainers && isRunning.get()) {
            int idx = consumerContainers.size();
            String queueName = resolveQueueName(listenPattern, (idx % queues) + 1, queues);

            DefaultMessageListenerContainer dmlc = new DefaultMessageListenerContainer();
            dmlc.setConnectionFactory(Objects.requireNonNull(rawFactory));
            dmlc.setDestinationName(Objects.requireNonNull(queueName));
            dmlc.setCacheLevel(DefaultMessageListenerContainer.CACHE_CONSUMER);
            dmlc.setSessionTransacted(txEnabled);
            if (!txEnabled) {
                dmlc.setSessionAcknowledgeMode(Session.AUTO_ACKNOWLEDGE);
            }
            dmlc.setConcurrentConsumers(1);
            dmlc.setMaxConcurrentConsumers(1);
            dmlc.setReceiveTimeout(250L);
            dmlc.setAcceptMessagesWhileStopping(true);
            dmlc.setBackOff(new FixedBackOff(1_000L, FixedBackOff.UNLIMITED_ATTEMPTS));
            dmlc.setMessageListener(this);
            dmlc.initialize();

            consumerContainers.add(dmlc);
            newlyCreated.add(dmlc);
        }

        if (!newlyCreated.isEmpty()) {
            newlyCreated.parallelStream().forEach(dmlc -> {
                if (isRunning.get()) {
                    dmlc.start();
                }
            });
        }

        List<DefaultMessageListenerContainer> extraContainers = new ArrayList<>();
        while (consumerContainers.size() > desiredContainers) {
            extraContainers.add(consumerContainers.removeLast());
        }
        if (!extraContainers.isEmpty()) {
            extraContainers.parallelStream().forEach(extra -> {
                try {
                    extra.shutdown();
                } catch (Exception ignored) {
                }
            });
        }

        // Distribute consumer threads per queue so every queue matches producer distribution 1-to-1
        int activeContainerCount = Math.min(desiredContainers, consumerContainers.size());
        for (int qIdx = 0; qIdx < activeQueuesAtStep; qIdx++) {
            int threadsForQueue = (totalConsumerThreads / queues) + (qIdx < (totalConsumerThreads % queues) ? 1 : 0);

            List<DefaultMessageListenerContainer> queueContainers = new ArrayList<>();
            for (int cIdx = qIdx; cIdx < activeContainerCount; cIdx += queues) {
                queueContainers.add(consumerContainers.get(cIdx));
            }
            if (queueContainers.isEmpty()) {
                continue;
            }

            int k = queueContainers.size();
            int basePerContainer = threadsForQueue / k;
            int remPerContainer = threadsForQueue % k;

            for (int j = 0; j < k; j++) {
                int targetForContainer = Math.max(1, basePerContainer + (j < remPerContainer ? 1 : 0));
                DefaultMessageListenerContainer c = queueContainers.get(j);
                if (targetForContainer > c.getMaxConcurrentConsumers()) {
                    c.setMaxConcurrentConsumers(targetForContainer);
                    c.setConcurrentConsumers(targetForContainer);
                } else if (targetForContainer != c.getConcurrentConsumers()
                        || targetForContainer != c.getMaxConcurrentConsumers()) {
                    c.setConcurrentConsumers(targetForContainer);
                    c.setMaxConcurrentConsumers(targetForContainer);
                }
            }
        }

        return activeContainerCount;
    }

    private void scaleProducerWorkers(
            int targetProducerThreads,
            int queues,
            int maxConnectionsCeiling,
            String queuePattern,
            String replyQueuePattern,
            boolean usesReplyQueues,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxRecoveryAttempts,
            RunTelemetryCollector telemetry,
            SweepOrchestrator orchestrator) {

        if (producerConnectionSlots.isEmpty()) {
            return;
        }

        while (producerWorkers.size() < targetProducerThreads && isRunning.get()) {
            int idx = producerWorkers.size();
            int queueIdx = (idx % queues) + 1;
            int slotIdx = (idx % maxConnectionsCeiling) % producerConnectionSlots.size();
            ProducerConnectionSlot connectionSlot = producerConnectionSlots.get(slotIdx);

            String reqQueueName = resolveQueueName(queuePattern, queueIdx, queues);
            String repQueueName = usesReplyQueues ? resolveQueueName(replyQueuePattern, queueIdx, queues) : null;

            AtomicBoolean workerActive = new AtomicBoolean(true);
            Thread workerThread = Thread.ofPlatform()
                    .name("mq-producer-" + idx)
                    .start(() -> produceLoop(
                            workerActive,
                            connectionSlot,
                            reqQueueName,
                            repQueueName,
                            payloadSize,
                            txEnabled,
                            persistent,
                            compiledEnvelope,
                            compiledHeaders,
                            maxRecoveryAttempts,
                            telemetry,
                            orchestrator
                    ));
            producerWorkers.add(new ProducerWorkerHandle(workerThread, workerActive));
        }

        if (producerWorkers.size() > targetProducerThreads) {
            trimProducerWorkers(targetProducerThreads);
        }
    }

    private void trimProducerWorkers(int targetProducerThreads) {
        List<ProducerWorkerHandle> removed = new ArrayList<>();
        while (producerWorkers.size() > targetProducerThreads) {
            ProducerWorkerHandle handle = producerWorkers.removeLast();
            handle.active().set(false);
            removed.add(handle);
        }
        joinAndStopProducerHandles(removed);
    }

    private void joinAndStopProducerHandles(List<ProducerWorkerHandle> handles) {
        if (handles.isEmpty()) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500);
        for (ProducerWorkerHandle h : handles) {
            long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            try {
                h.thread().join(waitMs);
                if (h.thread().isAlive()) {
                    h.thread().interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (ProducerWorkerHandle h : handles) {
            if (h.thread().isAlive()) {
                try {
                    h.thread().join(250L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void cleanupRuntimeResources() {
        // 1. Stop producers FIRST while consumers are still draining flow-controlled queues
        List<ProducerWorkerHandle> activeHandles;
        List<ProducerConnectionSlot> slotsToClose;
        synchronized (this) {
            activeHandles = new ArrayList<>(producerWorkers);
            producerWorkers.clear();
            slotsToClose = new ArrayList<>(producerConnectionSlots);
            producerConnectionSlots.clear();
        }

        if (!activeHandles.isEmpty()) {
            for (ProducerWorkerHandle h : activeHandles) {
                h.active().set(false);
            }
            joinAndStopProducerHandles(activeHandles);
            addUiLog("[OK] Producer threads gracefully finished and stopped.");
        }

        // Close producer sockets (also unblocks any SENDER thread stuck on full broker flow-control)
        if (!slotsToClose.isEmpty()) {
            slotsToClose.parallelStream().forEach(slot -> slot.close());
            addUiLog("[OK] Producer connections (" + slotsToClose.size() + ") closed gracefully.");
        }

        // 2. Shut down consumer containers in parallel (finishing in-flight received messages cleanly)
        List<DefaultMessageListenerContainer> containersToClose;
        synchronized (this) {
            containersToClose = new ArrayList<>(consumerContainers);
            consumerContainers.clear();
        }
        if (!containersToClose.isEmpty()) {
            addUiLog("[STOP] Shutting down consumers gracefully...");
            containersToClose.parallelStream().forEach(c -> {
                try {
                    c.shutdown();
                } catch (Exception ignored) {
                }
            });
            addUiLog("[OK] All consumers cleanly disconnected.");
        }

        ConnectionFactory rawFactory = underlyingConnectionFactory;
        underlyingConnectionFactory = null;
        if (rawFactory instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
        inFlightRequestNanos.clear();
    }

    private int resolveMaxRecoveryAttempts(BuildResult builtUri, ConnectionUriConfig uriConfig) {
        Integer configured = uriConfig.reconnectAttempts();
        if (configured != null) {
            if (configured < 0) {
                return -1;
            }
            if (configured == 0 && !builtUri.haActive()) {
                return 3;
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
        ConnectionFactory rawFactory = underlyingConnectionFactory;
        if (rawFactory == null) {
            return;
        }

        Set<String> targetQueueSet = new LinkedHashSet<>();
        for (int i = 1; i <= queues; i++) {
            targetQueueSet.add(resolveQueueName(queuePattern, i, queues));
            if (includeReplyQueues) {
                targetQueueSet.add(resolveQueueName(replyQueuePattern, i, queues));
            }
        }
        List<String> targetQueues = new ArrayList<>(targetQueueSet);

        addUiLog("[PURGE] Starting parallel purge of " + targetQueues.size() + " target queue(s)...");
        int workerCount = Math.min(Math.max(1, targetQueues.size()), 16);
        ExecutorService purgeExecutor = Executors.newFixedThreadPool(workerCount);
        AtomicLong totalDrained = new AtomicLong(0);

        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int w = 0; w < workerCount; w++) {
                final int workerIdx = w;
                futures.add(CompletableFuture.runAsync(() -> {
                    if (!isPurging.get()) return;
                    try (Connection conn = rawFactory.createConnection();
                         Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                        conn.start();
                        for (int qIdx = workerIdx; qIdx < targetQueues.size() && isPurging.get(); qIdx += workerCount) {
                            Queue queue = session.createQueue(targetQueues.get(qIdx));
                            try (MessageConsumer consumer = session.createConsumer(queue)) {
                                long drained = 0;
                                while (isPurging.get() && consumer.receive(100L) != null) {
                                    drained++;
                                }
                                if (drained > 0) {
                                    totalDrained.addAndGet(drained);
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }, purgeExecutor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } finally {
            purgeExecutor.shutdownNow();
        }
        addUiLog("[OK] Purge complete! Total of " + totalDrained.get() + " old messages removed.");
    }

    private void produceLoop(
            AtomicBoolean workerActive,
            ProducerConnectionSlot connectionSlot,
            String queueName,
            String replyQueueName,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxRecoveryAttempts,
            RunTelemetryCollector telemetry,
            SweepOrchestrator orchestrator
    ) {
        String staticPayload = (compiledEnvelope == null) ? "x".repeat(Math.max(1, payloadSize)) : null;
        int deliveryMode = persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT;
        int ackMode = txEnabled ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE;
        boolean isRequesterRole = "REQUESTER".equals(currentRole);
        boolean attachReplyMeta = isRequesterRole && replyQueueName != null && !replyQueueName.isBlank();

        long localSeq = 0;
        String threadPrefix = Long.toHexString(System.nanoTime()) + "-";
        int consecutiveFailures = 0;
        boolean targetExhausted = false;

        while (isRunning.get() && workerActive.get() && !isPurging.get() && !targetExhausted) {
            Connection connection = null;
            try {
                connection = connectionSlot.acquire();
                try (Session session = connection.createSession(txEnabled, ackMode)) {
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

                        while (isRunning.get() && workerActive.get() && !isPurging.get()) {
                            if (isCountBased && targetMessageCount > 0) {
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

                            int wireBytes = payloadSize;
                            if (rendered != null) {
                                if (bytesMessage != null) {
                                    byte[] utf8 = rendered.toUtf8Bytes();
                                    wireBytes = utf8.length;
                                    bytesMessage.clearBody();
                                    bytesMessage.writeBytes(utf8);
                                } else if (textMessage != null) {
                                    String xml = rendered.xmlPayload();
                                    wireBytes = xml.length();
                                    textMessage.setText(xml);
                                }
                                for (JmsProperty prop : rendered.jmsProperties()) {
                                    outboundMessage.setStringProperty(prop.name(), prop.value());
                                }
                            }

                            String correlationId = null;
                            if (attachReplyMeta) {
                                correlationId = threadPrefix + (++localSeq);
                                outboundMessage.setJMSCorrelationID(correlationId);
                            }

                            long sendStartNano = System.nanoTime();
                            if (isRequesterRole && correlationId != null
                                    && inFlightRequestNanos.size() < MAX_TRACKED_INFLIGHT_REQUESTS) {
                                inFlightRequestNanos.put(correlationId, sendStartNano);
                            }

                            try {
                                producer.send(outboundMessage);
                                if (txEnabled) {
                                    session.commit();
                                }
                                long sendMicros = Math.max(1L, (System.nanoTime() - sendStartNano) / 1_000L);
                                // For REQUESTER role, end-to-end RTT is recorded upon reply arrival in onMessage
                                telemetry.recordProduced(wireBytes, isRequesterRole ? 0L : sendMicros);

                                long totalSent = producedCount.incrementAndGet();
                                consecutiveFailures = 0;
                                if (inReconnectWindow.compareAndSet(true, false)) {
                                    addUiLog("[OK] Failover / reconnect complete! Traffic resumed automatically.");
                                }
                                if (isCountBased && targetMessageCount > 0 && totalSent >= targetMessageCount) {
                                    orchestrator.notifyTargetReached();
                                }
                            } catch (JMSException sendEx) {
                                if (correlationId != null) {
                                    inFlightRequestNanos.remove(correlationId);
                                }
                                if (isCountBased && targetMessageCount > 0) {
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
                }
            } catch (JMSSecurityException secEx) {
                telemetry.recordError();
                if (isRunning.get()) {
                    addUiLog("[ERR] Broker authentication/authorization failed (" + queueName + "): " + secEx.getMessage());
                }
                break;
            } catch (Exception e) {
                if (!isRunning.get() || !workerActive.get() || isPurging.get()) {
                    break;
                }
                if (connection != null) {
                    connectionSlot.invalidate(connection);
                }
                telemetry.recordError();
                telemetry.recordReconnect();
                consecutiveFailures++;
                if (maxRecoveryAttempts >= 0 && consecutiveFailures > maxRecoveryAttempts) {
                    addUiLog("[ERR] Producer aborted after " + (consecutiveFailures - 1)
                            + " reconnect attempt(s) (" + queueName + "): " + conciseReason(e));
                    break;
                }

                logThrottledReconnectWarning(queueName, e);
                long backoffMs = Math.min(2_000L, 250L * (1L << Math.min(consecutiveFailures - 1, 3)));
                if (!sleepDuringReconnect(backoffMs, workerActive)) {
                    break;
                }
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

    private boolean sleepDuringReconnect(long totalMs, AtomicBoolean workerActive) {
        long remaining = totalMs;
        while (remaining > 0 && isRunning.get() && workerActive.get() && !isPurging.get()) {
            long slice = Math.min(100L, remaining);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= slice;
        }
        return isRunning.get() && workerActive.get() && !isPurging.get();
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
        int messageBytes = extractMessageBytes(message);
        long latencyMicros = 0L;

        if ("RESPONDER".equals(currentRole)) {
            Destination replyTo = message.getJMSReplyTo();
            if (replyTo != null) {
                long t0 = System.nanoTime();
                try (MessageProducer replyProducer = session.createProducer(null)) {
                    TextMessage replyMsg = session.createTextMessage("REPLY_OK");
                    String correlationId = message.getJMSCorrelationID();
                    if (correlationId != null) {
                        replyMsg.setJMSCorrelationID(correlationId);
                    }
                    replyProducer.send(replyTo, replyMsg);
                    latencyMicros = Math.max(1L, (System.nanoTime() - t0) / 1_000L);
                    producedCount.incrementAndGet();
                }
            }
        } else if ("REQUESTER".equals(currentRole)) {
            String corrId = message.getJMSCorrelationID();
            if (corrId != null) {
                Long sentNano = inFlightRequestNanos.remove(corrId);
                if (sentNano != null) {
                    latencyMicros = Math.max(1L, (System.nanoTime() - sentNano) / 1_000L);
                }
            }
        } else if ("RECEIVER".equals(currentRole)) {
            long jmsTs = message.getJMSTimestamp();
            if (jmsTs > 0L) {
                long transitMs = System.currentTimeMillis() - jmsTs;
                if (transitMs >= 0L) {
                    latencyMicros = Math.max(1L, transitMs * 1_000L);
                }
            }
        }

        RunTelemetryCollector telemetry = activeTelemetry;
        if (telemetry != null) {
            telemetry.recordConsumed(messageBytes, latencyMicros);
        }

        long totalRecv = consumedCount.incrementAndGet();
        if (inReconnectWindow.compareAndSet(true, false)) {
            addUiLog("[OK] Failover / reconnect complete! Consumer traffic resumed.");
        }

        if (isCountBased && targetMessageCount > 0
                && ("RECEIVER".equals(currentRole) || "RESPONDER".equals(currentRole))
                && totalRecv >= targetMessageCount) {
            SweepOrchestrator orch = activeOrchestrator;
            if (orch != null) {
                orch.notifyTargetReached();
            }
        }
    }

    private int extractMessageBytes(Message message) {
        if (!currentXsdEnabled && !"RECEIVER".equals(currentRole)) {
            return currentPayloadSize;
        }
        try {
            if (message instanceof BytesMessage bm) {
                return (int) Math.min(Integer.MAX_VALUE, bm.getBodyLength());
            }
            if (message instanceof TextMessage tm) {
                String text = tm.getText();
                return text != null ? text.length() : currentPayloadSize;
            }
        } catch (Exception ignored) {
        }
        return currentPayloadSize;
    }

    public synchronized void stop() {
        boolean wasRunning = isRunning.getAndSet(false);
        boolean wasPurging = isPurging.getAndSet(false);
        if (!wasRunning && !wasPurging) {
            return;
        }
        isStopping.set(true);
        inReconnectWindow.set(false);
        addUiLog("[STOP] Graceful shutdown initiated. Finishing active operations...");

        SweepOrchestrator orch = activeOrchestrator;
        if (orch != null) {
            orch.requestStop();
        }
    }

    public Map<String, Object> getStats() {
        long remaining = 0;
        if (isRunning.get() && !isPurging.get() && !isCountBased
                && plannedTotalDurationSec > 0 && measureStartTimeMs > 0) {
            long elapsed = (System.currentTimeMillis() - measureStartTimeMs) / 1_000L;
            remaining = Math.max(0L, plannedTotalDurationSec - elapsed);
        }

        TelemetryTick tick = latestTick;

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

        stats.put("role", currentRole);
        stats.put("runMode", currentRunMode);
        stats.put("phase", currentPhase);
        stats.put("sweepStepIndex", currentStepIndex);
        stats.put("sweepTotalSteps", currentTotalSteps);
        stats.put("activeThreads", currentActiveThreads);
        stats.put("activeProducerThreads", currentActiveProducerThreads);
        stats.put("activeConsumerThreads", currentActiveConsumerThreads);
        stats.put("activeConnections", currentActiveConnections);
        stats.put("activeQueues", currentActiveQueues);
        stats.put("p50Micros", tick != null ? tick.p50Micros() : 0.0);
        stats.put("p95Micros", tick != null ? tick.p95Micros() : 0.0);
        stats.put("p99Micros", tick != null ? tick.p99Micros() : 0.0);
        stats.put("p999Micros", tick != null ? tick.p999Micros() : 0.0);
        stats.put("clientCpuPct", tick != null ? tick.clientCpuPct() : 0.0);
        stats.put("lastCompletedRunId", lastCompletedRunId);
        return stats;
    }

    @PreDestroy
    public void shutdownEngine() {
        stop();
        Thread runner = runnerThread;
        if (runner != null) {
            try {
                runner.join(5_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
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

    private int parseOptionalInt(String value, int fallback, int min, int max) {
        if (value == null || value.isBlank()) {
            return Math.max(min, Math.min(max, fallback));
        }
        return parseInt(value, fallback, min, max);
    }
}
