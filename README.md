# MQ Benchmarker

[![Website](https://img.shields.io/badge/Website-mqbenchmarker.com-0a7ea4)](https://mqbenchmarker.com)
[![Release](https://img.shields.io/github/v/release/prospectum-ict/mq-benchmarker?logo=github)](https://github.com/prospectum-ict/mq-benchmarker/releases)
[![Container](https://img.shields.io/badge/ghcr.io-prospectum--ict%2Fmq--benchmarker-0090c3?logo=docker)](https://github.com/prospectum-ict/mq-benchmarker/pkgs/container/mq-benchmarker)
[![Java](https://img.shields.io/badge/Java-25_LTS-orange?logo=openjdk)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.2-6db33f?logo=springboot)](https://spring.io/projects/spring-boot)
[![SBOM](https://img.shields.io/badge/SBOM-CycloneDX-0057b8)](SECURITY.md)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**MQ Benchmarker** is a self-contained, security-hardened capacity analytics and HA/failover load-testing platform for enterprise message brokers.

Designed for integration architects, platform engineers, and middleware teams, MQ Benchmarker combines deterministic multi-connection traffic generation with automated **Stepped Benchmarks**, **side-by-side run comparison**, **live client URI & failover tuning**, **reusable JMS headers**, and **strict XSD-validated XML message envelopes**—packaged in a rootless, read-only-ready **Google Distroless Java 25** container with technical security controls supporting **NIS2, DORA, and EU CRA** environments.

[**Website**](https://mqbenchmarker.com) · [**30-Second Local Sandbox**](#30-second-local-sandbox-zero-config-demo) · [**Discussions**](https://github.com/prospectum-ict/mq-benchmarker/discussions) · [**Contributing**](.github/CONTRIBUTING.md) · [**Security Policy**](SECURITY.md)

![MQ Benchmarker — Live Throughput, Failover & Telemetry](docs/screenshots/benchmark-running.png)

| XML / XSD Message Envelope | Stepped Benchmark & p95 Saturation | HA / Failover & Client URI Options |
| :---: | :---: | :---: |
| ![XML / XSD Envelope](docs/screenshots/xsd-envelope-modal.png) | ![Stepped Benchmark & Saturation](docs/screenshots/stepped-timeline-chart.png) | ![HA & Client URI Options](docs/screenshots/ha-uri-options-modal.png) |

---

## Key Features

- **Multi-Protocol Messaging & Strict TCP Connection Caps:** Native support for **Apache Artemis** and **Red Hat AMQ Broker** over both **CORE** (`artemis-jakarta-client`) and **AMQP 1.0** (`qpid-jms-client`), driven by deterministic physical TCP connection striping across both producer (`ProducerConnectionSlot`) and consumer (`SharedConsumerConnectionSlot`) pools, configurable per-role connection caps (`Max Conn Cap`) with session-multiplexing previews, exact binary `BytesMessage` payload parity across protocols, and bounded Java 25 Virtual Thread connection management.
- **Stepped Benchmarks & Saturation Knee Detection:** Automatically ramp concurrency across configurable steps (e.g., `1, 5, 10, 20, 50, 100, 250, 500` symmetric `P / C` threads with per-step warmup and measurement windows, upfront total runtime calculation, and a synchronized live phase countdown) to pinpoint broker saturation knees against the best throughput achieved so far, reporting **Peak Throughput (`msg/s`)**, **Optimal Concurrency**, **Latency @ Optimal (`p95` & `p99`)**, and **Client CPU Headroom**.
- **Transparent Latency Semantics, Open-Loop Pacing & Run Comparison:** Records `p50`, `p95`, `p99`, and `p99.9` percentiles alongside explicit **Effective Send Mode** metadata (`Sync Broker Ack`, `Sync TX Commit`, `Async Confirm Window`, `Async Socket Write`), true closed-loop Request/Reply `RTT` measurement, contextual inline `ⓘ` methodology guidance, honest whole-millisecond wall-clock transit reporting for `RECEIVER` runs, drift-free **Open-Loop target-rate pacing** with HdrHistogram Coordinated Omission correction, side-by-side historical run comparison with bulk report management, and **PNG**, **CSV**, or **JSON** exports.
- **Reusable Test Sets (`test-sets.json`):** Standardize repeatable capacity suites in **Settings -> Test Sets** with one-click presets, cloning, corruption-quarantine protection, and JSON import/export across environments.
- **Live Client URI Builder & Fault-Tolerant HA/Failover:** Full-width real-time **Effective URI** bar with automatic secret masking, multi-node cluster/failover URI generation, 12 curated URI parameters, and resilient worker recovery (`RECONNECTING` state with exponential backoff and non-blocking abort/stop) that absorbs broker failover windows without aborting the run.
- **Custom & Organization Default JMS Headers:** Define reusable default JMS properties (such as `messageId`, `conversationId`, `traceparent`, or `tenant_id`) in **Settings**, with non-destructive per-run overrides on the **Benchmark** view and zero-regex dynamic placeholders.
- **XML / XSD Message Envelope Engine:** Upload or paste any `.xsd` schema (XXE-hardened) to generate strictly valid XML payloads (`TextMessage` or UTF-8 `BytesMessage`) at high throughput, including XML-to-JMS property mirroring, automatic payload byte-size padding, and live in-browser XSD validation.
- **Security Hardening & Supply-Chain Controls:** Shell-less **Distroless Java 25** runtime (`UID:GID 65532:65532`), immutable `0444` binaries, `readOnlyRootFilesystem` compatibility, fail-fast default password rejection, `/login` brute-force rate limiting, **AES-256-GCM** encrypted credentials bound strictly to saved Broker Profiles, transport & cloud metadata host guard, embedded **CycloneDX SBOM** (`/app/sbom.cdx.json`), and rotating NDJSON **SIEM audit logging** (`/data/audit.log`).

---

### 30-Second Local Sandbox (Zero-Config Demo)

Don't have a test broker running yet? Spin up a localhost-bound **Apache Artemis** broker alongside a hardened **MQ Benchmarker v0.7.3** instance in two commands:

```bash
curl -sSLO https://raw.githubusercontent.com/prospectum-ict/mq-benchmarker/main/docker-compose.demo.yml
docker compose -f docker-compose.demo.yml up -d
```

1. Open **MQ Benchmarker** at `http://localhost:8080` (`admin` / `benchmark` — enabled solely via `APP_ALLOW_INSECURE_DEFAULTS=true` on `127.0.0.1` for local sandbox evaluation).
2. Click **Start Benchmark** right away — the built-in **Local Artemis (CORE)** (`tcp://localhost:61616`) and **Local Artemis (AMQP 1.0)** (`amqp://localhost:5672`) profiles connect out of the box so you can run a stepped sweep and compare both protocols side-by-side.
3. *(Optional)* Inspect live queues and consumers in the **Artemis Console** at `http://localhost:8161/console` (`artemis` / `artemis`).
4. Tear down containers and the demo volume when finished:
   ```bash
   docker compose -f docker-compose.demo.yml down -v
   ```

---

## Quick Start

> **Fail-fast credential policy:** MQ Benchmarker refuses to start if `APP_ADMIN_PASS` / `APP_SECURITY_PASSWORD` is unset, shorter than 12 characters, or left on a default/placeholder value. Set your own strong secrets before starting the container.

### Docker

```bash
docker volume create mqbench-data

export APP_ADMIN_PASS="replace-with-your-own-strong-password-16+"
export APP_MASTER_KEY="replace-with-your-own-master-key-passphrase"

docker run -d --name mq-benchmarker \
  -p 8080:8080 \
  -v mqbench-data:/data \
  -e APP_ADMIN_USER=admin \
  -e APP_ADMIN_PASS="${APP_ADMIN_PASS:?Set APP_ADMIN_PASS (>= 12 chars)}" \
  -e APP_MASTER_KEY="${APP_MASTER_KEY:?Set APP_MASTER_KEY}" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.7.3
```

Open `http://localhost:8080` and sign in with your configured credentials.

### Rootless Podman (RHEL / Enterprise Linux with SELinux)

When running rootless Podman (for example under a dedicated unprivileged `mqbench` system account), attach a named volume with `:Z` so SELinux context labels are applied automatically:

```bash
podman volume create mqbench-data

podman run -d --name mq-benchmarker \
  -p 8080:8080 \
  -v mqbench-data:/data:Z \
  -e APP_ADMIN_USER=mqbench \
  -e APP_ADMIN_PASS="${APP_ADMIN_PASS:?Set APP_ADMIN_PASS (>= 12 chars)}" \
  -e APP_MASTER_KEY="${APP_MASTER_KEY:?Set APP_MASTER_KEY}" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.7.3
```

If your organization prefers mounting a specific host directory instead of a named volume, append `:Z,U` so Podman maps directory ownership to the container's rootless `nonroot` user (`65532:65532`):

```bash
podman run -d --name mq-benchmarker \
  -p 8080:8080 \
  -v /opt/mqbench/data:/data:Z,U \
  -e APP_ADMIN_USER=mqbench \
  -e APP_ADMIN_PASS="${APP_ADMIN_PASS:?Set APP_ADMIN_PASS (>= 12 chars)}" \
  -e APP_MASTER_KEY="${APP_MASTER_KEY:?Set APP_MASTER_KEY}" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.7.3
```

### Hardened Docker Compose / Podman Compose (Read-Only RootFS)

```yaml
services:
  mq-benchmarker:
    image: ghcr.io/prospectum-ict/mq-benchmarker:0.7.3
    container_name: mq-benchmarker
    read_only: true
    tmpfs:
      - /tmp:rw,noexec,nosuid,size=64m
    cap_drop:
      - ALL
    security_opt:
      - no-new-privileges:true
    ports:
      - "8080:8080"
    environment:
      APP_ADMIN_USER: "mqbench"
      APP_ADMIN_PASS: "${APP_ADMIN_PASS:?Set APP_ADMIN_PASS (>= 12 chars)}"
      APP_MASTER_KEY: "${APP_MASTER_KEY:?Set APP_MASTER_KEY}"
      # Safe default is 'none'. Set to 'framework' ONLY behind a trusted reverse proxy:
      FORWARDED_HEADERS_STRATEGY: "none"
    volumes:
      - mqbench-data:/data
    restart: unless-stopped

volumes:
  mqbench-data:
```

---

## Benchmarking Modes, Roles & Measurement Methodology

### Execution & Pacing Modes
- **Stepped Benchmark (`sweep`):** Executes an automated concurrency ramp (default `1, 5, 10, 20, 50, 100, 250, 500` threads, `5s` warmup + `30s` measurement per step) across `1..500` target queues, pre-establishing physical TCP connections on bounded Virtual Threads between steps and comparing each step against the highest prior step throughput (`>= 5%` gain threshold) to identify the broker saturation knee.
- **Fixed Duration (`time`):** Sustains constant concurrency for a specified duration in seconds—ideal for soak tests and manual live/backup failover drills.
- **Target Message Count (`messages`):** Runs at constant concurrency until an exact atomic message count is produced and (for bidirectional/reply-driven roles) drained by consumers or reply listeners.
- **Closed-Loop vs. Open-Loop Pacing:** Runs default to **Closed-Loop** (`max-throughput` saturation discovery). For SLA tail-latency testing without Coordinated Omission skew, pass `targetRateMsgPerSec` (or `targetRatePerThreadMsgPerSec`) to pace producers on a drift-free monotonic grid backed by HdrHistogram's `recordValueWithExpectedInterval`.

### Workload Roles & Latency Semantics

| Role | Workload Behavior | Recorded Latency Metric |
| :--- | :--- | :--- |
| `SENDER` | Publishes binary `BytesMessage` payloads (or opt-in `payloadFormat=TEXT` / XSD XML) across target queues (`benchmark.q.{n}`). | `producer.send()` (+ optional `commit()`) in `µs`, tagged with effective `Sync` / `Async` send mode. |
| `RECEIVER` | Drains messages from target queues using configurable consumer threads multiplexed within `Max Conn Cap`. | `System.currentTimeMillis() - JMSTimestamp` in whole `ms` (wall-clock dependent across hosts; negative clock-skew samples are flagged). |
| `REQUESTER` | Closed-loop RPC client: each worker sends a request and awaits its correlated reply on `benchmark.q.{n}.REPLY` (`requestTimeoutMs`). | Full end-to-end correlated Request-Reply `RTT` (`System.nanoTime()`, `µs`), 1 in-flight request per worker. |
| `RESPONDER` | Listens on request queues and echoes `BytesMessage` replies matching configured persistence and `replyPayloadSize` via a session-cached `MessageProducer`. | Reply dispatch (+ optional single `commit()`) latency (`System.nanoTime()`, `µs`) without AMQP link attach/detach churn. |
| `ROUNDTRIP` | Self-contained closed-loop Request-Reply (`role=ROUNDTRIP` via API / Test Set JSON; UI selector arriving in `v0.8.0`): runs requesters + embedded responders in one instance. | Completed round-trips/sec and full Request-Reply `RTT` (`System.nanoTime()`, `µs`). |
| `BOTH` | Runs concurrent one-way producers and consumers simultaneously on `benchmark.q.{n}` for end-to-end broker pipeline throughput testing. | Producer `send()` latency in `µs` by default (or monotonic in-JVM end-to-end transit when `latencyMode=TRANSIT`). |

**Comparing CORE vs. AMQP 1.0 Byte Volume & Latency:** Raw benchmarks default to binary `BytesMessage` payloads so Artemis CORE and AMQP 1.0 write identical byte volumes to the wire and journal (whereas `TextMessage` encodes UTF-16 `2 bytes/char` on CORE vs. UTF-8 `1 byte/char` on AMQP). Whether `producer.send()` blocks for a broker acknowledgment or returns after writing to a local socket/confirmation buffer depends on protocol, persistence, transactions, and URI flags (such as `confirmationWindowSize` on CORE or `jms.forceAsyncSend` on AMQP). MQ Benchmarker records the resolved **`effectiveSendMode`** in every `RunReport` and displays a methodology notice when comparing runs with different sync/async semantics.

**Configurable workload controls:**
- **Queue Sharding:** Use `{n}` in queue patterns (e.g., `benchmark.q.{n}` with `Queues = 10` expands to `benchmark.q.1` .. `benchmark.q.10` with balanced producer and consumer distribution).
- **Concurrency & Physical Connections:** Independent settings for `Max Connections` (or `Max Conn Cap` per role during stepped sweeps, defaulting to `100` and enforced across both producer and consumer TCP pools with live session-multiplexing calculation), `Producer Threads`, and `Consumer Threads`.
- **Delivery Semantics & Safe Purge Default:** Choose `Persistent` vs. `Non-Persistent` delivery, `Transactional` vs. `Auto-Acknowledge`, custom payload sizes in bytes, and optional pre-run queue draining (`Purge Before Start`, which defaults strictly to `false` across UI, API, and Test Sets).
- **Analytics & Run Comparison:** Inspect every completed run across **Scaling & Saturation** and **1s Timeline & Failover** charts (`p50` / `p95` / `p99`), compare up to three saved runs side-by-side, bulk-delete historical reports, or export evidence directly as **PNG**, **CSV**, or **JSON**.

---

## HA / Failover & Client URI Options

MQ Benchmarker builds protocol-native client connection URIs in real time and displays the masked result in the full-width **Effective URI** bar before and during every test:

- **Artemis CORE:** Generates multi-node topologies `(tcp://node1:61616,tcp://node2:61616)?ha=true&reconnectAttempts=-1...` and validates heartbeat rules (warning automatically if `connectionTTL < 2 × clientFailureCheckPeriod` or if `confirmationWindowSize` is set without `reconnectAttempts`).
- **AMQP 1.0 (Qpid JMS):** Automatically translates HA and backoff settings into `failover:(amqp://node1:5672,amqp://node2:5672)?failover.maxReconnectAttempts=...` and wraps transport/AMQP flags cleanly under `failover.nested.*`.
- **Resilient Reconnect Windows:** During a live/backup switch or broker restart, producers and consumers enter a `RECONNECTING` state with exponential backoff and throttled console logging, automatically resuming traffic as soon as the broker connection recovers while remaining immediately cancellable via **Stop Benchmark**.

Available per **Broker Profile** in *Settings* and ad-hoc via **HA & URI Tuning (`⚙`)** on the *Benchmark* view (including a one-click **Load Production Guidance** button):

| Parameter | Scope | Driver Default | Production Guidance |
| :--- | :--- | :--- | :--- |
| `ha` | CORE Client URI | `false` | `true` for clustered or HA live/backup brokers |
| `reconnectAttempts` | CORE / AMQP (`failover.maxReconnectAttempts`) | `0` (no recovery) | `-1` (unlimited) or `15` to `30` |
| `initialConnectAttempts` | CORE / AMQP (`failover.startupMaxReconnectAttempts`) | `1` | `5` (absorbs startup ordering delays) |
| `retryInterval` | CORE / AMQP (`failover.reconnectDelay`) | `2000` ms | `1000` to `2000` ms |
| `retryIntervalMultiplier` | CORE / AMQP (`failover.reconnectBackOffMultiplier`) | `1.0` | `2.0` (exponential backoff) |
| `maxRetryInterval` | CORE / AMQP (`failover.maxReconnectDelay`) | `2000` ms | `30000` ms (30 sec) |
| `clientFailureCheckPeriod` | CORE Client URI | `30000` ms | `15000` to `30000` ms |
| `connectionTTL` | CORE Client URI | `60000` ms | `60000` ms (at least `2× clientFailureCheckPeriod`) |
| `confirmationWindowSize` | CORE Client URI | `-1` (disabled) | `1048576` (1 MiB — enables transparent session reattachment; switches `send()` to `ASYNC_CONFIRMATION_WINDOW` unless `FORCE_SYNC` is set) |
| `useTopologyForLoadBalancing` | CORE Client URI | `true` | `false` behind Proxy, Kubernetes Ingress, or NAT |
| `consumerWindowSize` | CORE Client URI | `1048576` (1 MiB) | `1048576` (or `0` for slow consumers / strict round-robin) |
| `producerWindowSize` | CORE Client URI | `65536` (64 KiB) | `65536` to `1048576` |

Additional tuning controls include **AMQP Consumer Prefetch** (`jms.prefetchPolicy.all`), **Force Async / Force Sync Sends**, **Non-blocking Async Acks**, **`TCP_NODELAY`**, **TLS Hostname Verification toggle** (for lab self-signed certificates), and **Extra Query Parameters**.

---

## Custom JMS Headers & XML / XSD Envelopes

### Custom & Organization Default Headers
- **Organization Defaults:** Define standard functional headers (e.g., `messageId`, `conversationId`, `traceparent`, `tenant_id`, `JMSType`, `JMSXGroupID`) once under **Settings -> Organization Default Headers**.
- **Per-Run Overrides:** Customize or toggle headers for individual runs under **Volume & Tuning -> Custom JMS Headers (`⚙`)** without overwriting stored organization defaults.
- **Strict Validation:** All header names are validated against Jakarta JMS property identifier rules before execution, with live sample rendering in the UI.

### XML / XSD Message Envelope Engine
- **Schema-Driven Payloads:** Upload an `.xsd` file or paste an XML Schema under **Volume & Tuning -> XML / XSD Envelope (`⚙`)**. Supports target namespaces, named `complexType` / `simpleType` hierarchies, enumerations, attributes, `xs:choice` branches, optional containers, and repeating `maxOccurs="unbounded"` elements.
- **JMS Format & Header Mirroring:** Dispatch generated XML as `TextMessage` or UTF-8 `BytesMessage`, optionally mirror selected XML fields directly onto JMS String properties, and validate generated XML against the XSD before starting a run.

### Dynamic Placeholders (Zero-Regex Runtime Engine)

Templates are pre-compiled into lightweight token segments once when a run starts. Within a single benchmark run, `{{runId}}` is shared across both Custom JMS Headers and XML Envelopes.

| Placeholder | Scope | Description |
| :--- | :--- | :--- |
| `{{uuid}}` | Headers & XSD | Thread-local fast random UUID v4 per message |
| `{{runId}}` | Headers & XSD | Shared UUID generated once per benchmark run (ideal for `conversationId`) |
| `{{traceparent}}` | Headers | W3C Trace Context v0 header (`00-<32-hex-trace-id>-<16-hex-span-id>-01`) |
| `{{seq}}` | Headers & XSD | Monotonically increasing atomic sequence number (`1, 2, 3, ...`) |
| `{{timestamp}}` | Headers & XSD | Millisecond-cached ISO-8601 UTC timestamp (`2026-12-14T10:15:30.123Z`) |
| `{{date}}` | Headers & XSD | ISO-8601 UTC date (`YYYY-MM-DD`) |
| `{{epochMs}}` | Headers & XSD | Unix epoch timestamp in milliseconds |
| `{{destination}}` | Headers & XSD | Resolved target queue name for the current worker (e.g., `benchmark.q.1`) |
| `{{payload}}` | XSD Envelope | Auto-pads the designated body element so total UTF-8 XML size matches **Payload Size** |

---

## Security Controls, Hardening & Operational Boundaries

MQ Benchmarker provides technical security controls designed to help teams support **NIS2**, **DORA**, and **EU Cyber Resilience Act (CRA)** requirements. Full control details, limitations, and Kubernetes DTAP `NetworkPolicy` templates are documented in **[SECURITY.md](SECURITY.md)**.

- **Distroless, Non-Root & Read-Only RootFS:** Runs on `gcr.io/distroless/java25-debian13:nonroot` (`UID:GID 65532:65532`) with no shell (`/bin/sh`), package manager, or OS utilities. Application binaries (`/app/app.jar` and `/app/sbom.cdx.json`) are owned by `root:root` (`0444` immutable), compatible out of the box with Kubernetes `PodSecurity` (`restricted`), `--read-only`, `--cap-drop=ALL`, and `no-new-privileges`.
- **Fail-Closed Auth, Rate Limiting & Stored Credential Binding:** Refuses to start with default/weak admin passwords unless `APP_ALLOW_INSECURE_DEFAULTS=true` is explicitly set; rate-limits failed `/login` attempts (`HTTP 429`); ignores `X-Forwarded-*` headers by default (`FORWARDED_HEADERS_STRATEGY=none`); and binds decrypted Auth Profile passwords strictly to their saved Broker Profile endpoints.
- **Transport Scheme & Cloud Metadata Host Guard (`BrokerHostGuard`):** Restricts schemes strictly to `tcp`, `ssl`, `amqp`, and `amqps` (blocking `vm://`, `jgroups://`, `http://`, and `@` userinfo) and blocks wildcard, multicast, link-local, and cloud IMDS/WireServer endpoints (`169.254.0.0/16`, `168.63.129.16`, `192.0.0.192`, `100.100.100.200`, `fd00:ec2::254`, including decimal, hex, IPv6-mapped, and NAT64 forms). Loopback and private RFC 1918 broker networks are permitted by default (configurable via `APP_SECURITY_BLOCK_LOOPBACK` / `APP_SECURITY_BLOCK_PRIVATE_NETWORKS`); enforce strict DTAP environment isolation via network egress policies.
- **Browser, Session & Storage Integrity Hardening:** Protected by Spring Security (`BCrypt`), CSRF token rotation, `SameSite=Strict` + `HttpOnly` cookies, strict `Content-Security-Policy` (`script-src 'self'`), `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `COOP`/`CORP` isolation headers, `2 MB` request caps, zero stacktrace leakage, and forensic quarantine locks on unreadable JSON config files.
- **SIEM NDJSON Audit Trail & Verified CycloneDX SBOM:** Emits single-line RFC 8259 JSON audit records to `stdout` and rotating `/data/audit.log` (`250 MB` cap), embeds a runtime CycloneDX SBOM at `/app/sbom.cdx.json`, and enforces blocking Trivy `CRITICAL`/`HIGH` vulnerability gates in CI and release workflows.

---

## Configuration & Secret Encryption

### Environment Variables

| Environment Variable | Alias | Default | Description |
| :--- | :--- | :--- | :--- |
| `APP_SECURITY_ENABLED` | `SECURITY_ENABLED` | `true` | Enables web authentication. Set to `false` only behind an authenticating reverse proxy. |
| `APP_SECURITY_USERNAME` | `APP_ADMIN_USER` | `admin` | Sign-in username (displayed in the top bar after login). |
| `APP_SECURITY_PASSWORD` | `APP_ADMIN_PASS` | *(required >= 12 chars)* | Sign-in password. Startup aborts on default/short/placeholder values unless `APP_ALLOW_INSECURE_DEFAULTS=true`. |
| `APP_ALLOW_INSECURE_DEFAULTS` | — | `false` | Explicitly permits weak/default admin credentials for local sandbox demos only. |
| `APP_LOGIN_MAX_ATTEMPTS` | — | `5` | Maximum failed `/login` attempts per client IP per window (`APP_LOGIN_WINDOW_SECONDS`, default `60`). |
| `APP_MASTER_KEY` | — | *(local `.master.key`)* | External master passphrase used to encrypt stored broker passwords via AES-256-GCM. |
| `CONFIG_DIR` | — | `/data` *(container)* / `./data` *(local)* | Writable directory for `benchmarker-config.json`, `test-sets.json`, run reports, and `audit.log`. |
| `COOKIE_SECURE` | — | `false` | Marks session cookies as `Secure` (set to `true` behind HTTPS / TLS ingress). |
| `FORWARDED_HEADERS_STRATEGY` | — | `none` | Ignores `X-Forwarded-*` by default. Set to `framework` **only** behind a trusted reverse proxy. |
| `APP_SECURITY_BLOCK_LOOPBACK` | — | `false` | Blocks loopback (`127.0.0.1` / `::1`) broker targets when set to `true`. |
| `APP_SECURITY_BLOCK_PRIVATE_NETWORKS` | — | `false` | Blocks RFC 1918 and IPv6 ULA private network broker targets when set to `true`. |
| `SERVER_PORT` | — | `8080` | HTTP listener port inside the container. |
| `SPRING_CONFIG_ADDITIONAL_LOCATION` | — | — | Optional mount path (e.g., `file:/etc/mqbench/`) for an external `application.properties`. |
| `JAVA_TOOL_OPTIONS` | — | `-XX:MaxRAMPercentage=65.0 -Xss512k ...` | JVM heap/stack sizing, OOM fail-fast, and `/tmp` directory flags. |

### How Credential Encryption Works

Broker passwords saved under **Settings -> Auth Profiles** are encrypted at rest (`enc:v1:...`) using **AES-256-GCM** with a unique 96-bit IV per write:

1. **External Master Key Mode (`APP_MASTER_KEY` set — recommended):** Derives a 256-bit AES key in memory using `PBKDF2WithHmacSHA256` (`210,000` iterations) and a random salt stored in `CONFIG_DIR/.master.salt`. No master key is written to disk, keeping `/data` volume backups and decryption secrets separated (compatible with Docker/Podman Secrets and external vaults).
2. **Standalone Mode (`APP_MASTER_KEY` omitted):** Generates a local 256-bit AES key at `CONFIG_DIR/.master.key` (`0600` POSIX permissions on Linux) and logs a `LOCAL_VOLUME_MASTER_KEY` warning on startup. While passwords are never returned to the browser or written in plaintext to `benchmarker-config.json`, anyone with read access to the entire `/data` volume also has `.master.key`—always configure `APP_MASTER_KEY` in shared environments.
3. **Automatic Upgrade Migration:** Legacy `v0.4.x` and `v0.5.x` `benchmarker-config.json` files are automatically migrated to `schemaVersion: 3` while preserving encrypted credentials on startup.

---

## Health Checks

Unauthenticated liveness/readiness probes are exposed for container orchestrators without leaking internal component details:

- `GET /actuator/health` (and `/health`) — returns HTTP `200 OK` with `{"groups":["liveness","readiness"],"status":"UP"}`.

---

## Building, Testing & Verifying Hardening from Source

### Prerequisites

- **JDK 25 LTS** (e.g., Eclipse Temurin 25)
- Included **Maven Wrapper** (`./mvnw` / `.\mvnw.cmd`) — no global Maven installation required.

### Local Development

```bash
./mvnw test
APP_SECURITY_PASSWORD="LocalDev#StrongPass2026!" ./mvnw spring-boot:run
```

*(For quick local UI testing with the legacy `admin` / `benchmark` credentials, pass `APP_ALLOW_INSECURE_DEFAULTS=true` instead).* Local profiles, reports, `audit.log`, and `.master.key` are written to `./data/` (git-ignored).

### Build Container Image & Run Hardening Verification Suite

```bash
docker build -t mq-benchmarker:0.7.3 .
./verify-hardening.sh mq-benchmarker:0.7.3
```

`verify-hardening.sh` verifies fail-fast default-password rejection, launches an ephemeral `--read-only` / `--cap-drop=ALL` container, and validates Distroless shell absence, `65532:65532` execution, `/app/sbom.cdx.json`, HTTP security headers, CSRF rotation, locked driver plugin APIs, stored credential binding, SSRF/transport blocking, and `/data/audit.log` NDJSON formatting.

---

## Broker & Protocol Roadmap

- [x] **Apache Artemis & Red Hat AMQ Broker** — Native CORE & AMQP 1.0 (with HA/Failover, Custom JMS Headers & XSD Envelopes)
- [x] **Stepped Benchmarks, Open-Loop Pacing & Reporting** — Automated concurrency sweeps, saturation knee detection, `p50` / `p95` / `p99` / `p99.9` percentiles, effective sync/async telemetry, side-by-side run comparison, and PNG/CSV/JSON exports
- [x] **Hardened Container & Supply-Chain Controls** — Distroless Java 25, Read-Only RootFS, Fail-Closed Defaults, Metadata Host Guard, Blocking Trivy Gates, CycloneDX SBOM, and SIEM NDJSON Audit Logging
- [ ] **Up Next (`v0.8.0`) — USL Scalability Modeling & Bottleneck Diagnostics:** Fitting Gunther's Universal Scalability Law across completed sweep steps in the Sweep Summary to estimate inter-step peak capacity and separate shared-resource queueing (`α` contention) from worker/transport thrashing (`β` coherency)
- [ ] **Up Next (`v0.8.0`) — Modular `BenchmarkDriver` Engine, `.p12` / CSR TLS & 4-Column Cockpit UI:** OpenWire, STOMP 1.2, MQTT 5.0, built-in PKCS#12 keystore/truststore & CSR management, and dual-rail 4-column layout with `Standard / Expert` mode
- [ ] **Apache ActiveMQ Classic** — OpenWire, AMQP 1.0 & STOMP
- [ ] **RabbitMQ** — AMQP 0-9-1, native AMQP 1.0 (RabbitMQ 4+), MQTT & STOMP
- [ ] **LavinMQ** — AMQP 0-9-1 & MQTT
- [ ] **NATS** — NATS Core (in-memory) & JetStream (persistent streams)
- [ ] **IBM MQ** — Native MQI (`SVRCONN` channel support) & AMQP 1.0
- [ ] **Distributed Multi-Node Orchestration** — Coordinated multi-worker runs to scale beyond single-host NIC limits

---

## Editions: Community vs. Enterprise

**MQ Benchmarker Community Edition** (this repository) is 100% open-source under the [Apache 2.0 License](LICENSE). It provides everything an individual engineer or integration architect needs for interactive broker capacity sizing, saturation discovery, and HA/failover verification—backed by hardened rootless container defaults out of the box.

For organizations requiring multi-team governance, automated CI/CD quality gates, or multi-node load generation, **Prospectum ICT B.V.** offers **MQ Benchmarker Enterprise**:

| Capability | Community Edition (Apache 2.0) | Enterprise Edition (Commercial) |
| :--- | :--- | :--- |
| **Deployment & Scale** | Single-node container (`1..1,000` worker threads) | **Distributed multi-node worker clusters** (`100k+ msg/s`) |
| **Access & Governance** | Local single-admin authentication & AES-256-GCM vault | **OIDC / SAML2 SSO** (Entra ID, Keycloak, Okta), **RBAC** per DTAP environment & API tokens |
| **Automation & CI/CD** | Interactive Web UI & reusable JSON test sets | **Headless REST / CLI runner**, scheduled sweeps & automated CI/CD latency regression gates |
| **Protocols & Brokers** | Apache Artemis (`CORE`) & standard `AMQP 1.0` | **Proprietary connectors** (IBM MQ native, TIBCO EMS, Solace) & automated Vault / PKCS#11 mTLS rotation |
| **Observability & Storage** | Local `/data` persistence, NDJSON `audit.log` & 3-run comparison | **PostgreSQL run history**, long-term baseline trending, **OpenTelemetry / Prometheus** exporters & SIEM webhooks |
| **Compliance & Support** | PNG / CSV / JSON evidence export & GitHub community support | **Signed PDF Executive & DORA Resilience Reports** (SLA pass/fail) & commercial SLA support |

Interested in **MQ Benchmarker Enterprise**, early access pilots, or dedicated broker performance assessments? Visit **[mqbenchmarker.com](https://mqbenchmarker.com)** or contact **`enterprise@mqbenchmarker.com`**.

---

## Community, Support & Contact

- **Questions, Ideas & Roadmap:** Join the conversation in [GitHub Discussions](https://github.com/prospectum-ict/mq-benchmarker/discussions).
- **Bug Reports & Feature Requests:** Open a structured report via [GitHub Issues](https://github.com/prospectum-ict/mq-benchmarker/issues).
- **Contributing & Code of Conduct:** Read the [Contributing Guide](.github/CONTRIBUTING.md) and [Code of Conduct](.github/CODE_OF_CONDUCT.md), or reach the maintainers at **`community@mqbenchmarker.com`**.
- **Security Vulnerabilities:** **Do not open a public issue.** Report suspected vulnerabilities privately via [GitHub Private Vulnerability Reporting](https://github.com/prospectum-ict/mq-benchmarker/security/advisories/new) or email **`security@mqbenchmarker.com`** (see [SECURITY.md](SECURITY.md)).
- **Enterprise & Commercial Inquiries:** Email **`enterprise@mqbenchmarker.com`** or visit [prospectum-ict.nl/en/](https://prospectum-ict.nl/en/).

## License

Copyright © [Prospectum ICT B.V.](https://prospectum-ict.nl/en/) Licensed under the [Apache License, Version 2.0](LICENSE).
