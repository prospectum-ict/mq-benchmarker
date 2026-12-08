# MQ Benchmarker

[![Release](https://img.shields.io/github/v/release/prospectum-ict/mq-benchmarker?logo=github)](https://github.com/prospectum-ict/mq-benchmarker/releases)
[![Container](https://img.shields.io/badge/ghcr.io-prospectum--ict%2Fmq--benchmarker-0090c3?logo=docker)](https://github.com/prospectum-ict/mq-benchmarker/pkgs/container/mq-benchmarker)
[![Java](https://img.shields.io/badge/Java-25_LTS-orange?logo=openjdk)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.2-6db33f?logo=springboot)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**MQ Benchmarker** is a self-contained, enterprise-grade performance analytics and load-testing web application for enterprise message brokers, built with **Java 25 LTS** and **Spring Boot 4.2**.

Designed for integration architects, platform engineers, and middleware teams, MQ Benchmarker combines high-throughput pooled traffic generation with real-world enterprise testing needs: **live client URI options**, **active HA/failover recovery**, **reusable JMS headers**, and **strict XSD-validated XML message envelopes**.

![MQ Benchmarker — Live Throughput, Failover & Telemetry](docs/screenshots/benchmark-running.png)

| XML / XSD Message Envelope | Custom & Org Default Headers | HA / Failover & Client URI Options |
| :---: | :---: | :---: |
| ![XML / XSD Envelope](docs/screenshots/xsd-envelope-modal.png) | ![Custom JMS Headers](docs/screenshots/custom-headers-modal.png) | ![HA & Client URI Options](docs/screenshots/ha-uri-options-modal.png) |

---

## Key Features

- **Multi-Protocol Messaging:** Native support for **Apache Artemis** and **Red Hat AMQ Broker** over both **CORE** (`artemis-jakarta-client`) and **AMQP 1.0** (`qpid-jms-client`), backed by high-throughput JMS connection pooling (`pooled-jms`).
- **Flexible Topologies:** Execute tests as `SENDER`, `RECEIVER`, `REQUESTER`, `RESPONDER`, or `BOTH` across dynamically indexed queue patterns (`benchmark.q.{n}` and `benchmark.q.{n}.REPLY`).
- **Live Client URI Builder & Fault-Tolerant HA/Failover:** Full-width real-time **Effective URI** bar with automatic secret masking, multi-node cluster/failover URI generation, 12 curated URI parameters, and resilient worker recovery (`RECONNECTING` state with exponential backoff) that absorbs broker failover windows without aborting the run.
- **Custom & Organization Default JMS Headers:** Define reusable default JMS properties (such as `messageId`, `conversationId`, `traceparent`, or `tenant_id`) in **Settings**, with non-destructive per-run overrides on the **Benchmark** view and zero-regex dynamic placeholders.
- **XML / XSD Message Envelope Engine:** Upload or paste any `.xsd` schema (XXE-hardened) to generate strictly valid XML payloads (`TextMessage` or UTF-8 `BytesMessage`) at high throughput, including XML-to-JMS property mirroring, automatic payload byte-size padding, and live in-browser XSD validation.
- **Live Telemetry & Console:** Real-time message counters, throughput rates (`msg/s`), connection recovery status, remaining test duration, and color-coded live execution logs in a responsive dark-mode web UI.
- **Encrypted Persistent Profiles:** Manage reusable **Auth Profiles**, **Broker Profiles** (including per-profile HA & URI options), **Organization Default Headers**, and **XSD Envelopes** persisted atomically to `/data/benchmarker-config.json` with **AES-256-GCM** password encryption at rest—stored passwords are never sent back to the browser.
- **Hardened Rootless Container:** Built on **Java 25 LTS** and **Spring Boot 4.2**, protected by strict **CSP** (`script-src 'self'`), **XXE** protections, and **CSRF** tokens, packaged in a shell-less **Google Distroless** image (`gcr.io/distroless/java25-debian13:nonroot`, UID/GID `65532`), and continuously scanned with **Trivy**.

---

## Quick Start

### Docker

```bash
docker volume create mqbench-data

docker run -d --name mq-benchmarker \
  -p 8080:8080 \
  -v mqbench-data:/data \
  -e APP_ADMIN_USER=admin \
  -e APP_ADMIN_PASS="change-me-immediately" \
  -e APP_MASTER_KEY="replace-with-strong-passphrase" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.6.0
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
  -e APP_ADMIN_PASS="change-me-immediately" \
  -e APP_MASTER_KEY="replace-with-strong-passphrase" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.6.0
```

If your organization prefers mounting a specific host directory instead of a named volume, append `:Z,U` so Podman maps directory ownership to the container's rootless `nonroot` user (`65532:65532`):

```bash
podman run -d --name mq-benchmarker \
  -p 8080:8080 \
  -v /opt/mqbench/data:/data:Z,U \
  -e APP_ADMIN_USER=mqbench \
  -e APP_ADMIN_PASS="change-me-immediately" \
  -e APP_MASTER_KEY="replace-with-strong-passphrase" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.6.0
```

### Docker Compose / Podman Compose

```yaml
services:
  mq-benchmarker:
    image: ghcr.io/prospectum-ict/mq-benchmarker:0.6.0
    container_name: mq-benchmarker
    ports:
      - "8080:8080"
    environment:
      APP_ADMIN_USER: "mqbench"
      APP_ADMIN_PASS: "change-me-immediately"
      APP_MASTER_KEY: "replace-with-strong-passphrase"
    volumes:
      - mqbench-data:/data
    restart: unless-stopped

volumes:
  mqbench-data:
```

---

## Benchmarking Roles & Parameters

| Role | Description |
| :--- | :--- |
| `SENDER` | Publishes messages across target queues (`benchmark.q.{n}`) using configurable producer threads. |
| `RECEIVER` | Drains messages from target queues using configurable consumer threads. |
| `REQUESTER` | Sends request messages and awaits correlated responses on `benchmark.q.{n}.REPLY`. |
| `RESPONDER` | Listens on request queues and echoes responses to the message's `JMSReplyTo` destination. |
| `BOTH` | Runs concurrent producers and consumers simultaneously for end-to-end broker throughput testing. |

**Configurable workload controls:**
- **Queue Sharding:** Use `{n}` in queue patterns (e.g., `benchmark.q.{n}` with `Queues = 4` expands to `benchmark.q.1` .. `benchmark.q.4`).
- **Concurrency:** Independent settings for pooled `Max Connections`, `Producer Threads`, and `Consumer Threads`.
- **Stop Conditions:** Stop automatically after a fixed number of messages (`After X Messages`) or a fixed duration (`After X Seconds`).
- **Delivery Semantics:** Choose `Persistent` vs. `Non-Persistent` delivery, `Transactional` (commit per message) vs. `Auto-Acknowledge`, custom payload sizes in bytes, and optional pre-run queue draining (`Purge Before Start`).

---

## HA / Failover & Client URI Options

MQ Benchmarker builds protocol-native client connection URIs in real time and displays the masked result in the full-width **Effective URI** bar before and during every test:

- **Artemis CORE:** Generates multi-node topologies `(tcp://node1:61616,tcp://node2:61616)?ha=true&reconnectAttempts=-1...` and validates heartbeat rules (warning automatically if `connectionTTL < 2 × clientFailureCheckPeriod` or if `confirmationWindowSize` is set without `reconnectAttempts`).
- **AMQP 1.0 (Qpid JMS):** Automatically translates HA and backoff settings into `failover:(amqp://node1:5672,amqp://node2:5672)?failover.maxReconnectAttempts=...` and wraps transport/AMQP flags cleanly under `failover.nested.*`.
- **Resilient Reconnect Windows:** During a live/backup switch or broker restart, producers and consumers enter a `RECONNECTING` state with exponential backoff and throttled console logging, automatically resuming traffic as soon as the broker connection recovers.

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
| `confirmationWindowSize` | CORE Client URI | `-1` (disabled) | `1048576` (1 MiB — enables transparent session reattachment) |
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
| `{{timestamp}}` | Headers & XSD | Millisecond-cached ISO-8601 UTC timestamp (`2026-12-08T10:15:30.123Z`) |
| `{{date}}` | Headers & XSD | ISO-8601 UTC date (`YYYY-MM-DD`) |
| `{{epochMs}}` | Headers & XSD | Unix epoch timestamp in milliseconds |
| `{{destination}}` | Headers & XSD | Resolved target queue name for the current worker (e.g., `benchmark.q.1`) |
| `{{payload}}` | XSD Envelope | Auto-pads the designated body element so total UTF-8 XML size matches **Payload Size** |

---

## Configuration & Secret Encryption

### Environment Variables

| Environment Variable | Spring Property | Default | Description |
| :--- | :--- | :--- | :--- |
| `SECURITY_ENABLED` | `app.security.enabled` | `true` | Enables web authentication. Set to `false` only behind an authenticating reverse proxy. |
| `APP_ADMIN_USER` | `app.security.username` | `admin` | Sign-in username (displayed in the top bar after login). |
| `APP_ADMIN_PASS` | `app.security.password` | `benchmark` | Sign-in password (**always override in non-local environments**). |
| `CONFIG_DIR` | `app.config.dir` | `/data` *(container)* / `./data` *(local)* | Directory where `benchmarker-config.json` is persisted. |
| `APP_MASTER_KEY` | `app.master.key` | *(auto-generated)* | Master passphrase used to encrypt stored broker passwords via AES-256-GCM. |
| `SPRING_CONFIG_ADDITIONAL_LOCATION` | — | — | Optional mount path (e.g., `file:/etc/mqbench/`) for an external `application.properties`. |
| `JAVA_TOOL_OPTIONS` | — | `-XX:MaxRAMPercentage=75.0` | JVM memory and runtime flags inside the container. |

### How Credential Encryption Works

Broker passwords saved under **Settings -> Auth Profiles** are encrypted at rest (`enc:v1:...`) using **AES-256-GCM** with a unique 96-bit IV per write:

1. **Production Mode (`APP_MASTER_KEY` set):** Derives a 256-bit AES key in memory using `PBKDF2WithHmacSHA256` (`210,000` iterations) and a random salt stored in `CONFIG_DIR/.master.salt`. No master key is written to disk, keeping volume backups and encryption secrets strictly separated (compatible with Docker/Podman Secrets and external vaults).
2. **Standalone Mode (`APP_MASTER_KEY` omitted):** Generates a local 256-bit AES key at `CONFIG_DIR/.master.key` (`0600` POSIX permissions on Linux) on first startup. As long as the `/data` volume remains attached across container upgrades, all profiles remain seamlessly decryptable.
3. **Automatic Upgrade Migration:** Legacy `v0.4.x` and `v0.5.x` `benchmarker-config.json` files are automatically migrated to `schemaVersion: 3` while preserving encrypted credentials on startup.

### Custom Mount Locations & Reverse Proxy Readiness

- **Custom Configuration Paths:** Override `CONFIG_DIR` (e.g., `-e CONFIG_DIR=/mnt/mqbench-config`) or mount an external `application.properties` via `-e SPRING_CONFIG_ADDITIONAL_LOCATION=file:/etc/mqbench/` to match your organization's storage layout without rebuilding the image.
- **Reverse Proxy & Enterprise SSO Readiness:** Forwarded headers (`X-Forwarded-Proto`, `X-Forwarded-For`) are supported out of the box for TLS-terminating proxies (NGINX, Traefik, HAProxy, OpenShift Routes). Session identity is dynamically served via `/api/me`, preparing the UI for upstream SSO gateways such as Vouch-Proxy, OAuth2-Proxy, or OIDC/ADFS.

---

## Health Checks

Unauthenticated liveness/readiness probes are exposed for container orchestrators:

- `GET /actuator/health` (and `/health`) — returns HTTP `200 OK` with `{"status":"UP"}`.

---

## Building & Running from Source

### Prerequisites

- **JDK 25 LTS** (e.g., Eclipse Temurin 25)
- **Apache Maven 3.9+** *(optional when using `./mvnw` or a multi-stage container build; convenient for fast local `mvn test` and `mvn spring-boot:run` cycles)*

### Local Development

```bash
mvn test
mvn spring-boot:run
```

*(Or use `./mvnw` / `.\mvnw.cmd` if Maven is not installed globally.)*

Navigate to `http://localhost:8080` (default local login: `admin` / `benchmark`). Local profiles and `.master.key` are written to `./data/` (git-ignored).

### Package JAR & Build Container Image

```bash
mvn clean package
docker build -t mq-benchmarker:0.6.0 .
```

---

## Broker & Protocol Roadmap

- [x] **Apache Artemis & Red Hat AMQ Broker** — Native CORE & AMQP 1.0 (with HA/Failover, Custom JMS Headers & XSD Envelopes)
- [ ] **Up Next (`v0.7.0`) — Modular `BenchmarkDriver` & Multi-Protocol P2P Coverage:** OpenWire, STOMP 1.2, and MQTT 5.0
- [ ] **Apache ActiveMQ Classic** — OpenWire, AMQP 1.0 & STOMP
- [ ] **RabbitMQ** — AMQP 0-9-1, native AMQP 1.0 (RabbitMQ 4+), MQTT & STOMP
- [ ] **LavinMQ** — AMQP 0-9-1 & MQTT
- [ ] **NATS** — NATS Core (in-memory) & JetStream (persistent streams)
- [ ] **IBM MQ** — Native MQI (`SVRCONN` channel support) & AMQP 1.0
- [ ] **Latency Histograms & Reporting** — Warmup phase, p50 / p99 / p99.9 percentiles, and exportable run reports
- [ ] **Distributed Multi-Node Orchestration** — Coordinated multi-worker runs to scale beyond single-host NIC limits

---

## License

Copyright © [Prospectum-ICT B.V.](https://prospectum-ict.nl) Licensed under the [Apache License, Version 2.0](LICENSE).
