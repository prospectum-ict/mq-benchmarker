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

import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.DriverStatusView;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverPluginController;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverPluginManager;
import nl.prospectumict.mqbenchmarker.reports.RunReport.RunHighlights;
import nl.prospectumict.mqbenchmarker.reports.RunReport.SweepStepSummary;
import nl.prospectumict.mqbenchmarker.reports.RunTelemetryCollector;
import nl.prospectumict.mqbenchmarker.security.BrokerHostGuard;
import nl.prospectumict.mqbenchmarker.security.LoginRateLimiter;
import nl.prospectumict.mqbenchmarker.security.SecurityAuditLogger;
import nl.prospectumict.mqbenchmarker.sweep.SweepOrchestrator;
import nl.prospectumict.mqbenchmarker.testsets.TestSetController;
import nl.prospectumict.mqbenchmarker.testsets.TestSetRepository;
import nl.prospectumict.mqbenchmarker.testsets.TestSetRepository.TestSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetrySweepAndControllersTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void receiverWallClockMillisAvoidsSubMillisecondFabricationAndTracksClockSkew() {
        RunTelemetryCollector collector = new RunTelemetryCollector("RECEIVER");
        collector.beginStepMeasurement();

        // Same-millisecond arrival (0 ms) must stay 0, never fabricated as 1 microsecond
        collector.recordConsumedWallClockMillis(1024, 0L);
        // Negative NTP clock-skew arrival (-4 ms) must be counted and recorded at 0
        collector.recordConsumedWallClockMillis(1024, -4L);

        collector.harvestTick(1, "MEASURING", 1, 1, 1);
        SweepStepSummary zeroSummary = collector.summarizeStep(0, 1, 1);
        assertThat(zeroSummary.p50Micros()).isEqualTo(0.0);
        assertThat(collector.getClockSkewSampleCount()).isEqualTo(1L);

        // Positive 12 ms transit is quantized to whole milliseconds (12_000 us)
        collector.beginStepMeasurement();
        collector.recordConsumedWallClockMillis(1024, 12L);
        collector.harvestTick(2, "MEASURING", 1, 1, 1);
        SweepStepSummary twelveMsSummary = collector.summarizeStep(0, 1, 1);
        assertThat(twelveMsSummary.p99Micros()).isBetween(11_900.0, 12_100.0);
    }

    @Test
    void openLoopExpectedIntervalCorrectsCoordinatedOmissionTailLatency() {
        RunTelemetryCollector closedLoop = new RunTelemetryCollector("SENDER");
        closedLoop.beginStepMeasurement();
        for (int i = 0; i < 100; i++) {
            closedLoop.recordProduced(1024, 500L); // 0.5 ms normal sends
        }
        closedLoop.recordProduced(1024, 50_000L);  // Single 50 ms broker pause
        closedLoop.harvestTick(1, "MEASURING", 1, 1, 1);
        SweepStepSummary closedSummary = closedLoop.summarizeStep(0, 1, 1);

        RunTelemetryCollector openLoop = new RunTelemetryCollector("SENDER");
        openLoop.setExpectedIntervalMicros(1_000L); // 1,000 msg/s schedule (1 ms slot)
        openLoop.beginStepMeasurement();
        for (int i = 0; i < 100; i++) {
            openLoop.recordProduced(1024, 500L);
        }
        openLoop.recordProduced(1024, 50_000L); // Stalls ~49 scheduled slots
        openLoop.harvestTick(1, "MEASURING", 1, 1, 1);
        SweepStepSummary openSummary = openLoop.summarizeStep(0, 1, 1);

        // Closed-loop hides the pause at p95 (~0.5 ms), whereas open-loop exposes the multi-ms stall
        assertThat(closedSummary.p95Micros()).isLessThan(1_000.0);
        assertThat(openSummary.p95Micros()).isGreaterThan(20_000.0);
    }

    @Test
    void kneeDetectionComparesAgainstBestStepSoFarAndPopulatesP95AndP99() {
        List<SweepStepSummary> postDipRecovery = List.of(
                step(0, 1, 10_000.0, 400.0, 700.0, 900.0),
                step(1, 5, 22_000.0, 500.0, 850.0, 1_100.0), // True optimal (22k msg/s)
                step(2, 10, 15_000.0, 600.0, 950.0, 1_250.0), // Transient throughput dip
                step(3, 20, 17_500.0, 650.0, 980.0, 1_300.0)  // +16.6% vs Step 3, but worse than Step 2!
        );

        RunHighlights highlights = SweepOrchestrator.computeHighlights(postDipRecovery);
        assertThat(highlights.optimalThreads()).isEqualTo(5);
        assertThat(highlights.peakMsgPerSec()).isEqualTo(22_000.0);
        assertThat(highlights.p95AtOptimalMicros()).isEqualTo(850.0);
        assertThat(highlights.p99AtOptimalMicros()).isEqualTo(1_100.0);
        assertThat(highlights.saturationDetected()).isFalse();

        List<SweepStepSummary> saturatedSweep = List.of(
                step(0, 1, 10_000.0, 400.0, 600.0, 800.0),
                step(1, 5, 25_000.0, 500.0, 800.0, 1_000.0),
                step(2, 10, 25_500.0, 900.0, 1_500.0, 1_900.0) // +2% gain, +90% p99 jump -> knee!
        );
        RunHighlights satHighlights = SweepOrchestrator.computeHighlights(saturatedSweep);
        assertThat(satHighlights.optimalThreads()).isEqualTo(5);
        assertThat(satHighlights.saturationDetected()).isTrue();
    }

    @Test
    void effectiveSendModeAndLatencyMetricReflectProtocolAndUriSemantics() {
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "SENDER", "CORE", "tcp://broker:61616", true, false))
                .isEqualTo("SYNC_BROKER_ACK");
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "SENDER", "CORE", "tcp://broker:61616?confirmationWindowSize=1048576&blockOnDurableSend=false", true, false))
                .isEqualTo("ASYNC_CONFIRMATION_WINDOW");
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "SENDER", "CORE", "tcp://broker:61616", false, false))
                .isEqualTo("ASYNC_SOCKET_BUFFER");
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "SENDER", "AMQP", "amqp://broker:5672", true, false))
                .isEqualTo("SYNC_BROKER_ACK");
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "SENDER", "AMQP", "amqp://broker:5672?jms.forceAsyncSend=true", true, false))
                .isEqualTo("ASYNC_SOCKET_BUFFER");
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "BOTH", "AMQP", "amqp://broker:5672", false, true))
                .isEqualTo("SYNC_TX_COMMIT");
        assertThat(BenchmarkEngine.resolveEffectiveSendMode(
                "RECEIVER", "CORE", "tcp://broker:61616", true, false))
                .isEqualTo("N/A_CONSUMER_ONLY");

        assertThat(BenchmarkEngine.resolveLatencyMetric("RECEIVER", false))
                .isEqualTo("JMS_TIMESTAMP_TRANSIT_WALLCLOCK_MS");
        assertThat(BenchmarkEngine.resolveLatencyMetric("REQUESTER", false))
                .isEqualTo("REQUEST_REPLY_RTT_US");
        assertThat(BenchmarkEngine.resolveLatencyMetric("BOTH", true))
                .isEqualTo("IN_JVM_TRANSIT_NANOTIME_US");
    }

    @Test
    void driverPluginCatalogContainsOnlyBuiltInsAndLocksMutationsWith409(@TempDir Path tempDir) {
        DriverPluginManager manager = new DriverPluginManager(
                mapper, tempDir.toString(), "https://repo1.maven.org/maven2", false, true, false);
        manager.initialize();

        assertThat(manager.isDriversLocked()).isTrue();
        assertThat(manager.isSetupCompleted()).isTrue();
        assertThat(manager.getActivePluginDrivers()).isEmpty();
        List<DriverStatusView> statuses = manager.listDriverStatuses();
        assertThat(statuses).hasSize(2);
        for (DriverStatusView view : statuses) {
            assertThat(view.builtIn()).isTrue();
            assertThat(view.enabled()).isTrue();
            assertThat(manager.isDriverEnabled(view.id())).isTrue();
        }

        BenchmarkEngine engine = new BenchmarkEngine();
        DriverPluginController controller = new DriverPluginController(manager, engine);

        assertThat(controller.installFromMaven("jms-artemis-core", () -> "admin").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(controller.toggleEnabled("jms-artemis-core", Map.of("enabled", false)).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(controller.completeSetupWizard(Map.of("enabledBuiltInIds", List.of("jms-artemis-core"))).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(controller.uninstallDriver("jms-artemis-core").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void testSetImportDefaultsPurgeToFalseAndLocksOnCorruptFile(@TempDir Path tempDir) throws Exception {
        TestSetRepository repo = new TestSetRepository(mapper, tempDir.toString());
        TestSetController controller = new TestSetController(repo);

        int count = repo.importPayload(List.of(Map.of(
                "name", "Imported Without Purge Flag",
                "mode", "time",
                "durationSec", 15
        )));
        assertThat(count).isEqualTo(1);
        TestSet imported = repo.findAll().stream()
                .filter(ts -> "Imported Without Purge Flag".equals(ts.name()))
                .findFirst()
                .orElseThrow();
        assertThat(imported.purgeQueues()).isFalse();

        // Corrupt test-sets.json on disk and verify 409 Conflict without data overwrite
        Path file = tempDir.resolve("test-sets.json");
        String corruptJson = "{ \"testSets\": [ broken ";
        Files.writeString(file, corruptJson, StandardCharsets.UTF_8);

        ResponseEntity<Object> res = controller.saveTestSet(Map.of("name", "Should Not Overwrite"));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(corruptJson);
    }

    @Test
    void benchmarkAndSettingsControllersReturnProper400And409Statuses(@TempDir Path tempDir) throws Exception {
        LoginRateLimiter limiter = new LoginRateLimiter(5, 60);
        SecurityAuditLogger audit = new SecurityAuditLogger(true, limiter);
        BrokerHostGuard guard = new BrokerHostGuard();
        SecretCryptoService crypto = new SecretCryptoService(tempDir.toString(), "ctrl-test-master-key");
        ConfigStorageService storage = new ConfigStorageService(mapper, crypto, tempDir.toString());
        BenchmarkEngine engine = new BenchmarkEngine(null, guard);

        BenchmarkController benchCtrl = new BenchmarkController(engine, storage, guard, audit);
        SettingsController settingsCtrl = new SettingsController(storage, guard, audit);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/benchmark/start");

        // Finding 23: Blocked Azure WireServer metadata target -> 400
        ResponseEntity<Object> ssrfRes = benchCtrl.start(Map.of(
                "config", Map.of("brokerUrl", "tcp://168.63.129.16:80", "protocol", "CORE")
        ), req);
        assertThat(ssrfRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Finding 4: Unbound authProfileId on ad-hoc URL -> 400
        ResponseEntity<Object> unboundAuthRes = benchCtrl.start(Map.of(
                "config", Map.of(
                        "authProfileId", "auth-local-default",
                        "brokerUrl", "tcp://127.0.0.1:61616",
                        "protocol", "CORE")
        ), req);
        assertThat(unboundAuthRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Finding 14: Invalid XSD envelope -> 400
        ResponseEntity<Object> badXsdRes = benchCtrl.start(Map.of(
                "config", Map.of(
                        "brokerUrl", "tcp://127.0.0.1:61616",
                        "protocol", "CORE",
                        "xmlEnvelopeEnabled", "true"),
                "xmlEnvelopeConfig", Map.of(
                        "enabled", true,
                        "xsdContent", "<not-a-valid-xsd>")
        ), req);
        assertThat(badXsdRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Finding 3: Corrupt benchmarker-config.json -> 409 on both Settings and Benchmark start
        Files.writeString(tempDir.resolve("benchmarker-config.json"), "{ broken", StandardCharsets.UTF_8);

        ResponseEntity<Object> corruptSave = settingsCtrl.saveAuthProfile(
                Map.of("name", "A", "username", "u"), req);
        assertThat(corruptSave.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<Object> corruptStart = benchCtrl.start(Map.of(
                "config", Map.of("brokerProfileId", "brk-local-core")
        ), req);
        assertThat(corruptStart.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    private static SweepStepSummary step(
            int idx, int threads, double rate, double p50, double p95, double p99) {
        return new SweepStepSummary(
                idx, threads, Math.min(threads, 100), 10,
                rate, rate, rate, 10.0,
                p50, p95, p99, p99 * 1.2, p99 * 1.5,
                0L, 0L, 25.0, false);
    }
}
