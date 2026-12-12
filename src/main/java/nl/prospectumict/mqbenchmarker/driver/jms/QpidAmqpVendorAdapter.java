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

import jakarta.jms.ConnectionFactory;
import nl.prospectumict.mqbenchmarker.driver.BenchmarkDriver.DriverConfig;
import nl.prospectumict.mqbenchmarker.driver.DriverCapabilities;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.springframework.stereotype.Component;

import java.util.Set;

@Component
public class QpidAmqpVendorAdapter implements JmsVendorAdapter {

    private static final DriverCapabilities CAPABILITIES = new DriverCapabilities(
            "jms-qpid-amqp10",
            "AMQP 1.0 (Apache Qpid JMS)",
            Set.of("ARTEMIS", "REDHAT_AMQ", "AMQP_GENERIC", "ACTIVEMQ_CLASSIC", "SOLACE"),
            "AMQP",
            true, true, true, true, false
    );

    @Override
    public DriverCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public boolean supports(String brokerType, String protocol) {
        return "AMQP".equalsIgnoreCase(protocol);
    }

    @Override
    public ConnectionFactory createConnectionFactory(DriverConfig config) {
        return new JmsConnectionFactory(
                config.username(),
                config.password(),
                config.effectiveUri()
        );
    }
}
