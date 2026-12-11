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
package nl.prospectumict.mqbenchmarker.driver;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

public interface BenchmarkDriver {

    DriverCapabilities capabilities();

    boolean supports(String brokerType, String protocol);

    DriverRuntime openRuntime(DriverConfig config) throws Exception;

    record DriverConfig(
            String brokerType,
            String protocol,
            String effectiveUri,
            String maskedUri,
            String username,
            String password,
            String channel,
            int initialMaxConnections,
            boolean persistent,
            boolean transacted,
            boolean staticBinaryPayload,
            String staticTextPayload,
            Map<String, String> rawConfig
    ) {}

    @FunctionalInterface
    interface InboundMessageHandler {
        void onDelivery(InboundDelivery delivery) throws Exception;
    }

    /**
     * Lifecycle scoped to a single benchmark or Thread Sweep execution.
     */
    interface DriverRuntime extends AutoCloseable {

        void verifyConnectivity() throws Exception;

        long purgeDestinations(Set<String> destinations, BooleanSupplier keepPurging) throws Exception;

        void adjustMaxConnections(int maxConnections);

        void scaleConsumers(
                List<String> listenDestinations,
                int totalConsumerThreads,
                int maxConsumerConnections,
                InboundMessageHandler handler
        );

        ProducerWorkerSession openProducerSession(
                String destinationName,
                String replyToDestinationName
        ) throws Exception;

        @Override
        void close();
    }

    /**
     * Lifecycle scoped to a single producer worker thread (holds session/channel and reusable message state).
     */
    interface ProducerWorkerSession extends AutoCloseable {

        /**
         * Sends the current payload and headers from the buffer, committing immediately when transacted is enabled.
         */
        void send(OutboundMessageBuffer buffer) throws Exception;

        @Override
        void close();
    }
}
