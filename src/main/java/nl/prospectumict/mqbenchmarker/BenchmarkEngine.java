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

import jakarta.annotation.PreDestroy;
import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.DeliveryMode;
import jakarta.jms.Destination;
import jakarta.jms.JMSContext;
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
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunReport.TelemetryTick;
import nl.prospectumict.mqbenchmarker.reports.RunReport.WorkloadMetadata;
import nl.prospectumict.mqbenchmarker.reports.RunReportRepository;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector.StepRateSnapshot;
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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@Service
public class BenchmarkEngine implements SessionAwareMessageListener<Message> {

    private static final Logger logger = LoggerFactory.getLogger(BenchmarkEngine.class);
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Set<String> SUPPORTED_ROLES =
            Set.of("BOTH", "SENDER", "RECEIVER", "REQUESTER", "RESPONDER", "ROUNDTRIP");

    private static final int MAX_LOG_LINES = 15;
    private static final int MAX_WORKER_THREADS = 1_000;
    private static final int IO_VIRTUAL_THREAD_CONCURRENCY = 64;
    private static final int PURGE_VIRTUAL_THREAD_CONCURRENCY = 16;
    private static final int DEFAULT_REQUEST_TIMEOUT_MS = 5_000;
    private static final long RECONNECT_LOG_THROTTLE_MS = 5_000L;
    private static final long COUNT_DRAIN_IDLE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long SPIN_THRESHOLD_NANOS = 50_000L;
    private static final long MAX_PARK_SLICE_NANOS = 25_000_000L;

    private static final String PROP_IN_JVM_RUN = "_mqbRun";
    private static final String PROP_IN_JVM_NANO = "_mqbNano";

    public enum EngineLifecycleState {
        IDLE,
        STARTING,
        PURGING,
        RUNNING,
        STOPPING
    }

    public enum StartStatus {
        STARTED,
        CONFLICT,
        INVALID_CONFIG
    }

    public record StartOutcome(StartStatus status, String message) {
        public boolean isStarted() {
            return status == StartStatus.STARTED;
        }

        public static StartOutcome started(String detail) {
            return new StartOutcome(StartStatus.STARTED, detail);
        }

        public static StartOutcome conflict(String reason) {
            return new StartOutcome(StartStatus.CONFLICT, reason);
        }

        public static StartOutcome invalid(String reason) {
            return new StartOutcome(StartStatus.INVALID_CONFIG, reason);
        }
    }

    private record ProducerWorkerHandle(Thread thread, AtomicBoolean active) {}

    /**
     * Synchronous per-worker reply rendezvous for closed-loop {@code REQUESTER} and {@code ROUNDTRIP}
     * runs. Keeps in-flight requests strictly bounded to active requester workers (1 per worker)
     * without selector scans or cross-step correlation backlog bleed.
     */
    private static final class PendingRequest {
        final Thread waiterThread;
        final long sendStartNano;
        private final AtomicBoolean completed = new AtomicBoolean(false);

        PendingRequest(Thread waiterThread, long sendStartNano) {
            this.waiterThread = waiterThread;
            this.sendStartNano = sendStartNano;
        }

        boolean complete() {
            if (completed.compareAndSet(false, true)) {
                LockSupport.unpark(waiterThread);
                return true;
            }
            return false;
        }

        boolean isCompleted() {
            return completed.get();
        }
    }

    /**
     * Listener container that skips Spring's post-callback {@code session.commit()} when the
     * benchmark listener has already committed inside the timed measurement window, avoiding
     * duplicate {@code SESS_COMMIT} broker round-trips under {@code txEnabled=true}.
     */
    private static final class BenchmarkListenerContainer extends DefaultMessageListenerContainer {
        private final ThreadLocal<Boolean> listenerCommittedTx = ThreadLocal.withInitial(() -> Boolean.FALSE);

        void markTransactionCommittedByListener() {
            listenerCommittedTx.set(Boolean.TRUE);
        }

        @Override
        protected void doExecuteListener(Session session, Message message) throws JMSException {
            listenerCommittedTx.set(Boolean.FALSE);
            try {
                super.doExecuteListener(session, message);
            } finally {
                listenerCommittedTx.remove();
            }
        }

        @Override
        protected void commitIfNecessary(Session session, Message message) throws JMSException {
            if (Boolean.TRUE.equals(listenerCommittedTx.get())) {
                listenerCommittedTx.set(Boolean.FALSE);
                return;
            }
            super.commitIfNecessary(session, message);
        }
    }

    /**
     * Caches a single anonymous {@link MessageProducer} and reusable binary {@link BytesMessage}
     * per listener {@link Session} matching the configured {@link DeliveryMode} and reply size,
     * avoiding per-message AMQP link attach/detach and UTF-16 {@code TextMessage} size distortion.
     */
    private static final class CachedReplySender {
        private Session boundSession;
        private MessageProducer producer;
        private BytesMessage reusableReply;
        private int configuredDeliveryMode = -1;
        private int configuredPayloadLength = -1;

        MessageProducer ensureProducer(Session session, int deliveryMode, byte[] payloadBytes) throws JMSException {
            int targetLen = payloadBytes != null ? payloadBytes.length : 0;
            if (boundSession != session
                    || producer == null
                    || reusableReply == null
                    || configuredDeliveryMode != deliveryMode
                    || configuredPayloadLength != targetLen) {
                closeQuietly();
                MessageProducer created = session.createProducer(null);
                created.setDeliveryMode(deliveryMode);
                BytesMessage msg = session.createBytesMessage();
                if (payloadBytes != null && payloadBytes.length > 0) {
                    msg.writeBytes(payloadBytes);
                }
                msg.reset();
                boundSession = session;
                producer = created;
                reusableReply = msg;
                configuredDeliveryMode = deliveryMode;
                configuredPayloadLength = targetLen;
            }
            return producer;
        }

        BytesMessage replyMessage() {
            return Objects.requireNonNull(reusableReply);
        }

        synchronized void closeQuietly() {
            MessageProducer active = producer;
            producer = null;
            boundSession = null;
            reusableReply = null;
            configuredDeliveryMode = -1;
            configuredPayloadLength = -1;
            if (active != null) {
                try {
                    active.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Dedicated physical JMS connection slot so N producer threads deterministically
     * distribute across M real TCP connections without holding a monitor lock across blocking I/O
     * when {@link #close()} is invoked during stop.
     */
    private static final class ProducerConnectionSlot {
        private final ConnectionFactory factory;
        private final BooleanSupplier cancelled;
        private final Object stateLock = new Object();
        private final ReentrantLock connectLock = new ReentrantLock();
        private Connection connection;
        private boolean closed;

        ProducerConnectionSlot(ConnectionFactory factory, BooleanSupplier cancelled) {
            this.factory = factory;
            this.cancelled = cancelled;
        }

        Connection acquire() throws JMSException {
            synchronized (stateLock) {
                if (closed || cancelled.getAsBoolean()) {
                    throw new JMSException("Connection slot has been closed");
                }
                if (connection != null) {
                    return connection;
                }
            }

            try {
                connectLock.lockInterruptibly();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new JMSException("Interrupted while acquiring broker connection");
            }

            try {
                synchronized (stateLock) {
                    if (closed || cancelled.getAsBoolean()) {
                        throw new JMSException("Connection slot has been closed");
                    }
                    if (connection != null) {
                        return connection;
                    }
                }

                Connection created = factory.createConnection();
                boolean discard = false;
                synchronized (stateLock) {
                    if (closed || cancelled.getAsBoolean()) {
                        discard = true;
                    } else {
                        connection = created;
                    }
                }
                if (discard) {
                    closeConnectionQuietly(created);
                    throw new JMSException("Connection slot has been closed");
                }
                return created;
            } finally {
                connectLock.unlock();
            }
        }

        void invalidate(Connection failedConnection) {
            Connection stale = null;
            synchronized (stateLock) {
                if (connection != null && connection == failedConnection) {
                    stale = connection;
                    connection = null;
                }
            }
            closeConnectionQuietly(stale);
        }

        void close() {
            Connection active;
            synchronized (stateLock) {
                closed = true;
                active = connection;
                connection = null;
            }
            closeConnectionQuietly(active);
        }

        private static void closeConnectionQuietly(Connection conn) {
            if (conn != null) {
                try {
                    conn.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Multiplexes multiple {@link BenchmarkListenerContainer} instances (e.g. 200 sharded queues)
     * across a bounded pool of physical consumer TCP connections ({@code Max Conn Cap}) without
     * holding a {@code synchronized} monitor across blocking handshakes. Individual container
     * {@code stop()}/{@code close()} calls on the shared proxy do not disrupt sibling queues.
     */
    private static final class SharedConsumerConnectionSlot {
        private final ConnectionFactory factory;
        private final BooleanSupplier cancelled;
        private final Object stateLock = new Object();
        private final ReentrantLock connectLock = new ReentrantLock();
        private Connection physicalConnection;
        private Connection sharedProxy;
        private boolean closed;

        SharedConsumerConnectionSlot(ConnectionFactory factory, BooleanSupplier cancelled) {
            this.factory = factory;
            this.cancelled = cancelled;
        }

        Connection acquireProxy() throws JMSException {
            synchronized (stateLock) {
                if (closed || cancelled.getAsBoolean()) {
                    throw new JMSException("Consumer connection slot has been closed");
                }
                if (sharedProxy != null) {
                    return sharedProxy;
                }
            }

            try {
                connectLock.lockInterruptibly();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new JMSException("Interrupted while acquiring consumer broker connection");
            }

            try {
                synchronized (stateLock) {
                    if (closed || cancelled.getAsBoolean()) {
                        throw new JMSException("Consumer connection slot has been closed");
                    }
                    if (sharedProxy != null) {
                        return sharedProxy;
                    }
                }

                Connection created = factory.createConnection();
                try {
                    created.setExceptionListener(ex -> invalidate(created));
                } catch (Exception ignored) {
                    // Providers with managed HA failover may disallow or ignore custom ExceptionListeners
                }
                try {
                    created.start();
                } catch (JMSException startEx) {
                    closeConnectionQuietly(created);
                    throw startEx;
                }

                Connection proxy = createNonClosingProxy(created);
                boolean discard = false;
                synchronized (stateLock) {
                    if (closed || cancelled.getAsBoolean()) {
                        discard = true;
                    } else {
                        physicalConnection = created;
                        sharedProxy = proxy;
                    }
                }
                if (discard) {
                    closeConnectionQuietly(created);
                    throw new JMSException("Consumer connection slot has been closed");
                }
                return proxy;
            } finally {
                connectLock.unlock();
            }
        }

        private Connection createNonClosingProxy(Connection raw) {
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxyObj, method, args) -> {
                        String name = method.getName();
                        return switch (name) {
                            case "close", "stop", "start", "setExceptionListener", "setClientID" -> null;
                            case "equals" -> proxyObj == (args != null && args.length > 0 ? args[0] : null);
                            case "hashCode" -> System.identityHashCode(proxyObj);
                            case "toString" -> "SharedConsumerConnectionProxy[" + raw + "]";
                            default -> {
                                try {
                                    yield method.invoke(raw, args);
                                } catch (InvocationTargetException ite) {
                                    Throwable cause = ite.getTargetException();
                                    if (cause instanceof jakarta.jms.IllegalStateException) {
                                        invalidate(raw);
                                    }
                                    throw cause;
                                }
                            }
                        };
                    }
            );
        }

        void invalidate(Connection failedPhysical) {
            Connection stale = null;
            synchronized (stateLock) {
                if (physicalConnection != null && physicalConnection == failedPhysical) {
                    stale = physicalConnection;
                    physicalConnection = null;
                    sharedProxy = null;
                }
            }
            closeConnectionQuietly(stale);
        }

        void close() {
            Connection active;
            synchronized (stateLock) {
                closed = true;
                active = physicalConnection;
                physicalConnection = null;
                sharedProxy = null;
            }
            closeConnectionQuietly(active);
        }

        private static void closeConnectionQuietly(Connection conn) {
            if (conn != null) {
                try {
                    conn.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Routes a {@link BenchmarkListenerContainer} by index onto the active
     * {@link SharedConsumerConnectionSlot} pool so dynamic slot down-scaling rebinds cleanly.
     */
    private static final class StripedConsumerConnectionFactory implements ConnectionFactory {
        private final CopyOnWriteArrayList<SharedConsumerConnectionSlot> slots;
        private final BooleanSupplier cancelled;
        private final int containerIndex;

        StripedConsumerConnectionFactory(
                CopyOnWriteArrayList<SharedConsumerConnectionSlot> slots,
                BooleanSupplier cancelled,
                int containerIndex
        ) {
            this.slots = slots;
            this.cancelled = cancelled;
            this.containerIndex = containerIndex;
        }

        @Override
        public Connection createConnection() throws JMSException {
            if (cancelled.getAsBoolean()) {
                throw new JMSException("Benchmark run is shutting down");
            }
            int size = slots.size();
            if (size == 0) {
                throw new JMSException("No consumer connection slots available");
            }
            SharedConsumerConnectionSlot slot = slots.get(Math.floorMod(containerIndex, size));
            return slot.acquireProxy();
        }

        @Override
        public Connection createConnection(String userName, String password) throws JMSException {
            return createConnection();
        }

        @Override
        public JMSContext createContext() {
            throw new UnsupportedOperationException("JMSContext not used by listener container");
        }

        @Override
        public JMSContext createContext(String userName, String password) {
            throw new UnsupportedOperationException("JMSContext not used by listener container");
        }

        @Override
        public JMSContext createContext(String userName, String password, int sessionMode) {
            throw new UnsupportedOperationException("JMSContext not used by listener container");
        }

        @Override
        public JMSContext createContext(int sessionMode) {
            throw new UnsupportedOperationException("JMSContext not used by listener container");
        }
    }

    /**
     * Scopes all mutable JMS resources, workers, counters, and telemetry strictly to a single run,
     * eliminating cross-run cleanup interference and coarse engine monitor locks.
     */
    private static final class RunContext {
        final String runToken;
        final String shortId;
        final String role;
        final SweepPlan plan;
        final int queues;
        final int maxConnectionsCeiling;
        final int payloadSize;
        final byte[] replyPayloadBytes;
        final int deliveryMode;
        final boolean txEnabled;
        final boolean rawTextPayload;
        final boolean xsdEnabled;
        final boolean measureInJvmTransit;
        final long requestTimeoutNanos;
        final Integer explicitTotalConsumers;
        final String effectiveSendMode;
        final String latencyMetric;
        final String latencyUnit;
        final String pacingMode;
        final long configuredTargetRate;
        final RunTelemetryCollector telemetry;
        final SweepOrchestrator orchestrator;

        final ReentrantLock scaleLock = new ReentrantLock();
        final CopyOnWriteArrayList<SharedConsumerConnectionSlot> consumerConnectionSlots = new CopyOnWriteArrayList<>();
        final List<BenchmarkListenerContainer> consumerContainers = new ArrayList<>();
        final CopyOnWriteArrayList<SharedConsumerConnectionSlot> responderConnectionSlots = new CopyOnWriteArrayList<>();
        final List<BenchmarkListenerContainer> responderContainers = new ArrayList<>();
        final List<ProducerConnectionSlot> producerConnectionSlots = new ArrayList<>();
        final List<ProducerWorkerHandle> producerWorkers = new ArrayList<>();
        final Set<ExecutorService> activeIoExecutors = ConcurrentHashMap.newKeySet();
        final ConcurrentHashMap<String, PendingRequest> inFlightRequests = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<CachedReplySender> allReplySenders = new ConcurrentLinkedQueue<>();
        final ThreadLocal<CachedReplySender> replySendersByThread;

        final AtomicBoolean cancelRequested = new AtomicBoolean(false);
        final AtomicBoolean purging = new AtomicBoolean(false);
        final AtomicBoolean inReconnectWindow = new AtomicBoolean(false);
        final AtomicBoolean abortDispatched = new AtomicBoolean(false);
        final AtomicBoolean measurementGateOpen;
        final AtomicBoolean warmupActive = new AtomicBoolean(false);
        final AtomicBoolean drainTimeoutLogged = new AtomicBoolean(false);

        final AtomicLong producedCount = new AtomicLong(0);
        final AtomicLong consumedCount = new AtomicLong(0);
        final AtomicLong claimedMessages = new AtomicLong(0);
        final AtomicLong purgedMessages = new AtomicLong(0);
        final AtomicLong lastReconnectLogMs = new AtomicLong(0);
        final AtomicLong lastReplyTimeoutLogMs = new AtomicLong(0);
        final AtomicLong producerIntervalNanos = new AtomicLong(0);
        final AtomicLong allProducedNano = new AtomicLong(0);
        final AtomicLong lastConsumedNano = new AtomicLong(0);

        volatile ConnectionFactory underlyingConnectionFactory;
        volatile Connection activeProbeConnection;
        volatile Thread runnerThread;
        volatile TelemetryTick latestTick;

        volatile String phase;
        volatile int stepIndex = 0;
        volatile int completedElapsedSec = 0;
        volatile int phaseStartElapsedSec = 0;
        volatile int currentPhasePlannedSec = 0;
        volatile long purgeStartTimeMs = 0L;
        volatile int activeThreads = 0;
        volatile int activeProducerThreads = 0;
        volatile int activeConsumerThreads = 0;
        volatile int activeResponderThreads = 0;
        volatile int activeConnections = 0;
        volatile int activeProducerConnections = 0;
        volatile int activeConsumerConnections = 0;
        volatile int activeResponderConnections = 0;
        volatile int activeTotalConnections = 0;
        volatile int activeQueues;
        volatile long currentProducedRate = 0;
        volatile long currentConsumedRate = 0;
        volatile long measureStartTimeMs = 0;
        volatile long endTimeMs = 0;

        RunContext(
                String runToken,
                String role,
                SweepPlan plan,
                int queues,
                int maxConnectionsCeiling,
                int payloadSize,
                int replyPayloadSize,
                boolean persistent,
                boolean txEnabled,
                boolean rawTextPayload,
                boolean xsdEnabled,
                boolean doPurge,
                boolean measureInJvmTransit,
                int requestTimeoutMs,
                Integer explicitTotalConsumers,
                String effectiveSendMode,
                String latencyMetric,
                String latencyUnit) {
            this.runToken = runToken;
            this.shortId = runToken.substring(0, 8);
            this.role = role;
            this.plan = plan;
            this.queues = queues;
            this.maxConnectionsCeiling = maxConnectionsCeiling;
            this.payloadSize = payloadSize;
            byte[] replyBuf = new byte[Math.max(1, replyPayloadSize)];
            Arrays.fill(replyBuf, (byte) 'r');
            this.replyPayloadBytes = replyBuf;
            this.deliveryMode = persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT;
            this.txEnabled = txEnabled;
            this.rawTextPayload = rawTextPayload;
            this.xsdEnabled = xsdEnabled;
            this.measureInJvmTransit = measureInJvmTransit;
            this.requestTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(100L, requestTimeoutMs));
            this.explicitTotalConsumers = explicitTotalConsumers;
            this.effectiveSendMode = effectiveSendMode;
            this.latencyMetric = latencyMetric;
            this.latencyUnit = latencyUnit;
            this.pacingMode = plan.pacingMode();
            this.configuredTargetRate = plan.targetRatePerThreadMsgPerSec() > 0L
                    ? plan.targetRatePerThreadMsgPerSec()
                    : plan.targetRateMsgPerSec();
            this.telemetry = new RunTelemetryCollector(role);
            this.orchestrator = new SweepOrchestrator();
            this.purging.set(doPurge);
            this.measurementGateOpen = new AtomicBoolean(!plan.countBased());
            this.phase = doPurge ? "PURGING" : "CONNECTING";
            this.activeQueues = queues;
            this.replySendersByThread = ThreadLocal.withInitial(() -> {
                CachedReplySender sender = new CachedReplySender();
                allReplySenders.add(sender);
                return sender;
            });
        }

        boolean isActive() {
            return !cancelRequested.get();
        }
    }

    private final RunReportRepository reportRepository;
    private final BrokerHostGuard brokerHostGuard;
    private final XsdEnvelopeParser xsdParser = new XsdEnvelopeParser();
    private final ConcurrentLinkedDeque<String> uiLogs = new ConcurrentLinkedDeque<>();

    private final AtomicReference<EngineLifecycleState> lifecycleState =
            new AtomicReference<>(EngineLifecycleState.IDLE);

    private volatile RunContext activeRun;
    private volatile RunContext latestRun;
    private volatile String lastCompletedRunId;

    /** No-arg constructor retained for standalone unit tests. */
    public BenchmarkEngine() {
        this(null, new BrokerHostGuard());
    }

    /** Single-arg constructor retained for repository tests. */
    public BenchmarkEngine(RunReportRepository reportRepository) {
        this(reportRepository, new BrokerHostGuard());
    }

    @Autowired
    public BenchmarkEngine(RunReportRepository reportRepository, BrokerHostGuard brokerHostGuard) {
        this.reportRepository = reportRepository;
        this.brokerHostGuard = brokerHostGuard != null ? brokerHostGuard : new BrokerHostGuard();
        addUiLog("[READY] Application started successfully. Ready for use.");
    }

    public EngineLifecycleState getLifecycleState() {
        return lifecycleState.get();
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

    public StartOutcome start(Map<String, String> config) {
        return start(config, null, null);
    }

    public StartOutcome start(Map<String, String> config, XmlEnvelopeConfig xmlEnvelopeConfig) {
        return start(config, xmlEnvelopeConfig, null);
    }

    public StartOutcome start(
            Map<String, String> config,
            XmlEnvelopeConfig xmlEnvelopeConfig,
            CustomHeadersConfig customHeadersConfig
    ) {
        if (config == null) {
            return StartOutcome.invalid("Benchmark configuration payload is required.");
        }

        String role = config.getOrDefault("role", "BOTH").trim().toUpperCase(Locale.ROOT);
        if (!SUPPORTED_ROLES.contains(role)) {
            return StartOutcome.invalid("Unsupported workload role: " + role);
        }

        if (!lifecycleState.compareAndSet(EngineLifecycleState.IDLE, EngineLifecycleState.STARTING)) {
            EngineLifecycleState busyState = lifecycleState.get();
            String msg = "Benchmark engine is already active or shutting down (state: " + busyState + ").";
            addUiLog("[WARN] Start rejected: " + msg);
            return StartOutcome.conflict(msg);
        }

        boolean handedOffToRunner = false;
        try {
            addUiLog("[INIT] Start request received for Role: " + role);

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

            try {
                brokerHostGuard.validateEffectiveUri(effectiveUri);
            } catch (SecurityException secEx) {
                String reason = Objects.requireNonNullElse(secEx.getMessage(), "Blocked broker URI.");
                recordSecurityBlock(maskedUri, reason);
                return StartOutcome.invalid(reason);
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
            final boolean usesReplyQueues =
                    "REQUESTER".equals(role) || "RESPONDER".equals(role) || "ROUNDTRIP".equals(role);

            if (usesReplyQueues && queuePattern.equals(replyQueuePattern)) {
                String err = "Reply queue pattern must differ from request queue pattern (" + queuePattern + ").";
                addUiLog("[ERR] " + err);
                return StartOutcome.invalid(err);
            }

            final int configuredQueues = parseInt(config.get("queues"), 1, 1, 500);
            final int configuredMaxConnections = parseInt(
                    config.get("maxConnections"),
                    SweepPlan.STEPPED_AUTO_MAX_CONNECTIONS,
                    1,
                    SweepPlan.MAX_CONFIGURED_CONNECTIONS
            );
            final int pThreads = parseInt(config.get("producerThreads"), 1, 1, MAX_WORKER_THREADS);
            final int cThreads = parseInt(config.get("consumerThreads"), 1, 1, MAX_WORKER_THREADS);
            final Integer explicitTotalConsumers = parseNullableInt(
                    config.get("totalConsumerThreads"), 1, MAX_WORKER_THREADS);
            final int payloadSize = parseInt(config.get("payloadSize"), 1024, 1, 10_485_760);
            final int replyPayloadSize = parseInt(config.get("replyPayloadSize"), payloadSize, 1, 10_485_760);
            final int requestTimeoutMs = parseInt(
                    config.get("requestTimeoutMs"), DEFAULT_REQUEST_TIMEOUT_MS, 100, 120_000);
            final boolean rawTextPayload =
                    "TEXT".equalsIgnoreCase(config.getOrDefault("payloadFormat", "BYTES").trim())
                            || "TEXT_MESSAGE".equalsIgnoreCase(config.getOrDefault("payloadFormat", "").trim());
            final boolean txEnabled = Boolean.parseBoolean(config.getOrDefault("txEnabled", "false"));
            final boolean persistent = Boolean.parseBoolean(config.getOrDefault("persistent", "true"));
            // Finding 5: Destructive queue purging defaults strictly to false
            final boolean doPurge = Boolean.parseBoolean(config.getOrDefault("purgeQueues", "false"));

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
                    String err = "Invalid XSD envelope configuration: " + conciseReason(e);
                    addUiLog("[ERR] " + err);
                    return StartOutcome.invalid(err);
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
                    String err = "Invalid custom headers configuration: " + conciseReason(e);
                    addUiLog("[ERR] " + err);
                    return StartOutcome.invalid(err);
                }
            } else {
                compiledHeaders = null;
            }

            String sweepPlanRole = "ROUNDTRIP".equals(role) ? "REQUESTER" : role;
            final SweepPlan plan = SweepPlan.fromConfig(
                    config, protocol, sweepPlanRole, configuredQueues, pThreads, cThreads,
                    configuredMaxConnections, payloadSize, compiledEnvelope != null);

            final int queues = plan.isStepped()
                    ? parseOptionalInt(config.get("sweepQueues"), configuredQueues, 1, 500)
                    : Math.max(1, configuredQueues);
            final int maxConnections = plan.configuredMaxConnections();

            if (queues > 1 && !queuePattern.contains("{n}")) {
                addUiLog("[INFO] Pattern '" + queuePattern + "' has no {n}; appending .1.." + queues + " automatically.");
            }
            if ("CORE".equalsIgnoreCase(protocol)
                    && ((compiledEnvelope == null && rawTextPayload)
                            || (compiledEnvelope != null && compiledEnvelope.jmsFormat() == JmsPayloadFormat.TEXT_MESSAGE))) {
                addUiLog("[INFO] TextMessage over Artemis CORE encodes strings as UTF-16 (~2x wire/journal bytes); use BytesMessage for exact byte parity.");
            }

            final String latencyModeOpt = config.getOrDefault("latencyMode", "").trim();
            final boolean measureInJvmTransit = "BOTH".equals(role)
                    && ("TRANSIT".equalsIgnoreCase(latencyModeOpt) || "E2E".equalsIgnoreCase(latencyModeOpt));

            final String effectiveSendMode = resolveEffectiveSendMode(
                    role, protocol, effectiveUri, persistent, txEnabled);
            final String latencyMetric = resolveLatencyMetric(role, measureInJvmTransit);
            final String latencyUnit = "RECEIVER".equals(role) ? "ms" : "us";

            final BrokerMetadata brokerMeta = new BrokerMetadata(
                    config.getOrDefault("brokerProfileName", config.getOrDefault("brokerUrl", "Custom Broker")),
                    config.getOrDefault("brokerType", "ARTEMIS"),
                    protocol,
                    maskedUri,
                    effectiveSendMode
            );

            final Long reportTargetRate = plan.isOpenLoop()
                    ? Long.valueOf(plan.targetRatePerThreadMsgPerSec() > 0L
                            ? plan.targetRatePerThreadMsgPerSec()
                            : plan.targetRateMsgPerSec())
                    : null;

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
                    plan.measureSecPerStep(),
                    plan.pacingMode(),
                    reportTargetRate,
                    latencyMetric,
                    latencyUnit
            );

            final RunContext ctx = new RunContext(
                    tokenRunId,
                    role,
                    plan,
                    queues,
                    maxConnections,
                    payloadSize,
                    replyPayloadSize,
                    persistent,
                    txEnabled,
                    rawTextPayload,
                    compiledEnvelope != null,
                    doPurge,
                    measureInJvmTransit,
                    requestTimeoutMs,
                    explicitTotalConsumers,
                    effectiveSendMode,
                    latencyMetric,
                    latencyUnit
            );

            this.activeRun = ctx;
            this.latestRun = ctx;
            lifecycleState.set(doPurge ? EngineLifecycleState.PURGING : EngineLifecycleState.RUNNING);

            Thread runner = Thread.ofPlatform()
                    .name("benchmark-runner-" + ctx.shortId)
                    .start(() -> executeRunLifecycle(
                            ctx,
                            protocol,
                            builtUri.haActive(),
                            effectiveUri,
                            maskedUri,
                            username,
                            password,
                            queues,
                            maxConnections,
                            cThreads,
                            queuePattern,
                            replyQueuePattern,
                            usesReplyQueues,
                            payloadSize,
                            txEnabled,
                            persistent,
                            compiledEnvelope,
                            compiledHeaders,
                            maxProducerRecoveryAttempts,
                            brokerMeta,
                            workloadMeta
                    ));
            ctx.runnerThread = runner;
            handedOffToRunner = true;
            return StartOutcome.started("Benchmark started (" + plan.mode() + " on " + maskedUri + ").");
        } finally {
            if (!handedOffToRunner) {
                lifecycleState.set(EngineLifecycleState.IDLE);
            }
        }
    }

    private void executeRunLifecycle(
            RunContext ctx,
            String protocol,
            boolean haActive,
            String effectiveUri,
            String maskedUri,
            String username,
            String password,
            int queues,
            int maxConnections,
            int cThreads,
            String queuePattern,
            String replyQueuePattern,
            boolean usesReplyQueues,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxProducerRecoveryAttempts,
            BrokerMetadata brokerMeta,
            WorkloadMetadata workloadMeta
    ) {
        RunReport completedReport = null;
        try {
            if ("AMQP".equals(protocol)) {
                ctx.underlyingConnectionFactory = new JmsConnectionFactory(username, password, effectiveUri);
                String modeLabel = haActive ? "AMQP 1.0 (Failover)" : "AMQP 1.0";
                addUiLog("[CONN] Connecting via " + modeLabel + " [" + ctx.effectiveSendMode + "] -> " + maskedUri);
            } else {
                ctx.underlyingConnectionFactory = new ActiveMQConnectionFactory(effectiveUri, username, password);
                String modeLabel = haActive ? "Artemis CORE (HA)" : "Artemis CORE";
                addUiLog("[CONN] Connecting via " + modeLabel + " [" + ctx.effectiveSendMode + "] -> " + maskedUri);
            }

            if (!ctx.isActive()) {
                return;
            }

            // Verify broker connectivity & credentials up front (abortable by stop())
            Connection probe = ctx.underlyingConnectionFactory.createConnection();
            ctx.activeProbeConnection = probe;
            try {
                if (ctx.isActive()) {
                    probe.start();
                }
            } finally {
                ctx.activeProbeConnection = null;
                try {
                    probe.close();
                } catch (Exception ignored) {
                }
            }

            if (!ctx.isActive()) {
                return;
            }

            if (ctx.purging.get()) {
                ctx.phase = "PURGING";
                ctx.purgeStartTimeMs = System.currentTimeMillis();
                drainQueuesParallel(ctx, queues, queuePattern, replyQueuePattern, usesReplyQueues);
                ctx.purging.set(false);
                if (ctx.isActive()) {
                    lifecycleState.compareAndSet(EngineLifecycleState.PURGING, EngineLifecycleState.RUNNING);
                }
            }

            if (!ctx.isActive()) {
                return;
            }

            ctx.producedCount.set(0);
            ctx.consumedCount.set(0);
            ctx.claimedMessages.set(0);
            ctx.allProducedNano.set(0L);
            ctx.lastConsumedNano.set(0L);
            ctx.drainTimeoutLogged.set(false);
            ctx.completedElapsedSec = 0;
            ctx.phaseStartElapsedSec = 0;
            ctx.currentPhasePlannedSec = 0;
            ctx.inFlightRequests.clear();
            ctx.measureStartTimeMs = System.currentTimeMillis();

            String firstQueue = resolveQueueName(queuePattern, 1, queues);
            String queueDesc = queues == 1
                    ? "1 (" + firstQueue + ")"
                    : queues + " (" + firstQueue + " .. " + resolveQueueName(queuePattern, queues, queues) + ")";
            String runTypeLabel = ctx.plan.isStepped() ? "Stepped Benchmark" : "Single Run";
            String connCapTag = " | Max Conns: " + maxConnections + "/side";
            String pacingTag = ctx.plan.isOpenLoop()
                    ? " | Open-Loop target=" + ctx.configuredTargetRate + " msg/s"
                    : "";
            addUiLog("[RUN] Starting " + runTypeLabel + "! Role: " + ctx.role
                    + " | Queue(s): " + queueDesc + connCapTag + pacingTag);

            WorkloadStepController stepController = new WorkloadStepController() {
                @Override
                public void onBeforeStepScaling(
                        int stepNumber,
                        int totalSteps,
                        int targetThreads,
                        int targetConnections) {
                    ctx.stepIndex = stepNumber;
                    ctx.phase = "SCALING";
                    ctx.currentPhasePlannedSec = 0;
                    if (ctx.plan.countBased()) {
                        ctx.measurementGateOpen.set(false);
                    }
                }

                @Override
                public void onPhaseEntered(
                        int stepNumber,
                        int totalSteps,
                        String phase,
                        int plannedPhaseDurationSec,
                        int completedElapsedSec) {
                    ctx.stepIndex = stepNumber;
                    ctx.phase = phase;
                    ctx.completedElapsedSec = completedElapsedSec;
                    ctx.phaseStartElapsedSec = completedElapsedSec;
                    ctx.currentPhasePlannedSec = plannedPhaseDurationSec;

                    if ("WARMUP".equals(phase)) {
                        ctx.warmupActive.set(true);
                        ctx.measurementGateOpen.set(true);
                        unparkAllProducerWorkers(ctx);
                    } else if ("MEASURING".equals(phase)) {
                        ctx.warmupActive.set(false);
                        if (ctx.plan.countBased()) {
                            ctx.claimedMessages.set(0L);
                            ctx.producedCount.set(0L);
                            ctx.consumedCount.set(0L);
                            ctx.allProducedNano.set(0L);
                            ctx.lastConsumedNano.set(0L);
                            ctx.drainTimeoutLogged.set(false);
                        }
                        ctx.measurementGateOpen.set(true);
                        unparkAllProducerWorkers(ctx);
                    }
                }

                @Override
                public void applyStepScaling(int stepThreads, int targetConnections) {
                    int cappedConns = Math.min(stepThreads, maxConnections);
                    int effectiveTargetConns = ctx.plan.isStepped()
                            ? cappedConns
                            : Math.min(targetConnections, maxConnections);
                    scaleRuntimeWorkload(
                            ctx, maxConnections, cThreads, stepThreads, effectiveTargetConns,
                            queuePattern, replyQueuePattern, usesReplyQueues,
                            payloadSize, txEnabled, persistent,
                            compiledEnvelope, compiledHeaders, maxProducerRecoveryAttempts);
                }

                @Override
                public int currentActiveThreads() {
                    return ctx.activeThreads;
                }

                @Override
                public int currentActiveConnections() {
                    return ctx.activeConnections;
                }

                @Override
                public String describeActiveConcurrency() {
                    int p = ctx.activeProducerThreads;
                    int c = ctx.activeConsumerThreads;
                    if ("ROUNDTRIP".equals(ctx.role)) {
                        return p + " Req / " + ctx.activeResponderThreads + " Resp";
                    }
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
                    return isRunCountTargetSatisfied(ctx);
                }

                @Override
                public void onStepTransitionLog(String message) {
                    addUiLog(message);
                }
            };

            completedReport = ctx.orchestrator.execute(
                    ctx.plan,
                    brokerMeta,
                    workloadMeta,
                    ctx.telemetry,
                    stepController,
                    tick -> {
                        ctx.latestTick = tick;
                        ctx.phase = tick.phase();
                        ctx.stepIndex = tick.stepIndex();
                        ctx.completedElapsedSec = tick.elapsedSec();
                        ctx.currentProducedRate = tick.sentPerSec();
                        ctx.currentConsumedRate = tick.recvPerSec();
                    }
            );
        } catch (Exception e) {
            if (ctx.isActive()) {
                addUiLog("[ERR] Error during benchmark execution: " + conciseReason(e));
            }
        } finally {
            // Finding 12: Remain strictly in STOPPING until all per-run resources are torn down
            ctx.cancelRequested.set(true);
            ctx.purging.set(false);
            ctx.inReconnectWindow.set(false);
            ctx.warmupActive.set(false);
            ctx.measurementGateOpen.set(true);
            ctx.phase = "STOPPING";
            lifecycleState.set(EngineLifecycleState.STOPPING);

            cleanupRuntimeResources(ctx);

            long skewCount = ctx.telemetry.getClockSkewSampleCount();
            if (skewCount > 0L) {
                addUiLog("[WARN] Detected " + skewCount
                        + " message(s) with negative JMSTimestamp transit (producer/consumer wall-clock skew).");
            }

            ctx.endTimeMs = System.currentTimeMillis();
            List<StepRateSnapshot> stepRates = ctx.telemetry.getStepRateSnapshots();
            if (completedReport != null
                    && !completedReport.stepSummaries().isEmpty()
                    && stepRates.size() == completedReport.stepSummaries().size()) {
                int refIdx = selectReferenceStepIndex(completedReport);
                StepRateSnapshot refRates = stepRates.get(refIdx);
                ctx.currentProducedRate = Math.round(refRates.sentPerSec());
                ctx.currentConsumedRate = Math.round(refRates.recvPerSec());
            } else if (ctx.measureStartTimeMs > 0 && ctx.endTimeMs > ctx.measureStartTimeMs) {
                long totalSec = Math.max(1L, (ctx.endTimeMs - ctx.measureStartTimeMs) / 1_000L);
                ctx.currentProducedRate = ctx.producedCount.get() / totalSec;
                ctx.currentConsumedRate = ctx.consumedCount.get() / totalSec;
            }

            if (completedReport != null && !completedReport.stepSummaries().isEmpty() && reportRepository != null) {
                reportRepository.save(completedReport);
                lastCompletedRunId = completedReport.runId();
                addUiLog("[REPORT] Saved run report " + completedReport.runId()
                        + " (peak " + completedReport.highlights().peakMsgPerSec() + " msg/s).");
            }

            ctx.activeThreads = 0;
            ctx.activeProducerThreads = 0;
            ctx.activeConsumerThreads = 0;
            ctx.activeResponderThreads = 0;
            ctx.activeConnections = 0;
            ctx.activeProducerConnections = 0;
            ctx.activeConsumerConnections = 0;
            ctx.activeResponderConnections = 0;
            ctx.activeTotalConnections = 0;
            ctx.activeQueues = 0;
            ctx.phase = "IDLE";

            if (activeRun == ctx) {
                activeRun = null;
            }
            addUiLog("[DONE] Benchmark completely and cleanly shut down.");
            lifecycleState.set(EngineLifecycleState.IDLE);
        }
    }

    private static int selectReferenceStepIndex(RunReport report) {
        List<SweepStepSummary> summaries = report.stepSummaries();
        if (summaries.size() <= 1 || report.highlights() == null) {
            return 0;
        }
        int optimalThreads = report.highlights().optimalThreads();
        for (int i = 0; i < summaries.size(); i++) {
            if (summaries.get(i).threads() == optimalThreads) {
                return i;
            }
        }
        int peakIdx = 0;
        for (int i = 1; i < summaries.size(); i++) {
            if (summaries.get(i).primaryMsgPerSec() > summaries.get(peakIdx).primaryMsgPerSec()) {
                peakIdx = i;
            }
        }
        return peakIdx;
    }

    private boolean isRunCountTargetSatisfied(RunContext ctx) {
        if (!ctx.plan.countBased()) {
            return false;
        }
        long target = ctx.plan.targetMessageCount();
        if (target <= 0L) {
            return false;
        }
        if ("SENDER".equals(ctx.role)) {
            return ctx.producedCount.get() >= target;
        }
        if ("RECEIVER".equals(ctx.role) || "RESPONDER".equals(ctx.role)) {
            return ctx.consumedCount.get() >= target;
        }
        // BOTH, REQUESTER, ROUNDTRIP require both production and consumption/replies to complete
        if (ctx.producedCount.get() < target) {
            return false;
        }
        if (ctx.consumedCount.get() >= target) {
            return true;
        }
        long allSentAt = ctx.allProducedNano.get();
        if (allSentAt == 0L) {
            long now = System.nanoTime();
            ctx.allProducedNano.compareAndSet(0L, now);
            allSentAt = ctx.allProducedNano.get();
        }
        long lastProgressNano = Math.max(allSentAt, ctx.lastConsumedNano.get());
        if (System.nanoTime() - lastProgressNano >= COUNT_DRAIN_IDLE_TIMEOUT_NANOS) {
            if (ctx.drainTimeoutLogged.compareAndSet(false, true)) {
                addUiLog("[WARN] Count target drain timeout ("
                        + ctx.consumedCount.get() + "/" + target + " consumed); finalizing run.");
            }
            return true;
        }
        return false;
    }

    private void unparkAllProducerWorkers(RunContext ctx) {
        ctx.scaleLock.lock();
        try {
            for (ProducerWorkerHandle handle : ctx.producerWorkers) {
                LockSupport.unpark(handle.thread());
            }
        } finally {
            ctx.scaleLock.unlock();
        }
    }

    private void scaleRuntimeWorkload(
            RunContext ctx,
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
            int maxProducerRecoveryAttempts
    ) {
        if (!ctx.isActive()) {
            return;
        }
        try {
            ctx.scaleLock.lockInterruptibly();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
        }

        try {
            if (!ctx.isActive()) {
                return;
            }
            String role = ctx.role;
            SweepPlan plan = ctx.plan;
            int queues = ctx.queues;

            boolean isRoundTrip = "ROUNDTRIP".equals(role);
            boolean isRequesterLike = "REQUESTER".equals(role) || isRoundTrip;
            boolean hasProducers = "SENDER".equals(role) || "BOTH".equals(role) || isRequesterLike;
            boolean hasConsumers = !"SENDER".equals(role);

            if (hasProducers) {
                long stepIntervalNanos = plan.expectedProducerIntervalNanos(stepThreads);
                long stepIntervalMicros = plan.expectedProducerIntervalMicros(stepThreads);
                ctx.producerIntervalNanos.set(stepIntervalNanos);
                ctx.telemetry.setExpectedIntervalMicros(stepIntervalMicros);
            } else {
                ctx.producerIntervalNanos.set(0L);
                ctx.telemetry.setExpectedIntervalMicros(0L);
            }

            int desiredConsumerThreads = 0;
            int desiredConsumerConnections = 0;
            if (hasConsumers) {
                if ("RECEIVER".equals(role) || "RESPONDER".equals(role)) {
                    desiredConsumerThreads = Math.clamp(stepThreads, 1, MAX_WORKER_THREADS);
                    desiredConsumerConnections = Math.min(maxConnectionsCeiling, targetConnections);
                } else if (plan.isStepped()) {
                    if (plan.consumerSweepPolicy() == ConsumerSweepPolicy.MATCH_STEPS) {
                        desiredConsumerThreads = Math.clamp(stepThreads, 1, MAX_WORKER_THREADS);
                        desiredConsumerConnections = Math.min(maxConnectionsCeiling, targetConnections);
                    } else {
                        int baseConsumers = ctx.explicitTotalConsumers != null
                                ? ctx.explicitTotalConsumers
                                : Math.min(MAX_WORKER_THREADS, queues * configuredConsumerThreadsPerQueue);
                        desiredConsumerThreads = Math.clamp(
                                Math.max(baseConsumers, Math.min(plan.maxThreadsInPlan(), 64)),
                                1,
                                MAX_WORKER_THREADS
                        );
                        desiredConsumerConnections = Math.min(maxConnectionsCeiling,
                                Math.max(1, Math.min(desiredConsumerThreads, 32)));
                    }
                } else {
                    int baseConsumers = ctx.explicitTotalConsumers != null
                            ? ctx.explicitTotalConsumers
                            : Math.min(MAX_WORKER_THREADS, queues * configuredConsumerThreadsPerQueue);
                    desiredConsumerThreads = Math.clamp(baseConsumers, 1, MAX_WORKER_THREADS);
                    desiredConsumerConnections = Math.min(maxConnectionsCeiling, desiredConsumerThreads);
                }
            }

            // 1. Scale primary consumers / reply listeners first so reply queues are ready
            int activeConsumerConns = 0;
            if (hasConsumers) {
                String listenPattern = isRequesterLike ? replyQueuePattern : queuePattern;
                activeConsumerConns = scaleListenerPool(
                        ctx,
                        ctx.consumerConnectionSlots,
                        ctx.consumerContainers,
                        listenPattern,
                        queues,
                        desiredConsumerThreads,
                        desiredConsumerConnections,
                        txEnabled,
                        false
                );
                ctx.activeConsumerThreads = desiredConsumerThreads;
            } else {
                ctx.activeConsumerThreads = 0;
            }
            ctx.activeConsumerConnections = activeConsumerConns;

            // 2. Scale embedded responder pool when running self-contained ROUNDTRIP
            int activeResponderConns = 0;
            if (isRoundTrip && ctx.isActive()) {
                activeResponderConns = scaleListenerPool(
                        ctx,
                        ctx.responderConnectionSlots,
                        ctx.responderContainers,
                        queuePattern,
                        queues,
                        desiredConsumerThreads,
                        desiredConsumerConnections,
                        txEnabled,
                        true
                );
                ctx.activeResponderThreads = desiredConsumerThreads;
            } else {
                ctx.activeResponderThreads = 0;
            }
            ctx.activeResponderConnections = activeResponderConns;

            // 3. Scale producers / closed-loop requesters; publish connection counts before starting worker threads
            int activeProducerConns = 0;
            if (hasProducers && ctx.isActive()) {
                int desiredProducerConns = Math.max(
                        1, Math.min(stepThreads, Math.min(targetConnections, maxConnectionsCeiling)));
                if (ctx.producerWorkers.size() > stepThreads) {
                    trimProducerWorkers(ctx, stepThreads);
                }
                activeProducerConns = scaleProducerConnectionSlots(ctx, desiredProducerConns);
                ctx.activeProducerConnections = activeProducerConns;
                ctx.activeTotalConnections = activeProducerConns + activeConsumerConns + activeResponderConns;
                ctx.activeConnections = hasProducers && hasConsumers
                        ? Math.max(activeProducerConns, Math.max(activeConsumerConns, activeResponderConns))
                        : (hasProducers ? activeProducerConns : activeConsumerConns);
                ctx.activeThreads = stepThreads;

                scaleProducerWorkers(
                        ctx, stepThreads, queues,
                        queuePattern, replyQueuePattern, usesReplyQueues,
                        payloadSize, txEnabled, persistent, compiledEnvelope, compiledHeaders,
                        maxProducerRecoveryAttempts);
                ctx.activeProducerThreads = ctx.producerWorkers.size();
            } else if (!hasProducers) {
                ctx.activeProducerThreads = 0;
                ctx.activeProducerConnections = 0;
            }

            ctx.activeThreads = stepThreads;
            ctx.activeProducerConnections = activeProducerConns;
            ctx.activeConsumerConnections = activeConsumerConns;
            ctx.activeResponderConnections = activeResponderConns;
            ctx.activeTotalConnections = activeProducerConns + activeConsumerConns + activeResponderConns;
            ctx.activeConnections = hasProducers && hasConsumers
                    ? Math.max(activeProducerConns, Math.max(activeConsumerConns, activeResponderConns))
                    : (hasProducers ? activeProducerConns : activeConsumerConns);
        } finally {
            ctx.scaleLock.unlock();
        }
    }

    private int scaleProducerConnectionSlots(RunContext ctx, int desiredConnections) {
        ConnectionFactory rawFactory = ctx.underlyingConnectionFactory;
        if (rawFactory == null || desiredConnections <= 0 || !ctx.isActive()) {
            return 0;
        }

        List<ProducerConnectionSlot> newlyAdded = new ArrayList<>();
        while (ctx.producerConnectionSlots.size() < desiredConnections && ctx.isActive()) {
            ProducerConnectionSlot slot = new ProducerConnectionSlot(rawFactory, ctx.cancelRequested::get);
            ctx.producerConnectionSlots.add(slot);
            newlyAdded.add(slot);
        }

        // Pre-establish physical TCP connections on bounded Virtual Threads (Finding 13)
        if (!newlyAdded.isEmpty() && ctx.isActive()) {
            runBoundedVirtualTasks(ctx, newlyAdded, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> {
                if (!ctx.isActive()) {
                    return;
                }
                try {
                    slot.acquire();
                } catch (Exception ignored) {
                    // Lazy reconnect inside produceLoop handles transient failover windows
                }
            });
        }

        List<ProducerConnectionSlot> excess = new ArrayList<>();
        while (ctx.producerConnectionSlots.size() > desiredConnections) {
            excess.add(ctx.producerConnectionSlots.removeLast());
        }
        if (!excess.isEmpty()) {
            runBoundedVirtualTasks(ctx, excess, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> slot.close());
        }

        return ctx.producerConnectionSlots.size();
    }

    private int scaleListenerPool(
            RunContext ctx,
            CopyOnWriteArrayList<SharedConsumerConnectionSlot> connectionSlots,
            List<BenchmarkListenerContainer> containers,
            String listenPattern,
            int queues,
            int totalConsumerThreads,
            int maxConnections,
            boolean txEnabled,
            boolean embeddedResponder
    ) {
        ConnectionFactory rawFactory = ctx.underlyingConnectionFactory;
        if (rawFactory == null || totalConsumerThreads <= 0 || !ctx.isActive()) {
            return 0;
        }

        int activeQueuesAtStep = Math.min(totalConsumerThreads, queues);
        int desiredPhysicalSlots = Math.max(1, Math.min(totalConsumerThreads, Math.max(1, maxConnections)));
        int desiredContainers = Math.min(totalConsumerThreads, Math.max(activeQueuesAtStep, desiredPhysicalSlots));

        // 1. Scale shared physical TCP connection slots strictly within maxConnections
        List<SharedConsumerConnectionSlot> newlyAddedSlots = new ArrayList<>();
        while (connectionSlots.size() < desiredPhysicalSlots && ctx.isActive()) {
            SharedConsumerConnectionSlot slot = new SharedConsumerConnectionSlot(rawFactory, ctx.cancelRequested::get);
            connectionSlots.add(slot);
            newlyAddedSlots.add(slot);
        }
        if (!newlyAddedSlots.isEmpty() && ctx.isActive()) {
            runBoundedVirtualTasks(ctx, newlyAddedSlots, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> {
                if (!ctx.isActive()) {
                    return;
                }
                try {
                    slot.acquireProxy();
                } catch (Exception ignored) {
                    // DMLC recovery backoff reconnects lazily during failover windows
                }
            });
        }

        List<SharedConsumerConnectionSlot> excessSlots = new ArrayList<>();
        while (connectionSlots.size() > desiredPhysicalSlots) {
            excessSlots.add(connectionSlots.removeLast());
        }
        if (!excessSlots.isEmpty()) {
            runBoundedVirtualTasks(ctx, excessSlots, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> slot.close());
        }

        // 2. Scale listener containers multiplexed across the bounded physical connection slots
        List<BenchmarkListenerContainer> newlyCreated = new ArrayList<>();
        while (containers.size() < desiredContainers && ctx.isActive()) {
            int idx = containers.size();
            String queueName = resolveQueueName(listenPattern, (idx % queues) + 1, queues);

            BenchmarkListenerContainer dmlc = new BenchmarkListenerContainer();
            StripedConsumerConnectionFactory stripedFactory =
                    new StripedConsumerConnectionFactory(connectionSlots, ctx.cancelRequested::get, idx);
            SessionAwareMessageListener<Message> runBoundListener = embeddedResponder
                    ? (msg, sess) -> handleEmbeddedResponderMessage(ctx, dmlc, msg, sess, txEnabled)
                    : (msg, sess) -> handleInboundMessage(ctx, dmlc, msg, sess, txEnabled);

            dmlc.setConnectionFactory(stripedFactory);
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
            dmlc.setMessageListener(runBoundListener);
            dmlc.initialize();

            containers.add(dmlc);
            newlyCreated.add(dmlc);
        }

        if (!newlyCreated.isEmpty() && ctx.isActive()) {
            runBoundedVirtualTasks(ctx, newlyCreated, IO_VIRTUAL_THREAD_CONCURRENCY, dmlc -> {
                if (ctx.isActive()) {
                    dmlc.start();
                }
            });
        }

        List<BenchmarkListenerContainer> extraContainers = new ArrayList<>();
        while (containers.size() > desiredContainers) {
            extraContainers.add(containers.removeLast());
        }
        if (!extraContainers.isEmpty()) {
            runBoundedVirtualTasks(ctx, extraContainers, IO_VIRTUAL_THREAD_CONCURRENCY, extra -> {
                try {
                    extra.shutdown();
                } catch (Exception ignored) {
                }
            });
        }

        int activeContainerCount = Math.min(desiredContainers, containers.size());
        for (int qIdx = 0; qIdx < activeQueuesAtStep && ctx.isActive(); qIdx++) {
            int threadsForQueue = (totalConsumerThreads / activeQueuesAtStep)
                    + (qIdx < (totalConsumerThreads % activeQueuesAtStep) ? 1 : 0);

            List<BenchmarkListenerContainer> queueContainers = new ArrayList<>();
            for (int cIdx = qIdx; cIdx < activeContainerCount; cIdx += queues) {
                queueContainers.add(containers.get(cIdx));
            }
            if (queueContainers.isEmpty()) {
                continue;
            }

            int k = queueContainers.size();
            int basePerContainer = threadsForQueue / k;
            int remPerContainer = threadsForQueue % k;

            for (int j = 0; j < k; j++) {
                int targetForContainer = Math.max(1, basePerContainer + (j < remPerContainer ? 1 : 0));
                BenchmarkListenerContainer c = queueContainers.get(j);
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

        return connectionSlots.size();
    }

    private void scaleProducerWorkers(
            RunContext ctx,
            int targetProducerThreads,
            int queues,
            String queuePattern,
            String replyQueuePattern,
            boolean usesReplyQueues,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxRecoveryAttempts
    ) {
        if (ctx.producerConnectionSlots.isEmpty()) {
            return;
        }

        while (ctx.producerWorkers.size() < targetProducerThreads && ctx.isActive()) {
            int idx = ctx.producerWorkers.size();
            int queueIdx = (idx % queues) + 1;
            int slotIdx = idx % ctx.producerConnectionSlots.size();
            ProducerConnectionSlot connectionSlot = ctx.producerConnectionSlots.get(slotIdx);

            String reqQueueName = resolveQueueName(queuePattern, queueIdx, queues);
            String repQueueName = usesReplyQueues ? resolveQueueName(replyQueuePattern, queueIdx, queues) : null;

            AtomicBoolean workerActive = new AtomicBoolean(true);
            Thread workerThread = Thread.ofPlatform()
                    .name("mq-producer-" + ctx.shortId + "-" + idx)
                    .start(() -> produceLoop(
                            ctx,
                            workerActive,
                            connectionSlot,
                            reqQueueName,
                            repQueueName,
                            payloadSize,
                            txEnabled,
                            persistent,
                            compiledEnvelope,
                            compiledHeaders,
                            maxRecoveryAttempts
                    ));
            ctx.producerWorkers.add(new ProducerWorkerHandle(workerThread, workerActive));
        }

        if (ctx.producerWorkers.size() > targetProducerThreads) {
            trimProducerWorkers(ctx, targetProducerThreads);
        }
    }

    private void trimProducerWorkers(RunContext ctx, int targetProducerThreads) {
        List<ProducerWorkerHandle> removed = new ArrayList<>();
        while (ctx.producerWorkers.size() > targetProducerThreads) {
            ProducerWorkerHandle handle = ctx.producerWorkers.removeLast();
            handle.active().set(false);
            LockSupport.unpark(handle.thread());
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
                for (ProducerWorkerHandle remaining : handles) {
                    remaining.thread().interrupt();
                }
                break;
            }
        }
        for (ProducerWorkerHandle h : handles) {
            if (h.thread().isAlive()) {
                try {
                    h.thread().join(250L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void cleanupRuntimeResources(RunContext ctx) {
        // Clear interrupt flag on runner thread so graceful teardown joins/closes execute cleanly
        Thread.interrupted();

        List<ProducerWorkerHandle> activeHandles;
        List<ProducerConnectionSlot> producerSlotsToClose;
        List<BenchmarkListenerContainer> responderContainersToClose;
        List<SharedConsumerConnectionSlot> responderSlotsToClose;
        List<BenchmarkListenerContainer> consumerContainersToClose;
        List<SharedConsumerConnectionSlot> consumerSlotsToClose;

        ctx.scaleLock.lock();
        try {
            activeHandles = new ArrayList<>(ctx.producerWorkers);
            ctx.producerWorkers.clear();
            producerSlotsToClose = new ArrayList<>(ctx.producerConnectionSlots);
            ctx.producerConnectionSlots.clear();
            responderContainersToClose = new ArrayList<>(ctx.responderContainers);
            ctx.responderContainers.clear();
            responderSlotsToClose = new ArrayList<>(ctx.responderConnectionSlots);
            ctx.responderConnectionSlots.clear();
            consumerContainersToClose = new ArrayList<>(ctx.consumerContainers);
            ctx.consumerContainers.clear();
            consumerSlotsToClose = new ArrayList<>(ctx.consumerConnectionSlots);
            ctx.consumerConnectionSlots.clear();
        } finally {
            ctx.scaleLock.unlock();
        }

        // 1. Signal and stop producers/requesters first; closing slots unblocks any flow-controlled send()
        if (!activeHandles.isEmpty()) {
            for (ProducerWorkerHandle h : activeHandles) {
                h.active().set(false);
                LockSupport.unpark(h.thread());
            }
            joinAndStopProducerHandles(activeHandles);
            addUiLog("[OK] Producer threads gracefully finished and stopped.");
        }

        if (!producerSlotsToClose.isEmpty()) {
            runBoundedVirtualTasks(null, producerSlotsToClose, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> slot.close());
            addUiLog("[OK] Producer connections (" + producerSlotsToClose.size() + ") closed gracefully.");
        }

        // 2. Shut down embedded responder containers and connections (ROUNDTRIP)
        if (!responderContainersToClose.isEmpty()) {
            runBoundedVirtualTasks(null, responderContainersToClose, IO_VIRTUAL_THREAD_CONCURRENCY, c -> {
                try {
                    c.shutdown();
                } catch (Exception ignored) {
                }
            });
        }
        if (!responderSlotsToClose.isEmpty()) {
            runBoundedVirtualTasks(null, responderSlotsToClose, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> slot.close());
        }

        // 3. Shut down consumer / reply-listener containers and shared consumer connections
        if (!consumerContainersToClose.isEmpty()) {
            addUiLog("[STOP] Shutting down consumers gracefully...");
            runBoundedVirtualTasks(null, consumerContainersToClose, IO_VIRTUAL_THREAD_CONCURRENCY, c -> {
                try {
                    c.shutdown();
                } catch (Exception ignored) {
                }
            });
            addUiLog("[OK] All consumers cleanly disconnected.");
        }
        if (!consumerSlotsToClose.isEmpty()) {
            runBoundedVirtualTasks(null, consumerSlotsToClose, IO_VIRTUAL_THREAD_CONCURRENCY, slot -> slot.close());
        }

        // 4. Close any cached RESPONDER MessageProducers bound to listener sessions
        CachedReplySender cached;
        while ((cached = ctx.allReplySenders.poll()) != null) {
            cached.closeQuietly();
        }

        Connection probe = ctx.activeProbeConnection;
        ctx.activeProbeConnection = null;
        if (probe != null) {
            try {
                probe.close();
            } catch (Exception ignored) {
            }
        }

        ConnectionFactory rawFactory = ctx.underlyingConnectionFactory;
        ctx.underlyingConnectionFactory = null;
        if (rawFactory instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
        ctx.inFlightRequests.clear();
    }

    /**
     * Executes blocking I/O tasks concurrently on Java 25 Virtual Threads bounded by a semaphore,
     * avoiding {@code ForkJoinPool.commonPool()} starvation on 1-2 vCPU containers (Finding 13).
     */
    private <T> void runBoundedVirtualTasks(
            RunContext nullableCtx,
            Collection<T> items,
            int maxConcurrency,
            Consumer<T> task
    ) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Semaphore gate = new Semaphore(Math.max(1, maxConcurrency));
        ExecutorService vExec = Executors.newVirtualThreadPerTaskExecutor();
        if (nullableCtx != null) {
            nullableCtx.activeIoExecutors.add(vExec);
        }
        try {
            List<Future<?>> futures = new ArrayList<>(items.size());
            for (T item : items) {
                futures.add(vExec.submit(() -> {
                    boolean acquired = false;
                    try {
                        gate.acquire();
                        acquired = true;
                        task.accept(item);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (acquired) {
                            gate.release();
                        }
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    vExec.shutdownNow();
                    break;
                } catch (Exception ignored) {
                }
            }
        } finally {
            if (nullableCtx != null) {
                nullableCtx.activeIoExecutors.remove(vExec);
            }
            vExec.close();
        }
    }

    private void drainQueuesParallel(
            RunContext ctx,
            int queues,
            String queuePattern,
            String replyQueuePattern,
            boolean includeReplyQueues
    ) {
        ConnectionFactory rawFactory = ctx.underlyingConnectionFactory;
        if (rawFactory == null || !ctx.isActive()) {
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
        int workerCount = Math.min(Math.max(1, targetQueues.size()), PURGE_VIRTUAL_THREAD_CONCURRENCY);
        List<Integer> workerIndices = new ArrayList<>(workerCount);
        for (int w = 0; w < workerCount; w++) {
            workerIndices.add(w);
        }

        ctx.purgedMessages.set(0L);
        runBoundedVirtualTasks(ctx, workerIndices, PURGE_VIRTUAL_THREAD_CONCURRENCY, workerIdx -> {
            if (!ctx.purging.get() || !ctx.isActive()) {
                return;
            }
            try (Connection conn = rawFactory.createConnection();
                 Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                conn.start();
                for (int qIdx = workerIdx;
                     qIdx < targetQueues.size() && ctx.purging.get() && ctx.isActive();
                     qIdx += workerCount) {
                    Queue queue = session.createQueue(targetQueues.get(qIdx));
                    try (MessageConsumer consumer = session.createConsumer(queue)) {
                        while (ctx.purging.get() && ctx.isActive() && consumer.receive(100L) != null) {
                            ctx.purgedMessages.incrementAndGet();
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
        });

        if (ctx.isActive()) {
            addUiLog("[OK] Purge complete! Total of " + ctx.purgedMessages.get() + " old messages removed.");
        }
    }

    private void produceLoop(
            RunContext ctx,
            AtomicBoolean workerActive,
            ProducerConnectionSlot connectionSlot,
            String queueName,
            String replyQueueName,
            int payloadSize,
            boolean txEnabled,
            boolean persistent,
            CompiledXmlEnvelope compiledEnvelope,
            CompiledCustomHeaders compiledHeaders,
            int maxRecoveryAttempts
    ) {
        int cleanPayloadSize = Math.max(1, payloadSize);
        boolean useRawBytesPayload = compiledEnvelope == null && !ctx.rawTextPayload;
        byte[] staticBytes = useRawBytesPayload ? new byte[cleanPayloadSize] : null;
        if (staticBytes != null) {
            Arrays.fill(staticBytes, (byte) 'x');
        }
        String staticText = (compiledEnvelope == null && ctx.rawTextPayload)
                ? "x".repeat(cleanPayloadSize)
                : null;

        int deliveryMode = persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT;
        int ackMode = txEnabled ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE;
        boolean isRequesterLike = "REQUESTER".equals(ctx.role) || "ROUNDTRIP".equals(ctx.role);
        boolean attachReplyMeta = isRequesterLike && replyQueueName != null && !replyQueueName.isBlank();
        boolean stampInJvmNano = ctx.measureInJvmTransit;
        boolean countBased = ctx.plan.countBased();
        long targetMessageCount = ctx.plan.targetMessageCount();

        long localSeq = 0;
        String threadPrefix = Long.toHexString(System.nanoTime()) + "-";
        int consecutiveFailures = 0;
        boolean targetExhausted = false;

        while (ctx.isActive() && workerActive.get() && !ctx.purging.get() && !targetExhausted) {
            Connection connection = null;
            try {
                connection = connectionSlot.acquire();
                try (Session session = connection.createSession(txEnabled, ackMode)) {
                    Queue destination = session.createQueue(queueName);
                    Queue replyQueue = attachReplyMeta ? session.createQueue(replyQueueName) : null;

                    try (MessageProducer producer = session.createProducer(destination)) {
                        producer.setDeliveryMode(deliveryMode);

                        boolean useBytesMessage = useRawBytesPayload
                                || (compiledEnvelope != null
                                        && compiledEnvelope.jmsFormat() == JmsPayloadFormat.BYTES_MESSAGE);

                        BytesMessage bytesMessage = useBytesMessage ? session.createBytesMessage() : null;
                        if (bytesMessage != null && staticBytes != null) {
                            bytesMessage.writeBytes(staticBytes);
                            bytesMessage.reset();
                        }
                        TextMessage textMessage = useBytesMessage
                                ? null
                                : (compiledEnvelope == null
                                        ? session.createTextMessage(staticText)
                                        : session.createTextMessage());

                        Message outboundMessage = (bytesMessage != null)
                                ? bytesMessage
                                : Objects.requireNonNull(textMessage);

                        if (replyQueue != null) {
                            outboundMessage.setJMSReplyTo(replyQueue);
                        }

                        long nextScheduledSendNano = System.nanoTime();

                        while (ctx.isActive() && workerActive.get() && !ctx.purging.get()) {
                            if (!ctx.measurementGateOpen.get()) {
                                if (!awaitMeasurementGate(ctx, workerActive)) {
                                    break;
                                }
                                nextScheduledSendNano = System.nanoTime();
                            }

                            boolean countThisMessage = countBased && targetMessageCount > 0 && !ctx.warmupActive.get();
                            if (countThisMessage) {
                                if (ctx.claimedMessages.incrementAndGet() > targetMessageCount) {
                                    targetExhausted = true;
                                    break;
                                }
                            }

                            // Finding 7: Optional Open-Loop pacing schedule
                            long intervalNanos = ctx.producerIntervalNanos.get();
                            if (intervalNanos > 0L) {
                                if (!awaitScheduledSendSlot(ctx, workerActive, nextScheduledSendNano)) {
                                    break;
                                }
                            }

                            RenderedEnvelope rendered = (compiledEnvelope != null)
                                    ? compiledEnvelope.render(queueName)
                                    : null;

                            boolean hasCustomProps = stampInJvmNano
                                    || (compiledHeaders != null)
                                    || (rendered != null && !rendered.jmsProperties().isEmpty());
                            if (hasCustomProps) {
                                outboundMessage.clearProperties();
                            }

                            if (compiledHeaders != null) {
                                compiledHeaders.applyTo(outboundMessage, queueName);
                            }

                            int wireBytes = cleanPayloadSize;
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
                            if (stampInJvmNano) {
                                outboundMessage.setStringProperty(PROP_IN_JVM_RUN, ctx.runToken);
                                outboundMessage.setLongProperty(PROP_IN_JVM_NANO, sendStartNano);
                            }

                            PendingRequest pendingRequest = null;
                            if (isRequesterLike && correlationId != null) {
                                pendingRequest = new PendingRequest(Thread.currentThread(), sendStartNano);
                                ctx.inFlightRequests.put(correlationId, pendingRequest);
                            }

                            try {
                                producer.send(outboundMessage);
                                if (txEnabled) {
                                    session.commit();
                                }
                                long afterSendNano = System.nanoTime();
                                long sendMicros = Math.max(1L, (afterSendNano - sendStartNano) / 1_000L);

                                // Record send latency only when role measures producer operation (not RTT or E2E transit)
                                long producerSample = (isRequesterLike || stampInJvmNano) ? 0L : sendMicros;
                                ctx.telemetry.recordProduced(wireBytes, producerSample);

                                long totalSent = countThisMessage
                                        ? ctx.producedCount.incrementAndGet()
                                        : (!countBased ? ctx.producedCount.incrementAndGet() : ctx.producedCount.get());
                                consecutiveFailures = 0;
                                if (ctx.inReconnectWindow.compareAndSet(true, false)) {
                                    addUiLog("[OK] Failover / reconnect complete! Traffic resumed automatically.");
                                }

                                // Closed-loop synchronous reply wait for REQUESTER and ROUNDTRIP
                                if (pendingRequest != null) {
                                    boolean replied = awaitReply(ctx, workerActive, pendingRequest, ctx.requestTimeoutNanos);
                                    if (!replied) {
                                        PendingRequest timedOut = ctx.inFlightRequests.remove(correlationId);
                                        if (timedOut != null && ctx.isActive() && workerActive.get() && !ctx.purging.get()) {
                                            ctx.telemetry.recordError();
                                            logThrottledReplyTimeoutWarning(ctx, replyQueueName);
                                        }
                                    }
                                    afterSendNano = System.nanoTime();
                                }

                                if (intervalNanos > 0L) {
                                    // Stay locked to ideal grid across sub-interval jitter while skipping full omitted
                                    // slots after stalls in 1:1 alignment with HdrHistogram Coordinated Omission backfill
                                    nextScheduledSendNano += intervalNanos;
                                    long lagNanos = afterSendNano - nextScheduledSendNano;
                                    if (lagNanos >= intervalNanos) {
                                        long omittedSlots = lagNanos / intervalNanos;
                                        nextScheduledSendNano += omittedSlots * intervalNanos;
                                    }
                                }

                                if (countThisMessage && totalSent >= targetMessageCount) {
                                    ctx.allProducedNano.compareAndSet(0L, System.nanoTime());
                                    if ("SENDER".equals(ctx.role) || ctx.consumedCount.get() >= targetMessageCount) {
                                        ctx.orchestrator.notifyTargetReached();
                                    }
                                }
                            } catch (JMSException sendEx) {
                                if (correlationId != null) {
                                    ctx.inFlightRequests.remove(correlationId);
                                }
                                if (countThisMessage) {
                                    ctx.claimedMessages.decrementAndGet();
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
                ctx.telemetry.recordError();
                if (ctx.isActive()) {
                    addUiLog("[ERR] Broker authentication/authorization failed (" + queueName + "): " + secEx.getMessage());
                }
                break;
            } catch (Exception e) {
                if (!ctx.isActive() || !workerActive.get() || ctx.purging.get()) {
                    break;
                }
                if (connection != null) {
                    connectionSlot.invalidate(connection);
                }
                ctx.telemetry.recordError();
                ctx.telemetry.recordReconnect();
                consecutiveFailures++;
                if (maxRecoveryAttempts >= 0 && consecutiveFailures > maxRecoveryAttempts) {
                    addUiLog("[ERR] Producer aborted after " + (consecutiveFailures - 1)
                            + " reconnect attempt(s) (" + queueName + "): " + conciseReason(e));
                    break;
                }

                logThrottledReconnectWarning(ctx, queueName, e);
                long backoffMs = Math.min(2_000L, 250L * (1L << Math.min(consecutiveFailures - 1, 3)));
                if (!sleepDuringReconnect(ctx, backoffMs, workerActive)) {
                    break;
                }
            }
        }
    }

    private boolean awaitMeasurementGate(RunContext ctx, AtomicBoolean workerActive) {
        while (ctx.isActive() && workerActive.get() && !ctx.purging.get()) {
            if (ctx.measurementGateOpen.get()) {
                return true;
            }
            LockSupport.parkNanos(5_000_000L);
            if (Thread.interrupted()) {
                return false;
            }
        }
        return false;
    }

    private boolean awaitReply(
            RunContext ctx,
            AtomicBoolean workerActive,
            PendingRequest pending,
            long timeoutNanos
    ) {
        long deadlineNano = System.nanoTime() + timeoutNanos;
        while (ctx.isActive() && workerActive.get() && !ctx.purging.get()) {
            if (pending.isCompleted()) {
                return true;
            }
            long remainingNanos = deadlineNano - System.nanoTime();
            if (remainingNanos <= 0L) {
                return pending.isCompleted();
            }
            LockSupport.parkNanos(Math.min(remainingNanos, MAX_PARK_SLICE_NANOS));
            if (Thread.interrupted()) {
                return pending.isCompleted();
            }
        }
        return pending.isCompleted();
    }

    private boolean awaitScheduledSendSlot(
            RunContext ctx,
            AtomicBoolean workerActive,
            long targetNano
    ) {
        while (ctx.isActive() && workerActive.get() && !ctx.purging.get()) {
            long waitNanos = targetNano - System.nanoTime();
            if (waitNanos <= 0L) {
                return true;
            }
            if (waitNanos > SPIN_THRESHOLD_NANOS) {
                long parkNanos = Math.min(waitNanos - SPIN_THRESHOLD_NANOS, MAX_PARK_SLICE_NANOS);
                LockSupport.parkNanos(parkNanos);
                if (Thread.interrupted()) {
                    return false;
                }
            } else {
                Thread.onSpinWait();
            }
        }
        return false;
    }

    private void logThrottledReconnectWarning(RunContext ctx, String queueName, Exception e) {
        boolean enteredWindow = ctx.inReconnectWindow.compareAndSet(false, true);
        long now = System.currentTimeMillis();
        long prev = ctx.lastReconnectLogMs.get();
        if (enteredWindow || (now - prev >= RECONNECT_LOG_THROTTLE_MS && ctx.lastReconnectLogMs.compareAndSet(prev, now))) {
            ctx.lastReconnectLogMs.set(now);
            addUiLog("[WARN] Connection interrupted on " + queueName + " ("
                    + conciseReason(e) + "). Waiting for failover/reconnect...");
        }
    }

    private void logThrottledReplyTimeoutWarning(RunContext ctx, String replyQueueName) {
        long now = System.currentTimeMillis();
        long prev = ctx.lastReplyTimeoutLogMs.get();
        if (now - prev >= RECONNECT_LOG_THROTTLE_MS && ctx.lastReplyTimeoutLogMs.compareAndSet(prev, now)) {
            addUiLog("[WARN] Timed out awaiting reply on " + replyQueueName + "; verify responder availability.");
        }
    }

    private boolean sleepDuringReconnect(RunContext ctx, long totalMs, AtomicBoolean workerActive) {
        long remaining = totalMs;
        while (remaining > 0 && ctx.isActive() && workerActive.get() && !ctx.purging.get()) {
            long slice = Math.min(100L, remaining);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= slice;
        }
        return ctx.isActive() && workerActive.get() && !ctx.purging.get();
    }

    @Override
    public void onMessage(Message message, Session session) throws JMSException {
        RunContext ctx = this.activeRun;
        if (ctx != null) {
            handleInboundMessage(ctx, null, message, session, ctx.txEnabled);
        }
    }

    private void handleEmbeddedResponderMessage(
            RunContext ctx,
            BenchmarkListenerContainer container,
            Message message,
            Session session,
            boolean txEnabled
    ) throws JMSException {
        Destination replyTo = message.getJMSReplyTo();
        if (replyTo != null) {
            sendReplyWithCachedSender(ctx, container, message, session, replyTo, txEnabled);
        }
    }

    private void sendReplyWithCachedSender(
            RunContext ctx,
            BenchmarkListenerContainer nullableContainer,
            Message requestMessage,
            Session session,
            Destination replyTo,
            boolean txEnabled
    ) throws JMSException {
        // Finding 9: Reuse cached anonymous MessageProducer bound to this JMS Session
        CachedReplySender replySender = ctx.replySendersByThread.get();
        try {
            MessageProducer replyProducer = replySender.ensureProducer(
                    session, ctx.deliveryMode, ctx.replyPayloadBytes);
            BytesMessage replyMsg = replySender.replyMessage();
            replyMsg.setJMSCorrelationID(requestMessage.getJMSCorrelationID());
            replyProducer.send(replyTo, replyMsg);
            if (txEnabled) {
                session.commit();
                if (nullableContainer != null) {
                    nullableContainer.markTransactionCommittedByListener();
                }
            }
        } catch (JMSException ex) {
            replySender.closeQuietly();
            throw ex;
        }
    }

    private void handleInboundMessage(
            RunContext ctx,
            BenchmarkListenerContainer nullableContainer,
            Message message,
            Session session,
            boolean txEnabled
    ) throws JMSException {
        int messageBytes = extractMessageBytes(ctx, message);
        long latencyMicros = 0L;
        boolean recordedViaWallClock = false;

        if ("RESPONDER".equals(ctx.role)) {
            Destination replyTo = message.getJMSReplyTo();
            if (replyTo != null) {
                long t0 = System.nanoTime();
                sendReplyWithCachedSender(ctx, nullableContainer, message, session, replyTo, txEnabled);
                latencyMicros = Math.max(1L, (System.nanoTime() - t0) / 1_000L);
                if (!ctx.plan.countBased() || !ctx.warmupActive.get()) {
                    ctx.producedCount.incrementAndGet();
                }
                ctx.telemetry.recordProduced(ctx.replyPayloadBytes.length, 0L);
            }
        } else if ("REQUESTER".equals(ctx.role) || "ROUNDTRIP".equals(ctx.role)) {
            String corrId = message.getJMSCorrelationID();
            if (txEnabled) {
                session.commit();
                if (nullableContainer != null) {
                    nullableContainer.markTransactionCommittedByListener();
                }
            }
            long arrivalNano = System.nanoTime();
            if (corrId != null) {
                PendingRequest pending = ctx.inFlightRequests.remove(corrId);
                if (pending != null && pending.complete()) {
                    latencyMicros = Math.max(1L, (arrivalNano - pending.sendStartNano) / 1_000L);
                }
            }
        } else if ("RECEIVER".equals(ctx.role)) {
            if (txEnabled) {
                session.commit();
                if (nullableContainer != null) {
                    nullableContainer.markTransactionCommittedByListener();
                }
            }
            // Finding 6: Wall-clock JMSTimestamp transit in whole milliseconds without fabricated 1us precision
            long jmsTs = message.getJMSTimestamp();
            if (jmsTs > 0L) {
                long transitMs = System.currentTimeMillis() - jmsTs;
                ctx.telemetry.recordConsumedWallClockMillis(messageBytes, transitMs);
                recordedViaWallClock = true;
            }
        } else if (ctx.measureInJvmTransit) {
            if (txEnabled) {
                session.commit();
                if (nullableContainer != null) {
                    nullableContainer.markTransactionCommittedByListener();
                }
            }
            if (message.propertyExists(PROP_IN_JVM_NANO)
                    && ctx.runToken.equals(message.getStringProperty(PROP_IN_JVM_RUN))) {
                long sentNano = message.getLongProperty(PROP_IN_JVM_NANO);
                latencyMicros = Math.max(1L, (System.nanoTime() - sentNano) / 1_000L);
            }
        }

        if (!recordedViaWallClock) {
            ctx.telemetry.recordConsumed(messageBytes, latencyMicros);
        }

        long nowNano = System.nanoTime();
        ctx.lastConsumedNano.set(nowNano);
        boolean countThisMessage = !ctx.plan.countBased() || !ctx.warmupActive.get();
        long totalRecv = countThisMessage
                ? ctx.consumedCount.incrementAndGet()
                : ctx.consumedCount.get();
        if (ctx.inReconnectWindow.compareAndSet(true, false)) {
            addUiLog("[OK] Failover / reconnect complete! Consumer traffic resumed.");
        }

        if (ctx.plan.countBased()
                && countThisMessage
                && ctx.plan.targetMessageCount() > 0
                && !"SENDER".equals(ctx.role)
                && totalRecv >= ctx.plan.targetMessageCount()) {
            if ("RECEIVER".equals(ctx.role)
                    || "RESPONDER".equals(ctx.role)
                    || ctx.producedCount.get() >= ctx.plan.targetMessageCount()) {
                ctx.orchestrator.notifyTargetReached();
            }
        }
    }

    private int extractMessageBytes(RunContext ctx, Message message) {
        if (!ctx.xsdEnabled && !"RECEIVER".equals(ctx.role)
                && !"REQUESTER".equals(ctx.role) && !"ROUNDTRIP".equals(ctx.role)) {
            return ctx.payloadSize;
        }
        try {
            if (message instanceof BytesMessage bm) {
                return (int) Math.min(Integer.MAX_VALUE, bm.getBodyLength());
            }
            if (message instanceof TextMessage tm) {
                String text = tm.getText();
                return text != null ? text.length() : ctx.payloadSize;
            }
        } catch (Exception ignored) {
        }
        return ctx.payloadSize;
    }

    /**
     * Non-blocking stop signal (Finding 11): transitions lifecycle state atomically without
     * waiting on {@code scaleLock} or any monitor held by blocking JMS connection handshakes.
     */
    public void stop() {
        boolean transitioned = false;
        while (true) {
            EngineLifecycleState current = lifecycleState.get();
            if (current == EngineLifecycleState.IDLE || current == EngineLifecycleState.STOPPING) {
                break;
            }
            if (current == EngineLifecycleState.STARTING) {
                // Synchronous start validation is still running on caller thread; yield briefly
                Thread.yield();
                continue;
            }
            if (lifecycleState.compareAndSet(current, EngineLifecycleState.STOPPING)) {
                transitioned = true;
                break;
            }
        }

        RunContext ctx = this.activeRun;
        if (!transitioned && ctx == null) {
            return;
        }

        addUiLog("[STOP] Graceful shutdown initiated. Finishing active operations...");

        if (ctx != null) {
            ctx.cancelRequested.set(true);
            ctx.purging.set(false);
            ctx.inReconnectWindow.set(false);
            ctx.measurementGateOpen.set(true);
            ctx.orchestrator.requestStop();

            Thread runner = ctx.runnerThread;
            if (runner != null) {
                runner.interrupt();
            }

            if (ctx.abortDispatched.compareAndSet(false, true)) {
                Thread.ofVirtual()
                        .name("benchmark-abort-" + ctx.shortId)
                        .start(() -> abortBlockingConnectOperations(ctx));
            }
        }
    }

    private void abortBlockingConnectOperations(RunContext ctx) {
        for (ExecutorService exec : ctx.activeIoExecutors) {
            try {
                exec.shutdownNow();
            } catch (Exception ignored) {
            }
        }
        Connection probe = ctx.activeProbeConnection;
        if (probe != null) {
            try {
                probe.close();
            } catch (Exception ignored) {
            }
        }
    }

    public Map<String, Object> getStats() {
        EngineLifecycleState state = lifecycleState.get();
        RunContext ctx = this.activeRun;
        if (ctx == null) {
            ctx = this.latestRun;
        }

        boolean running = state == EngineLifecycleState.STARTING
                || state == EngineLifecycleState.PURGING
                || state == EngineLifecycleState.RUNNING;
        boolean purging = state == EngineLifecycleState.PURGING
                || (ctx != null && ctx.purging.get());
        boolean stopping = state == EngineLifecycleState.STOPPING;

        int totalPlannedDurationSec = ctx != null ? ctx.plan.totalPlannedDurationSec() : 0;
        int completedElapsedSec = ctx != null ? ctx.completedElapsedSec : 0;
        boolean countBased = ctx != null && ctx.plan.countBased();
        long targetMessageCount = ctx != null ? ctx.plan.targetMessageCount() : 0L;

        // Tick-synchronized remaining duration: freezes cleanly during PURGING and SCALING
        long remaining = 0L;
        if (running && !countBased && totalPlannedDurationSec > 0) {
            remaining = Math.max(0L, totalPlannedDurationSec - completedElapsedSec);
        }

        int phaseRemainingSec = 0;
        if (running && !purging && ctx != null && ctx.currentPhasePlannedSec > 0
                && ("WARMUP".equals(ctx.phase) || "MEASURING".equals(ctx.phase))) {
            int elapsedInPhase = Math.max(0, completedElapsedSec - ctx.phaseStartElapsedSec);
            phaseRemainingSec = Math.max(0, ctx.currentPhasePlannedSec - elapsedInPhase);
        }

        long purgeElapsedSec = (purging && ctx != null && ctx.purgeStartTimeMs > 0L)
                ? Math.max(0L, (System.currentTimeMillis() - ctx.purgeStartTimeMs) / 1_000L)
                : 0L;

        TelemetryTick tick = ctx != null ? ctx.latestTick : null;
        String effectivePhase = stopping
                ? "STOPPING"
                : (purging ? "PURGING" : (ctx != null ? ctx.phase : "IDLE"));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("lifecycleState", state.name());
        stats.put("running", running);
        stats.put("purging", purging);
        stats.put("stopping", stopping);
        stats.put("reconnecting", running && ctx != null && ctx.inReconnectWindow.get());
        stats.put("produced", ctx != null ? ctx.producedCount.get() : 0L);
        stats.put("consumed", ctx != null ? ctx.consumedCount.get() : 0L);
        stats.put("producedRate", ctx != null ? ctx.currentProducedRate : 0L);
        stats.put("consumedRate", ctx != null ? ctx.currentConsumedRate : 0L);
        stats.put("timeRemaining", remaining);
        stats.put("totalPlannedDurationSec", totalPlannedDurationSec);
        stats.put("elapsedSec", completedElapsedSec);
        stats.put("phaseRemainingSec", phaseRemainingSec);
        stats.put("countBased", countBased);
        stats.put("targetMessageCount", targetMessageCount);
        stats.put("purgedMessages", ctx != null ? ctx.purgedMessages.get() : 0L);
        stats.put("purgeElapsedSec", purgeElapsedSec);
        stats.put("logs", new ArrayList<>(uiLogs));

        stats.put("role", ctx != null ? ctx.role : "BOTH");
        stats.put("runMode", ctx != null ? ctx.plan.mode() : "SINGLE_RUN");
        stats.put("phase", effectivePhase);
        stats.put("sweepStepIndex", ctx != null ? ctx.stepIndex : 0);
        stats.put("sweepTotalSteps", ctx != null ? ctx.plan.threadSteps().size() : 0);
        stats.put("activeThreads", running && ctx != null ? ctx.activeThreads : 0);
        stats.put("activeProducerThreads", running && ctx != null ? ctx.activeProducerThreads : 0);
        stats.put("activeConsumerThreads", running && ctx != null ? ctx.activeConsumerThreads : 0);
        stats.put("activeResponderThreads", running && ctx != null ? ctx.activeResponderThreads : 0);
        stats.put("activeConnections", running && ctx != null ? ctx.activeConnections : 0);
        stats.put("activeProducerConnections", running && ctx != null ? ctx.activeProducerConnections : 0);
        stats.put("activeConsumerConnections", running && ctx != null ? ctx.activeConsumerConnections : 0);
        stats.put("activeResponderConnections", running && ctx != null ? ctx.activeResponderConnections : 0);
        stats.put("activeTotalConnections", running && ctx != null ? ctx.activeTotalConnections : 0);
        stats.put("configuredMaxConnections", ctx != null ? ctx.maxConnectionsCeiling : 0);
        stats.put("activeQueues", running && ctx != null ? ctx.activeQueues : 0);
        stats.put("p50Micros", tick != null ? tick.p50Micros() : 0.0);
        stats.put("p95Micros", tick != null ? tick.p95Micros() : 0.0);
        stats.put("p99Micros", tick != null ? tick.p99Micros() : 0.0);
        stats.put("p999Micros", tick != null ? tick.p999Micros() : 0.0);
        stats.put("clientCpuPct", tick != null ? tick.clientCpuPct() : 0.0);
        stats.put("effectiveSendMode", ctx != null ? ctx.effectiveSendMode : "SYNC_BROKER_ACK");
        stats.put("latencyMetric", ctx != null ? ctx.latencyMetric : "PRODUCER_SEND_US");
        stats.put("latencyUnit", ctx != null ? ctx.latencyUnit : "us");
        stats.put("pacingMode", ctx != null ? ctx.pacingMode : "CLOSED_LOOP");
        stats.put("targetRateMsgPerSec", ctx != null ? ctx.configuredTargetRate : 0L);
        stats.put("lastCompletedRunId", lastCompletedRunId);
        return stats;
    }

    @PreDestroy
    public void shutdownEngine() {
        RunContext ctx = this.activeRun;
        stop();
        Thread runner = ctx != null ? ctx.runnerThread : null;
        if (runner != null) {
            try {
                runner.join(5_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static String resolveLatencyMetric(String role, boolean measureInJvmTransit) {
        return switch (role) {
            case "RECEIVER" -> "JMS_TIMESTAMP_TRANSIT_WALLCLOCK_MS";
            case "REQUESTER", "ROUNDTRIP" -> "REQUEST_REPLY_RTT_US";
            case "RESPONDER" -> "RESPONDER_REPLY_SEND_US";
            case "BOTH" -> measureInJvmTransit ? "IN_JVM_TRANSIT_NANOTIME_US" : "PRODUCER_SEND_US";
            default -> "PRODUCER_SEND_US";
        };
    }

    static String resolveEffectiveSendMode(
            String role,
            String protocol,
            String effectiveUri,
            boolean persistent,
            boolean txEnabled
    ) {
        if ("RECEIVER".equals(role)) {
            return "N/A_CONSUMER_ONLY";
        }
        if (txEnabled) {
            return "SYNC_TX_COMMIT";
        }

        Map<String, String> params = extractLowercaseQueryParams(effectiveUri);
        if ("AMQP".equalsIgnoreCase(protocol)) {
            boolean forceSync = "true".equalsIgnoreCase(params.get("jms.forcesyncsend"))
                    || "true".equalsIgnoreCase(params.get("jms.alwayssyncsend"));
            boolean forceAsync = "true".equalsIgnoreCase(params.get("jms.forceasyncsend"))
                    || "true".equalsIgnoreCase(params.get("jms.sendasync"));
            if (forceSync) {
                return "SYNC_BROKER_ACK";
            }
            if (forceAsync) {
                return "ASYNC_SOCKET_BUFFER";
            }
            return persistent ? "SYNC_BROKER_ACK" : "ASYNC_SOCKET_BUFFER";
        }

        int confirmWin = parseQueryInt(params.get("confirmationwindowsize"), -1);
        if (persistent) {
            boolean blockDurable = !"false".equalsIgnoreCase(params.get("blockondurablesend"));
            if (blockDurable) {
                return "SYNC_BROKER_ACK";
            }
            return confirmWin > 0 ? "ASYNC_CONFIRMATION_WINDOW" : "ASYNC_SOCKET_BUFFER";
        } else {
            boolean blockNonDurable = "true".equalsIgnoreCase(params.get("blockonnondurablesend"));
            if (blockNonDurable) {
                return "SYNC_BROKER_ACK";
            }
            return confirmWin > 0 ? "ASYNC_CONFIRMATION_WINDOW" : "ASYNC_SOCKET_BUFFER";
        }
    }

    private static Map<String, String> extractLowercaseQueryParams(String uri) {
        Map<String, String> params = new LinkedHashMap<>();
        if (uri == null || uri.isBlank()) {
            return params;
        }
        int firstQ = uri.indexOf('?');
        if (firstQ < 0 || firstQ + 1 >= uri.length()) {
            return params;
        }
        String tail = uri.substring(firstQ + 1);
        for (String token : tail.split("[&;)?]+")) {
            int eq = token.indexOf('=');
            if (eq > 0 && eq + 1 <= token.length()) {
                String k = token.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String v = token.substring(eq + 1).trim();
                if (!k.isEmpty()) {
                    params.put(k, v);
                }
            }
        }
        return params;
    }

    private static int parseQueryInt(String val, int fallback) {
        if (val == null || val.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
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

    private String conciseReason(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) {
            return t.getClass().getSimpleName();
        }
        int newline = msg.indexOf('\n');
        String singleLine = (newline > 0 ? msg.substring(0, newline) : msg).trim();
        return singleLine.length() > 110 ? singleLine.substring(0, 107) + "..." : singleLine;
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

    private Integer parseNullableInt(String value, int min, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int parseOptionalInt(String value, int fallback, int min, int max) {
        if (value == null || value.isBlank()) {
            return Math.max(min, Math.min(max, fallback));
        }
        return parseInt(value, fallback, min, max);
    }
}
