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
package nl.prospectumict.mqbenchmarker.driver.jms;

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
import nl.prospectumict.mqbenchmarker.driver.BenchmarkDriver;
import nl.prospectumict.mqbenchmarker.driver.DriverAuthenticationException;
import nl.prospectumict.mqbenchmarker.driver.DriverCapabilities;
import nl.prospectumict.mqbenchmarker.driver.InboundDelivery;
import nl.prospectumict.mqbenchmarker.driver.OutboundMessageBuffer;
import nl.prospectumict.mqbenchmarker.driver.OutboundMessageBuffer.HeaderEntry;
import org.messaginghub.pooled.jms.JmsPoolConnectionFactory;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.jms.listener.SessionAwareMessageListener;
import org.springframework.util.backoff.FixedBackOff;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public final class JakartaJmsBenchmarkDriver implements BenchmarkDriver {

    private final JmsVendorAdapter vendorAdapter;

    public JakartaJmsBenchmarkDriver(JmsVendorAdapter vendorAdapter) {
        this.vendorAdapter = vendorAdapter;
    }

    @Override
    public DriverCapabilities capabilities() {
        return vendorAdapter.capabilities();
    }

    @Override
    public boolean supports(String brokerType, String protocol) {
        return vendorAdapter.supports(brokerType, protocol);
    }

    @Override
    public DriverRuntime openRuntime(DriverConfig config) throws Exception {
        ConnectionFactory rawFactory = vendorAdapter.createConnectionFactory(config);

        JmsPoolConnectionFactory producerPool = new JmsPoolConnectionFactory();
        producerPool.setConnectionFactory(rawFactory);
        producerPool.setMaxConnections(Math.max(1, config.initialMaxConnections()));
        producerPool.setMaxSessionsPerConnection(500);
        producerPool.setUseAnonymousProducers(true);

        return new JmsDriverRuntime(config, rawFactory, producerPool);
    }

    private static final class JmsDriverRuntime implements DriverRuntime {

        private final DriverConfig config;
        private final ConnectionFactory rawFactory;
        private final JmsPoolConnectionFactory producerPool;
        private final List<DefaultMessageListenerContainer> containers = new ArrayList<>();

        private JmsDriverRuntime(
                DriverConfig config,
                ConnectionFactory rawFactory,
                JmsPoolConnectionFactory producerPool) {
            this.config = config;
            this.rawFactory = rawFactory;
            this.producerPool = producerPool;
        }

        @Override
        public void verifyConnectivity() throws Exception {
            try (Connection testConn = producerPool.createConnection()) {
                testConn.start();
            } catch (JMSSecurityException secEx) {
                throw new DriverAuthenticationException(secEx.getMessage(), secEx);
            }
        }

        @Override
        public long purgeDestinations(Set<String> destinations, BooleanSupplier keepPurging) {
            int poolSize = Math.min(Math.max(1, destinations.size()), 32);
            ExecutorService purgeExec = Executors.newFixedThreadPool(poolSize);
            AtomicLong totalDrained = new AtomicLong(0);
            List<CompletableFuture<Void>> futures = new ArrayList<>();

            for (String qName : destinations) {
                futures.add(CompletableFuture.runAsync(() -> {
                    if (!keepPurging.getAsBoolean()) return;
                    try (Connection conn = producerPool.createConnection();
                         Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                        conn.start();
                        Queue queue = session.createQueue(qName);
                        try (MessageConsumer consumer = session.createConsumer(queue)) {
                            long drained = 0;
                            while (keepPurging.getAsBoolean() && consumer.receive(100) != null) {
                                drained++;
                            }
                            totalDrained.addAndGet(drained);
                        }
                    } catch (Exception ignored) {
                        // Queue may not exist yet or consumer access may be restricted during purge
                    }
                }, purgeExec));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            purgeExec.shutdown();
            return totalDrained.get();
        }

        @Override
        public void adjustMaxConnections(int maxConnections) {
            producerPool.setMaxConnections(Math.max(1, maxConnections));
        }

        @Override
        public synchronized void scaleConsumers(
                List<String> listenDestinations,
                int totalConsumerThreads,
                int maxConsumerConnections,
                InboundMessageHandler handler) {

            if (totalConsumerThreads <= 0 || listenDestinations.isEmpty()) {
                return;
            }

            int queues = listenDestinations.size();
            int desiredContainers = Math.max(1, Math.min(totalConsumerThreads,
                    Math.max(queues, maxConsumerConnections)));

            while (containers.size() < desiredContainers) {
                int idx = containers.size();
                String queueName = listenDestinations.get(idx % queues);

                DefaultMessageListenerContainer dmlc = new DefaultMessageListenerContainer();
                dmlc.setConnectionFactory(Objects.requireNonNull(rawFactory));
                dmlc.setDestinationName(Objects.requireNonNull(queueName));
                dmlc.setCacheLevel(DefaultMessageListenerContainer.CACHE_CONSUMER);
                dmlc.setSessionTransacted(config.transacted());
                if (!config.transacted()) {
                    dmlc.setSessionAcknowledgeMode(Session.AUTO_ACKNOWLEDGE);
                }
                dmlc.setConcurrentConsumers(1);
                dmlc.setMaxConcurrentConsumers(1);
                dmlc.setReceiveTimeout(1_000L);
                dmlc.setBackOff(new FixedBackOff(1_000L, FixedBackOff.UNLIMITED_ATTEMPTS));
                dmlc.setMessageListener((SessionAwareMessageListener<Message>) (msg, session) ->
                        deliverToHandler(msg, session, handler));
                dmlc.initialize();
                dmlc.start();
                containers.add(dmlc);
            }

            int activeCount = Math.min(desiredContainers, containers.size());
            int base = totalConsumerThreads / activeCount;
            int rem = totalConsumerThreads % activeCount;

            for (int i = 0; i < activeCount; i++) {
                int target = Math.max(1, base + (i < rem ? 1 : 0));
                DefaultMessageListenerContainer c = containers.get(i);
                if (target > c.getMaxConcurrentConsumers()) {
                    c.setMaxConcurrentConsumers(target);
                    c.setConcurrentConsumers(target);
                } else {
                    c.setConcurrentConsumers(target);
                    c.setMaxConcurrentConsumers(target);
                }
            }
        }

        private void deliverToHandler(Message message, Session session, InboundMessageHandler handler)
                throws JMSException {
            try {
                handler.onDelivery(new JmsInboundDelivery(message, session));
            } catch (JMSException jmsEx) {
                throw jmsEx;
            } catch (Exception ex) {
                JMSException wrapped = new JMSException(ex.getMessage());
                wrapped.setLinkedException(ex);
                throw wrapped;
            }
        }

        @Override
        public ProducerWorkerSession openProducerSession(
                String destinationName, String replyToDestinationName) throws Exception {
            try {
                return new JmsProducerWorkerSession(producerPool, config, destinationName, replyToDestinationName);
            } catch (JMSSecurityException secEx) {
                throw new DriverAuthenticationException(secEx.getMessage(), secEx);
            }
        }

        @Override
        public synchronized void close() {
            for (DefaultMessageListenerContainer c : containers) {
                try {
                    c.stop();
                    c.shutdown();
                } catch (Exception ignored) {
                }
            }
            containers.clear();

            try {
                producerPool.stop();
            } catch (Exception ignored) {
            }

            if (rawFactory instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static final class JmsProducerWorkerSession implements ProducerWorkerSession {

        private final Connection connection;
        private final Session session;
        private final MessageProducer producer;
        private final Queue replyQueue;
        private final boolean transacted;
        private final TextMessage reusableTextMsg;
        private final BytesMessage reusableBytesMsg;
        private boolean hadHeadersLastSend = false;

        private JmsProducerWorkerSession(
                JmsPoolConnectionFactory pool,
                DriverConfig config,
                String destinationName,
                String replyToName) throws JMSException {

            int ackMode = config.transacted() ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE;
            this.transacted = config.transacted();
            this.connection = pool.createConnection();
            boolean ok = false;
            try {
                this.session = connection.createSession(transacted, ackMode);
                Queue dest = session.createQueue(destinationName);
                this.replyQueue = (replyToName != null && !replyToName.isBlank())
                        ? session.createQueue(replyToName)
                        : null;
                this.producer = session.createProducer(dest);
                this.producer.setDeliveryMode(
                        config.persistent() ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT);

                this.reusableTextMsg = config.staticTextPayload() != null
                        ? session.createTextMessage(config.staticTextPayload())
                        : session.createTextMessage();
                this.reusableBytesMsg = session.createBytesMessage();

                if (this.replyQueue != null) {
                    this.reusableTextMsg.setJMSReplyTo(this.replyQueue);
                    this.reusableBytesMsg.setJMSReplyTo(this.replyQueue);
                }
                ok = true;
            } finally {
                if (!ok) {
                    try {
                        connection.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        @Override
        public void send(OutboundMessageBuffer buffer) throws Exception {
            Message outbound;
            if (buffer.isBinaryPayload()) {
                reusableBytesMsg.clearBody();
                reusableBytesMsg.writeBytes(buffer.binaryOrUtf8Bytes());
                outbound = reusableBytesMsg;
            } else {
                if (buffer.textPayload() != null) {
                    reusableTextMsg.setText(buffer.textPayload());
                }
                outbound = reusableTextMsg;
            }

            if (buffer.hasHeaders() || hadHeadersLastSend) {
                outbound.clearProperties();
                for (HeaderEntry h : buffer.headers()) {
                    outbound.setStringProperty(h.name(), h.value());
                }
                hadHeadersLastSend = buffer.hasHeaders();
            }

            if (replyQueue != null) {
                outbound.setJMSReplyTo(replyQueue);
            }
            if (buffer.correlationId() != null) {
                outbound.setJMSCorrelationID(buffer.correlationId());
            }

            try {
                producer.send(outbound);
                if (transacted) {
                    session.commit();
                }
            } catch (JMSSecurityException secEx) {
                throw new DriverAuthenticationException(secEx.getMessage(), secEx);
            } catch (JMSException sendEx) {
                if (transacted) {
                    try {
                        session.rollback();
                    } catch (Exception ignored) {
                    }
                }
                throw sendEx;
            }
        }

        @Override
        public void close() {
            try {
                producer.close();
            } catch (Exception ignored) {
            }
            try {
                session.close();
            } catch (Exception ignored) {
            }
            try {
                connection.close();
            } catch (Exception ignored) {
            }
        }
    }

    private record JmsInboundDelivery(Message message, Session session) implements InboundDelivery {

        @Override
        public int payloadByteLength() {
            try {
                if (message instanceof BytesMessage bm) {
                    return (int) Math.min(Integer.MAX_VALUE, bm.getBodyLength());
                }
                if (message instanceof TextMessage tm) {
                    String text = tm.getText();
                    return text != null ? text.length() : 0;
                }
            } catch (Exception ignored) {
            }
            return 0;
        }

        @Override
        public String correlationId() {
            try {
                return message.getJMSCorrelationID();
            } catch (JMSException e) {
                return null;
            }
        }

        @Override
        public boolean hasReplyDestination() {
            try {
                return message.getJMSReplyTo() != null;
            } catch (JMSException e) {
                return false;
            }
        }

        @Override
        public long publishTimestampMs() {
            try {
                return message.getJMSTimestamp();
            } catch (JMSException e) {
                return 0L;
            }
        }

        @Override
        public void sendReply(String replyText, String correlationId) throws JMSException {
            Destination replyTo = message.getJMSReplyTo();
            if (replyTo == null) {
                return;
            }
            try (MessageProducer replyProducer = session.createProducer(null)) {
                TextMessage replyMsg = session.createTextMessage(replyText);
                if (correlationId != null) {
                    replyMsg.setJMSCorrelationID(correlationId);
                }
                replyProducer.send(replyTo, replyMsg);
            }
        }
    }
}
