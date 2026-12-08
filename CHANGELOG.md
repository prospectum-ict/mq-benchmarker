# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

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
- Hardened XSD schema parsing against XXE (`disallow-doctype-decl`, disabled external general/parameter entities, and `FEATURE_SECURE_PROCESSING`).
- Automatic masking of sensitive URI query parameters (`password`, `passcode`, `secret`,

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
- Replaced regular expression trailing-slash removal in `WorkerClientService` with linea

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
- Updated dependencies and base image layers to resolve security vulnerabilities. First public release

## [0.2.2] - 2026-04

### Changed
- General stability and benchmarking improvements.

## [0.1.0] - 2026-04

### Added
- Initial release of MQ Benchmarker.
