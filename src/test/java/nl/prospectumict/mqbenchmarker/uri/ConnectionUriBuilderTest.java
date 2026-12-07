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
package nl.prospectumict.mqbenchmarker.uri;

import nl.prospectumict.mqbenchmarker.uri.ConnectionUriBuilder.BuildResult;
import nl.prospectumict.mqbenchmarker.uri.ConnectionUriConfig.SendMode;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionUriBuilderTest {

    @Test
    void buildsCleanDefaultSingleNodeCoreAndAmqpUris() {
        BuildResult core = ConnectionUriBuilder.build(
                ConnectionUriConfig.basic("CORE", "tcp://localhost:61616")
        );
        assertEquals("tcp://localhost:61616", core.effectiveUri());
        assertFalse(core.haActive());
        try (ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(core.effectiveUri())) {
            assertNotNull(cf);
        }

        BuildResult amqp = ConnectionUriBuilder.build(
                ConnectionUriConfig.basic("AMQP", "tcp://localhost:16161")
        );
        assertEquals("amqp://localhost:16161?jms.closeTimeout=5000", amqp.effectiveUri());
        JmsConnectionFactory qpidCf = new JmsConnectionFactory(amqp.effectiveUri());
        assertNotNull(qpidCf);
    }

    @Test
    void appliesAllTwelveProductionGuidanceCoreParametersVerifiedByArtemisDriver() {
        ConnectionUriConfig cfg = new ConnectionUriConfig(
                "CORE",
                "tcp://artemis-1.local:61616",
                "artemis-2.local:61616",
                true,
                -1,
                5,
                1000,
                2.0,
                30000,
                15000L,
                60000L,
                1048576,
                false,
                false,
                SendMode.FORCE_ASYNC,
                true,
                0,
                1048576,
                null,
                true,
                null,
                "compressLargeMessages=true"
        );

        BuildResult built = ConnectionUriBuilder.build(cfg);
        assertTrue(built.haActive());
        assertTrue(built.warnings().isEmpty(), "60000 >= 2x 15000 must not emit TTL warnings");
        assertEquals(List.of("tcp://artemis-1.local:61616", "tcp://artemis-2.local:61616"), built.endpoints());

        try (ActiveMQConnectionFactory cf = new ActiveMQConnectionFactory(built.effectiveUri())) {
            assertTrue(cf.isHA());
            assertEquals(-1, cf.getReconnectAttempts());
            assertEquals(5, cf.getInitialConnectAttempts());
            assertEquals(1000L, cf.getRetryInterval());
            assertEquals(2.0, cf.getRetryIntervalMultiplier(), 0.001);
            assertEquals(30000L, cf.getMaxRetryInterval());
            assertEquals(15000L, cf.getClientFailureCheckPeriod());
            assertEquals(60000L, cf.getConnectionTTL());
            assertEquals(1048576, cf.getConfirmationWindowSize());
            assertFalse(cf.isUseTopologyForLoadBalancing());
            assertEquals(0, cf.getConsumerWindowSize());
            assertEquals(1048576, cf.getProducerWindowSize());
            assertFalse(cf.isBlockOnDurableSend());
            assertFalse(cf.isBlockOnAcknowledge());
        }
    }

    @Test
    void buildsMultiNodeAmqpFailoverWithBackoffMultiplierAndNestedTransportOptions() {
        ConnectionUriConfig cfg = new ConnectionUriConfig(
                "AMQP",
                "ssl://broker-a.local:5671",
                "ssl://broker-b.local:5671",
                true,
                15,
                5,
                1000,
                2.0,
                30000,
                null,
                null,
                null,
                null,
                true,
                SendMode.FORCE_ASYNC,
                true,
                null,
                null,
                250,
                true,
                false,
                "amqp.idleTimeout=30000"
        );

        BuildResult built = ConnectionUriBuilder.build(cfg);
        assertTrue(built.haActive());
        assertTrue(built.tlsActive());
        assertTrue(built.effectiveUri().contains("failover.maxReconnectAttempts=15"));
        assertTrue(built.effectiveUri().contains("failover.startupMaxReconnectAttempts=5"));
        assertTrue(built.effectiveUri().contains("failover.useReconnectBackOff=true"));
        assertTrue(built.effectiveUri().contains("failover.reconnectBackOffMultiplier=2.0"));
        assertTrue(built.effectiveUri().contains("failover.maxReconnectDelay=30000"));
        assertTrue(built.effectiveUri().contains("failover.nested.transport.verifyHost=false"));

        JmsConnectionFactory qpidCf = new JmsConnectionFactory(built.effectiveUri());
        assertTrue(qpidCf.isForceAsyncSend());
        assertTrue(qpidCf.isForceAsyncAcks());
    }

    @Test
    void warnsWhenConnectionTtlIsLessThanTwiceClientFailureCheckPeriod() {
        ConnectionUriConfig badTtl = new ConnectionUriConfig(
                "CORE", "tcp://localhost:61616", "", false,
                null, null, null, null, null,
                25000L, 40000L, 1048576,
                null, null, SendMode.DEFAULT, null,
                null, null, null, null, null, ""
        );
        BuildResult built = ConnectionUriBuilder.build(badTtl);
        assertEquals(2, built.warnings().size());
        assertTrue(built.warnings().get(0).contains("at least 2x clientFailureCheckPeriod"));
        assertTrue(built.warnings().get(1).contains("confirmationWindowSize"));
    }
}
