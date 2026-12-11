package nl.prospectumict.mqbenchmarker.security;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BrokerHostGuardTest {

    @Test
    void allowsStandardLocalDockerAndKubernetesBrokerUrisZeroConfig() {
        BrokerHostGuard guard = new BrokerHostGuard();

        assertDoesNotThrow(() -> guard.validateEffectiveUri("tcp://localhost:61616"));
        assertDoesNotThrow(() -> guard.validateEffectiveUri("tcp://artemis_broker_1:61616?tcpNoDelay=true"));
        assertDoesNotThrow(() -> guard.validateEffectiveUri("ssl://artemis.messaging.svc.cluster.local:61617"));
        assertDoesNotThrow(() -> guard.validateEffectiveUri("(tcp://broker1.lan:61616,ssl://broker2.lan:61617)?ha=true"));
        assertDoesNotThrow(() -> guard.validateEffectiveUri("failover:(amqp://10.20.30.40:5672,amqps://10.20.30.41:5671)"));
    }

    @Test
    void blocksNonBrokerSchemesCompositeSmugglingAndCloudMetadataSsrf() {
        BrokerHostGuard.HostResolver simulatedDns = host -> {
            if ("rebind-imds.attacker.tld".equals(host)) {
                return new InetAddress[]{InetAddress.getByName("169.254.169.254")};
            }
            if (host.matches("^[0-9a-fA-FxX.:]+$")) {
                return InetAddress.getAllByName(host);
            }
            throw new UnknownHostException(host);
        };
        BrokerHostGuard guard = new BrokerHostGuard(simulatedDns);

        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("vm://0"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("http://internal-api:8080"));
        assertThrows(SecurityException.class, () ->
                guard.validateEffectiveUri("(tcp://localhost:61616,http://169.254.169.254:80)?ha=true"));
        assertThrows(SecurityException.class, () ->
                guard.validateEffectiveUri("tcp://localhost@169.254.169.254:80"));

        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://169.254.169.254:80"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://169.254.169.254.:80"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://2852039166:80"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://0xa9fea9fe:80"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://[::ffff:169.254.169.254]:80"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://0.0.0.0:61616"));
        assertThrows(SecurityException.class, () -> guard.validateEffectiveUri("tcp://rebind-imds.attacker.tld:80"));
    }
}
