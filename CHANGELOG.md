# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.7.3] - 2026-12-21

### Added
- **Self-Contained `ROUNDTRIP` Role & Closed-Loop `REQUESTER` Rendezvous:**
  - Added a self-contained `ROUNDTRIP` engine workload role (`role=ROUNDTRIP`) that runs closed-loop requesters alongside an embedded session-cached responder pool across separate request and reply queue patterns within a single container, reporting completed round-trips/sec and microsecond `REQUEST_REPLY_RTT_US` latency.
  - Added `activeProducerConnections`, `activeConsumerConnections`, `activeResponderConnections`, and `activeTotalConnections` telemetry fields to `/api/benchmark/stats`, plus optional `payloadFormat` (`BYTES` / `TEXT`), `replyPayloadSize`, `requestTimeoutMs`, and `totalConsumerThreads` configuration parameters.
  - Added `MeasurementAccuracyIntegrationTest` verifying wire-level `BytesMessage` byte parity, closed-loop `ROUNDTRIP` in-flight bounds, transactional `RESPONDER` delivery semantics, and broker-side consumer TCP connection caps across sharded queues.

### Changed
- **Exact Binary `BytesMessage` Default Payload Parity (CORE vs. AMQP 1.0):**
  - Default raw payloads (when no XSD envelope is active) now send pre-filled binary `BytesMessage` payloads of exact `payloadSize` bytes instead of `TextMessage` strings. Because Artemis CORE serializes `TextMessage` bodies internally as UTF-16 (`2 bytes/char`) while AMQP 1.0 encodes UTF-8 (`1 byte/char`), `BytesMessage` ensures identical wire and journal byte volumes across protocols (`payloadFormat=TEXT` remains available as an explicit opt-in with an `[INFO]` notice on CORE).
- **Synchronous Per-Worker `REQUESTER` Pacing:**
  - Re-engineered `REQUESTER` from unbounded fire-and-forget dispatch to a synchronous per-worker reply rendezvous (`PendingRequest` with configurable `requestTimeoutMs`, default `5000 ms`), keeping in-flight requests strictly bounded to active requester workers and eliminating cross-step correlation backlog bleed.
- **Spring Boot `4.2.1` Patch Baseline:**
  - Upgraded `spring-boot-starter-parent` from `4.2.0` to `4.2.1` (Spring Security `7.2.1`, Embedded Tomcat `11.0.30`, Jackson `3.1.9`, Apache Artemis `2.57.0`).

### Fixed
- **Strict Consumer `Max Conn Cap` Multiplexing Across Sharded Queues:**
  - Added `SharedConsumerConnectionSlot` and `StripedConsumerConnectionFactory` so multi-queue consumer and embedded responder pools strictly honor `maxConnections` via session multiplexing when `queues > maxConnections`, matching producer-side connection caps without holding monitor locks during blocking TCP handshakes.
- **Honest `RESPONDER` Persistence, Sizing & Single-Commit Transaction Timing:**
  - `CachedReplySender` now honors configured `persistent` (`DeliveryMode`) and `replyPayloadSize` (`BytesMessage`) settings instead of sending hardcoded 8-byte `NON_PERSISTENT` `"REPLY_OK"` text messages, records outbound reply throughput in `RunTelemetryCollector`, and avoids duplicate post-listener `session.commit()` round-trips under `txEnabled=true` (`BenchmarkListenerContainer`).
- **Drift-Free Monotonic Open-Loop Pacing, Phase Tick Grid & Count-Based Drain:**
  - Anchored Open-Loop producer pacing slots and `SweepOrchestrator` 1-second warmup/measurement ticks to monotonic phase start timestamps to eliminate cumulative sub-interval jitter drift while preserving HdrHistogram Coordinated Omission slot skipping after stalls.
  - Gated count-based (`messages`) producers until `MEASURING` begins, waited for full consumer/reply drain completion across `BOTH`, `REQUESTER`, and `ROUNDTRIP` (with a 5-second idle timeout safeguard), reported `0.0 msg/s` when reply-driven runs receive zero replies, and preserved measured optimal-step rates on the post-run dashboard summary.

## [0.7.2] - 2026-12-15

### Added
- **Configurable Per-Role Connection Cap (`Max Conn Cap`):**
  - Added a configurable physical TCP connection ceiling per role on the *Architecture* card for stepped sweeps (defaulting to `100` connections per side), complete with a live connection-to-session multiplexing preview (e.g., `1:1 up to 100/side (200 TCP), then 5:1 session mux at 500 threads`).
- **Contextual Inline Methodology & Tuning Tooltips (`ⓘ`):**
  - Added inline documentation popovers across *Broker Connection*, *Architecture*, *Volume & Tuning*, *XML / XSD Message Envelope*, and *Live Statistics* explaining protocol wire behavior (such as Artemis CORE UTF-16 `TextMessage` vs. UTF-8 `BytesMessage`), acknowledgment semantics, session multiplexing, and client URI trade-offs.
- **Upfront Sweep Duration Estimator & Synchronized Phase Countdown:**
  - Added an upfront total runtime calculation underneath *Warmup / Step (s)* and a synchronized live countdown badge (`Step X/N • Warmup/Measure Xs • MM:SS total left`) in *Live Statistics* during active stepped sweeps.
- **Bulk Report Management:**
  - Added multi-select checkboxes and bulk report deletion in **Results & Compare** to clean up multiple historical benchmark reports at once.

### Changed
- **Visual Documentation & Enterprise Reference Baselines:**
  - Updated `benchmark-running.png` and `stepped-timeline-chart.png` with remote NVMe Apache Artemis (`CORE`, `2 KB` XSD `BytesMessage`, `Sync Broker Ack`) benchmark baselines and aligned version tags across `README.md`, `SECURITY.md`, `docker-compose.demo.yml`, `verify-hardening.sh`, `.github/workflows/release.yml`, and issue templates.

### Fixed
- **1-Second Timeline Boundary Accuracy:**
  - Eliminated artificial throughput and latency boundary spikes across 1-second telemetry ticks and step transitions on the **1s Timeline & Failover** chart.

## [0.7.1] - 2026-12-14

### Added
- **Optional Open-Loop Pacing & Coordinated Omission Correction:**
  - Added `targetRateMsgPerSec` and `targetRatePerThreadMsgPerSec` open-loop pacing schedules to `SweepPlan`, `BenchmarkEngine`, and `RunTelemetryCollector`, backed by bounded HdrHistogram `recordValueWithExpectedInterval` Coordinated Omission correction without post-failover catch-up bursts.
- **Explicit Latency Semantics & Send-Mode Telemetry (`RunReport` Schema v2):**
  - Recorded `effectiveSendMode` (`SYNC_BROKER_ACK`, `SYNC_TX_COMMIT`, `ASYNC_CONFIRMATION_WINDOW`, `ASYNC_SOCKET_BUFFER`), `latencyMetric`, `latencyUnit` (`us` vs. `ms`), `pacingMode`, and `p95AtOptimalMicros` across `RunReport`, `/api/benchmark/stats`, `index.json`, and CSV exports while maintaining full Jackson 3 backward compatibility with saved `v0.7.0` reports.
  - Added automatic methodology notices in **Results -> Side-by-Side Comparison** when comparing runs with different sync/async send modes or latency units.
- **Sign-In Brute-Force Rate Limiting (`LoginRateLimiter`):**
  - Added memory-bounded per-IP sliding-window throttling on `POST /login` (`APP_LOGIN_MAX_ATTEMPTS=5` per `60s`), rejecting excess attempts with HTTP `429 Too Many Requests` (`Retry-After`) prior to `BCrypt` hashing and emitting `UI_LOGIN` `RATE_LIMITED` audit events.
- **Embedded Broker Integration Suite & Pre-Merge Container Gate:**
  - Added automated JUnit 5 tests covering `BenchmarkEngine` against an in-memory Embedded Apache Artemis broker (CORE & AMQP 1.0), Spring Security filter-chain enforcement, credential binding, corruption quarantine, Coordinated Omission histograms, and knee detection.
  - Extended `.github/workflows/ci.yml` to build the container image, run `./verify-hardening.sh`, and enforce a blocking Trivy `CRITICAL`/`HIGH` vulnerability gate on every pull request and push to `main`.

### Changed
- **Lock-Free Engine State Machine, Scoped `RunContext` & Bounded Virtual Threads:**
  - Refactored `BenchmarkEngine` around an atomic `EngineLifecycleState` (`IDLE`, `STARTING`, `PURGING`, `RUNNING`, `STOPPING`) and per-run isolated `RunContext` instances, eliminating `stop()` stalls on blocking broker handshakes and preventing teardown/start race conditions across consecutive runs.
  - Replaced all `parallelStream()` blocking JMS connection, listener container, and queue-purge operations with semaphore-bounded Java 25 Virtual Thread executors so parallel I/O scales reliably on 1–2 vCPU containers.
- **Explicit HTTP Error Contracts on `/api/benchmark/start`:**
  - `BenchmarkController.start` now returns `409 Conflict` when a run is already active/stopping or configuration storage is locked, and `400 Bad Request` with structured JSON `{"error": "..."}` messages on invalid XSD schemas, custom headers, host-guard blocks, or profile bindings.
- **Project & OCI Metadata Alignment:**
  - Updated `pom.xml`, `README.md`, `SECURITY.md`, and `release.yml` OCI image labels to `https://mqbenchmarker.com` and `Prospectum ICT B.V.`.

### Fixed
- **Session-Cached `RESPONDER` Reply Producer:** Cached a reusable anonymous `MessageProducer` and `TextMessage` per listener JMS `Session` (`CachedReplySender`), eliminating per-message AMQP 1.0 link `ATTACH`/`DETACH` round-trips in `qpid-jms-client`.
- **Honest `RECEIVER` Wall-Clock Millisecond Precision:** Quantized `JMSTimestamp` transit latency to whole milliseconds (`ms`) without fabricating `1 µs` sub-millisecond values on same-millisecond arrivals, and added explicit negative NTP clock-skew sample detection.
- **Saturation Knee Detection After Throughput Dips:** `SweepOrchestrator.computeHighlights` now evaluates throughput gains and `p99` jumps against the highest optimal step throughput achieved so far rather than only the immediately preceding step, and skips saturation triggers on steps affected by failover reconnects.
- Fixed the Markdown link formatting inside the *30-Second Local Sandbox* `curl` command in `README.md` and aligned `Dockerfile` / `CHANGELOG.md` build-stage references to `eclipse-temurin:25-jdk-ubi10-minimal`.

### Security
- **Fail-Fast Default Password Policy:** Startup now aborts when `APP_SECURITY_ENABLED=true` and `APP_SECURITY_PASSWORD` / `APP_ADMIN_PASS` is unset, shorter than 12 characters, or set to a default/placeholder value unless `APP_ALLOW_INSECURE_DEFAULTS=true` is explicitly enabled (`docker-compose.demo.yml` now sets this opt-in and binds demo ports strictly to `127.0.0.1`).
- **Fail-Closed Proxy, Purge & Driver Plugin Defaults:** Changed `FORWARDED_HEADERS_STRATEGY` default from `framework` to `none`, changed backend `purgeQueues` default from `true` to `false`, locked external runtime JAR plugin endpoints by default (`app.drivers.locked=true`, including `denyAll()` on mutations when `APP_SECURITY_ENABLED=false`), and removed unpinned external driver entries from `driver-catalog.json`.
- **Strict Stored Credential Binding:** `ConfigStorageService.resolveRuntimeConfig` now decrypts stored Auth Profile passwords exclusively for their linked saved Broker Profile (`brokerUrl`, `protocol`, and `additionalNodes`) and rejects ad-hoc TLS verification downgrades (`verifyHost=false`).
- **Corruption Quarantine & Key-Mismatch Protection:** Unreadable `benchmarker-config.json` or `test-sets.json` files are copied to `*.corrupt-<timestamp>` and write-locked (`HTTP 409 Conflict`) instead of overwriting existing profiles with defaults; `SecretCryptoService.decrypt` now throws `CredentialDecryptionException` on master-key mismatches and emits a `LOCAL_VOLUME_MASTER_KEY` warning when `APP_MASTER_KEY` is omitted.
- **Expanded `BrokerHostGuard` & Verified Single-Build Releases:** Added Azure WireServer (`168.63.129.16`), Oracle Cloud IMDS (`192.0.0.192`), NAT64 (`64:ff9b::/96`), mandatory runtime DNS resolution, and a 30-second JVM positive DNS cache TTL; updated `release.yml` to enforce a blocking Trivy `CRITICAL`/`HIGH` gate (`exit-code: '1'`, `.trivyignore` supported) and push the exact verified local image ID without rebuilding.

## [0.7.0] - 2026-12-11

### Added
- **Stepped Benchmarks & Automated Saturation Detection:**
  - Multi-step concurrency ramp mode (`SweepOrchestrator` / `SweepPlan`, e.g., `1, 5, 10, 20, 50, 100, 250, 500` concurrent workers) with configurable per-step warmup and measurement windows across single or sharded multi-queue topologies (`1..500` queues).
  - Automated broker saturation knee detection computing **Peak Throughput (`msg/s`)**, **Optimal Concurrency (`P / C`)**, **Latency @ Optimal (`p95`)**, and **Resilience & Client CPU Headroom**.
- **Latency Percentiles, Analytics Views & Side-by-Side Run Comparison:**
  - High-precision microsecond latency tracking (`p50`, `p95`, `p99`, `p99.9`), 1-second telemetry ticks, reconnect counters, and client JVM CPU monitoring (`RunTelemetryCollector`).
  - Interactive **Scaling & Saturation** and **1s Timeline & Failover** overlay charts (`Throughput`, `Latency`, `Overlay`, and `p50`/`p95`/`p99` toggles) with persistent run report storage and side-by-side broker/protocol run comparison.
  - One-click report exports to **PNG**, **CSV**, and **JSON**.
- **Reusable Test Sets (`test-sets.json`):**
  - Dedicated **Test Sets** manager in *Settings* supporting Stepped, Time-based, and Message-count benchmark profiles with cloning, **Load Default Stepped (1..500)** preset, and JSON import/export (`/api/test-sets/import`, `/api/test-sets/export`).
- **SIEM-Ready Structured Security Audit Trail (`SecurityAuditLogger`):**
  - Emits RFC 8259 single-line JSON (NDJSON) events simultaneously to `stdout` and a size/time-rotated `/data/audit.log` (`10 MB` segments, 90-day history, `250 MB` total cap).
  - Tracks Spring Security `UI_LOGIN` successes and failures, startup credential posture warnings, `BENCHMARK_START` / `BENCHMARK_STOP` lifecycle actions, and `AUTH_PROFILE_*` / `BROKER_PROFILE_*` mutations without logging plaintext secrets.
- **Zero-Config Transport & SSRF Guard (`BrokerHostGuard`):**
  - Structural parser validating single and composite HA/failover broker URIs on both benchmark start and Broker Profile persistence.
  - Strictly enforces broker transport schemes (`tcp`, `ssl`, `amqp`, `amqps`) and blocks non-broker transports (`vm://`, `jgroups://`, `http://`), embedded `@` userinfo, URI smuggling, wildcard addresses (`0.0.0.0` / `::`), and cloud metadata / link-local endpoints (`169.254.0.0/16`, `100.100.100.200`, `fd00:ec2::254`, including decimal, hex, and IPv6-mapped representations).
- **Embedded CycloneDX Software Bill of Materials (SBOM):**
  - Integrated `cyclonedx-maven-plugin` to generate an aggregate CycloneDX SBOM inside every application JAR (`META-INF/sbom/application.cdx.json`) and container image (`/app/sbom.cdx.json`) for DORA / EU CRA supply-chain compliance.
- **Security Documentation & Automated Container Verification:**
  - Added `SECURITY.md` covering NIS2/DORA/CRA controls, read-only container deployment, and Kubernetes DTAP egress `NetworkPolicy` isolation.
  - Added `verify-hardening.sh` end-to-end verification script testing Distroless shell absence, non-root execution, `ReadonlyRootfs`, SBOM presence, HTTP security headers, CSRF rotation, SSRF blocking, and `/data/audit.log` NDJSON integrity.

### Changed
- **Deterministic Multi-Connection Concurrency Engine:**
  - Replaced LIFO idle connection-pool collapse with dedicated `ProducerConnectionSlot` physical TCP connection striping, parallel pre-step TCP handshake establishment, and balanced 1-to-1 per-queue `DefaultMessageListenerContainer` consumer scaling.
  - Ordered graceful shutdown sequence stopping producer workers before draining consumer containers to prevent flow-control stalls.
- **Zero-CVE Build Stage & Container Memory Tuning:**
  - Migrated Docker build stage to `eclipse-temurin:25-jdk-ubi10-minimal` with script-only Apache Maven Wrapper (`./mvnw`, Maven `3.10.2`).
  - Tuned container JVM defaults (`-XX:MaxRAMPercentage=65.0 -Xss512k -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp`) to reserve sufficient native off-heap memory for 1,000 concurrent platform threads (`500 P / 500 C`) and read-only root filesystems.

### Security
- **Immutable Container Binaries & Read-Only RootFS Support:** Locked `/app/app.jar` and `/app/sbom.cdx.json` ownership to `0:0` (`chmod 0444`) while keeping `/data` (`chmod 0750`) owned by `65532:65532`, enabling strict `--read-only` / `readOnlyRootFilesystem: true` execution with `--cap-drop=ALL` and `no-new-privileges`.
- **Extended Browser & Session Hardening:** Added `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `Cross-Origin-Opener-Policy: same-origin`, `Cross-Origin-Resource-Policy: same-origin`, `blob:` CSP image export support, 30-minute session timeout, configurable `COOKIE_SECURE`, and configurable `FORWARDED_HEADERS_STRATEGY`.
- **Zero Error & Metadata Leakage:** Disabled stacktrace, message, exception, and binding-error exposure (`spring.web.error.*`), suppressed Actuator health component internals (`show-details=never`), and tightened multipart/form upload limits to `2 MB`.

## [0.6.0] - 2026-12-08

### Added
- **XML / XSD Message Envelope Engine:**
  - Upload or paste `.xsd` schemas to generate strictly valid XML payloads at high throughput (`TextMessage` or UTF-8 `BytesMessage`).
  - Support for XML namespaces, named `complexType` / `simpleType` definitions, enumerations, required/optional attributes, `xs:choice` exclusivity, optional containers, and repeating `maxOccurs="unbounded"` elements.
  - Pre-compiled zero-regex template engine supporting `{{uuid}}`, `{{runId}}`, `{{timestamp}}`, `{{date}}`, `{{epochMs}}`, `{{seq}}`, `{{destination}}`, and automatic `{{payload}}` byte-size padding.
  - Optional XML-to-JMS String property mirroring and live in-browser XSD validation preview.
- **Live Client URI Builder, HA / Failover & Client URI Options:**
  - Full-width **Effective URI** bar on the *Benchmark* view with protocol/HA status badge, secret masking, warnings, and one-click copy.
  - Protocol-aware multi-node URI compiler (`ConnectionUriBuilder`) for Artemis CORE (`(tcp://...)?ha=true...`) and AMQP 1.0 (`failover:(amqp://...)?...` with automatic `failover.nested.transport.*` and `failover.nested.amqp.*` translation for Qpid JMS).
  - Support for all 12 production failover & URI parameters (`ha`, `reconnectAttempts`, `initialConnectAttempts`, `retryInterval`, `retryIntervalMultiplier`, `maxRetryInterval`, `clientFailureCheckPeriod`, `connectionTTL`, `confirmationWindowSize`, `useTopologyForLoadBalancing`, `consumerWindowSize`, `producerWindowSize`), plus AMQP prefetch, async sends/acks, `tcpNoDelay`, TLS hostname verification toggle, and custom query parameters.
  - Built-in heartbeat validation warning when `connectionTTL < 2 × clientFailureCheckPeriod` and reattachment guidance for `confirmationWindowSize`.
  - One-click **Load Production Guidance** preset and persistent `uriTuning` storage per Broker Profile in `/data/benchmarker-config.json`.
- **Fault-Tolerant Failover Recovery:**
  - Producer workers now absorb transient `JMSException` reconnect windows with exponential backoff, throttled console logging, and automatic traffic resumption instead of aborting the benchmark run.
  - Added live `RECONNECTING` status indicator in the Web UI and reduced consumer listener recovery interval to `1000 ms`.
- **Custom & Organization Default JMS Headers:**
  - Added **Organization Default Headers** card in *Settings* (persisted in configuration schema v3) and **Custom JMS Headers** per-run override modal in *Volume & Tuning*.
  - Pre-compiled thread-safe header renderer (`CompiledCustomHeaders`) with W3C `{{traceparent}}`, `{{uuid}}`, shared `{{runId}}`, `{{seq}}`, `{{timestamp}}`, `{{date}}`, `{{epochMs}}`, and `{{destination}}` tokens.
  - Strict Jakarta JMS property name validation with dedicated support for `JMSType` and `JMSXGroupID`, plus live rendered header preview.

### Changed
- Upgraded persistent configuration storage (`benchmarker-config.json`) to `schemaVersion: 3` while preserving automatic migration from legacy configurations.
- Streamlined modal layouts with progressive disclosure (hiding inactive optional XSD fields by default and collapsing loaded XSD schemas into a compact summary bar).

### Security
- Hardened XSD schema parsing against XXE (`disallow-doctype-decl`, disabled external general/parameter entities, `ACCESS_EXTERNAL_DTD=""`, `ACCESS_EXTERNAL_SCHEMA=""`, and `FEATURE_SECURE_PROCESSING`).
- Automatic masking of sensitive URI query parameters (`password`, `passcode`, `secret`, `token`, `key`, `trustStorePassword`, `keyStorePassword`) across logs, UI previews, and persisted reports.

## [0.5.0] - 2026-12-03

### Added
- **Red Hat AMQ Profile Support:** Added dedicated **Red Hat AMQ** target selection alongside **Apache Artemis** over native CORE and AMQP 1.0.
- **Persistent Settings View:** Dedicated **Settings** tab to create, edit, and delete reusable **Auth Profiles** and **Broker Profiles** stored atomically in `/data/benchmarker-config.json`.
- **AES-256-GCM Credential Encryption:** `SecretCryptoService` encrypts stored broker passwords at rest using `APP_MASTER_KEY` (`PBKDF2WithHmacSHA256`) or a restricted `.master.key` fallback (`0600`), never returning passwords to the browser.
- **Automatic Config Migration:** Legacy `v0.4.x` server presets are transparently migrated to the encrypted `schemaVersion: 2` profile format on startup.
- **Session & Version Telemetry:** Added `/api/info` and `/api/me` endpoints displaying the signed-in username in the top bar and the build version on both `login.html` and `index.html`.

### Changed
- **Platform Upgrade:** Upgraded runtime and build baseline to **Java 25 LTS** (`gcr.io/distroless/java25-debian13:nonroot`) and **Spring Boot 4.2.0**.
- **Frontend Modularization:** Refactored inline HTML scripts and styles into ES modules (`main.js`, `api.js`, `benchmarkView.js`, `settingsView.js`, `login.js`) and external stylesheets (`app.css`, `login.css`).
- **Container Persistence:** Standardized external volume mount path to `/data` (`CONFIG_DIR=/data`) owned by non-root UID/GID `65532:65532`.

### Security
- Enabled `CookieCsrfTokenRepository` CSRF protection across login, logout, settings, and benchmark control endpoints.
- Added strict Content Security Policy (`CSP`) headers eliminating inline scripts (`script-src 'self'`).
- Removed HTTP Basic authentication fallback to prevent browser-native credential popups on unauthenticated requests.

## [0.4.1] - 2026-12-02

### Changed
- Refined GitHub Actions release pipeline (`release.yml`) to pull fresh base image layers on every build, filter unfixed upstream OS CVEs in Trivy reports, and upgraded `actions/checkout` to v7.
- Configured Dependabot (`dependabot.yml`) for automated weekly checks on Maven dependencies, runtime container base images, and GitHub Actions while keeping the build-stage JDK pinned to Java 21 LTS.

### Security
- Enforced `SameSite=Strict` and `HttpOnly` attributes on web UI session cookies to mitigate cross-site request forgery risks in browser sessions.
- Replaced regular expression trailing-slash removal in `WorkerClientService` with linear-time string trimming to prevent ReDoS risks.

## [0.4.0] - 2026-12-02

### Added
- Dynamic queue naming support (`Request Pattern` and `Reply Pattern`) supporting both `{n}` index placeholders and fixed single-queue enterprise names without forced numbering.
- ACL-safe parallel queue purging that skips reply queues for unidirectional roles (`SENDER`, `RECEIVER`).
- Preset management improvements in the web dashboard, allowing users to overwrite and delete saved broker presets directly from the UI (essential for shell-less Distroless containers).
- HTTP Basic Authentication support for Coordinator-to-Worker communication (`app.worker.username` / `app.worker.password`).
- Explicit logout control in the web UI and status notifications on the login page.
- Spring Boot configuration metadata (`additional-spring-configuration-metadata.json`) for IDE autocomplete and validation of custom `app.*` properties.
- Automated GitHub Actions release pipeline (`release.yml`) for building multi-label OCI images, publishing to GHCR, and generating GitHub Releases on version tags.

### Changed
- Transferred project ownership, maintenance, and Java package namespace (`nl.prospectumict.mqbenchmarker`) to Prospectum-ICT B.V.
- Migrated container registry from Docker Hub to GitHub Container Registry (`ghcr.io/prospectum-ict/mq-benchmarker`).
- Upgraded backend stack to Java 21, Spring Boot 4.1.3, and Jackson 3 (`tools.jackson`), replacing `spring-boot-starter-artemis` exclusions with clean `spring-jms` and `artemis-jakarta-client` dependencies.
- Re-engineered `BenchmarkEngine` producer loop to maintain long-lived per-thread JMS connections, sessions, producers, and reusable `TextMessage` instances instead of per-batch `JmsTemplate` recreation, eliminating AMQP 1.0 link churn and boosting transactional throughput.
- Refactored `RESPONDER` message handling to `SessionAwareMessageListener`, reusing active consumer sessions instead of instantiating a new `JmsTemplate` per incoming message.
- Modernized `WorkerClientService` using Spring `RestClient`, JDK `HttpClient` with explicit connect/read timeouts (2s/3s), and Java 21 Virtual Threads (`newVirtualThreadPerTaskExecutor`) to prevent thread starvation on low-vCPU containers.
- Redesigned web dashboard and login interface with inline monochrome SVG vector icons, color-coded structured console tags (`[CONN]`, `[RUN]`, `[PURGE]`, `[OK]`, `[WARN]`, `[ERR]`), responsive layout, and full English localization.
- Switched runtime container base to `gcr.io/distroless/java21-debian12:nonroot` (UID `65532`) for rootless enterprise Podman compatibility and a minimal CVE footprint.

### Fixed
- Resolved count-based benchmark hangs caused by integer division (`targetMessageCount / totalThreads`) using an atomic shared message claim counter.
- Added missing count-based auto-stop condition for the `RECEIVER` role.
- Upgraded message and throughput counters from 32-bit `int` to 64-bit `long` across the engine and worker aggregator to prevent integer overflow during high-volume runs (>2.14B messages).
- Fixed shutdown race conditions, stop-during-purge zombie consumers, and Netty thread leaks by cleanly closing underlying JMS `ConnectionFactory` instances and registering `@PreDestroy` lifecycle hooks.
- Normalized worker URLs to prevent trailing-slash (`//`) rejections by Spring Security's `StrictHttpFirewall`, and hardened JSON config parsing against numeric `ClassCastException` errors.
- Improved AMQP 1.0 URL conversion to support `ssl://` to `amqps://` while preserving custom query parameters.
- Fixed UI state synchronization issues on automatic benchmark completion, graceful shutdown polling, and browser refreshes during active runs.

### Security
- Replaced `{noop}` plaintext in-memory password configuration with `BCryptPasswordEncoder` hashing.
- Exposed `/actuator/health/**` readiness and liveness probes for container orchestrators while keeping all dashboard and API routes authenticated.
- Restricted saved configuration file permissions (`rw-------`) on POSIX filesystems and masked credentials in logged broker URLs.
- Removed DOM-XSS sink (`document.write`) on `login.html`, added `rel="noopener noreferrer"` to external links, and replaced third-party vendor broker logos with neutral UI badges.

## [0.3.1] - 2026-09

### Fixed
- Updated dependencies and base image layers to resolve security vulnerabilities. First public release.

## [0.2.2] - 2026-04

### Changed
- General stability and benchmarking improvements.

## [0.1.0] - 2026-04

### Added
- Initial release of MQ Benchmarker.
