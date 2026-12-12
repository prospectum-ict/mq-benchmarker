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

import nl.prospectumict.mqbenchmarker.driver.jms.JakartaJmsBenchmarkDriver;
import nl.prospectumict.mqbenchmarker.driver.jms.JmsVendorAdapter;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class BenchmarkDriverRegistry {

    private final List<BenchmarkDriver> drivers;

    public BenchmarkDriverRegistry(
            List<JmsVendorAdapter> jmsAdapters,
            List<BenchmarkDriver> nativeDrivers) {
        List<BenchmarkDriver> all = new ArrayList<>();
        for (JmsVendorAdapter adapter : jmsAdapters) {
            all.add(new JakartaJmsBenchmarkDriver(adapter));
        }
        all.addAll(nativeDrivers);
        this.drivers = List.copyOf(all);
    }

    public BenchmarkDriver resolve(String brokerType, String protocol) {
        String normBroker = (brokerType == null || brokerType.isBlank()) ? "ARTEMIS" : brokerType.trim();
        String normProto = (protocol == null || protocol.isBlank()) ? "CORE" : protocol.trim();

        return drivers.stream()
                .filter(d -> d.supports(normBroker, normProto))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No BenchmarkDriver registered for brokerType=" + normBroker
                                + ", protocol=" + normProto));
    }

    public List<DriverCapabilities> listCapabilities() {
        List<DriverCapabilities> result = new ArrayList<>(drivers.size());
        for (BenchmarkDriver driver : drivers) {
            result.add(driver.capabilities());
        }
        return List.copyOf(result);
    }
}
