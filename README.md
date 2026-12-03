# MQ Benchmarker

[![Release](https://img.shields.io/github/v/release/prospectum-ict/mq-benchmarker?logo=github)](https://github.com/prospectum-ict/mq-benchmarker/releases)
[![Container](https://img.shields.io/badge/ghcr.io-prospectum--ict%2Fmq--benchmarker-0090c3?logo=docker)](https://github.com/prospectum-ict/mq-benchmarker/pkgs/container/mq-benchmarker)
[![Java](https://img.shields.io/badge/Java-25_LTS-orange?logo=openjdk)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.2-6db33f?logo=springboot)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

Lightweight, containerized load and throughput benchmarker for enterprise message brokers, developed and maintained by [Prospectum-ICT B.V.](https://prospectum-ict.nl)

---

## Key Features

- **Multi-Protocol Messaging:** Native support for **Apache Artemis** and **Red Hat AMQ Broker** over both **CORE** (`artemis-jakarta-client`) and **AMQP 1.0** (`qpid-jms-client`), backed by high-throughput JMS connection pooling (`pooled-jms`).
- **Flexible Topologies:** Execute tests as `SENDER`, `RECEIVER`, `REQUESTER`, `RESPONDER`, or `BOTH` across dynamically indexed queue patterns (`benchmark.q.{n}` and `benchmark.q.{n}.REPLY`).
- **Live Telemetry & Console:** Real-time message counters, throughput rates (`msg/s`), remaining test duration, and color-coded live execution logs in a responsive dark-mode web UI.
- **Encrypted Persistent Profiles:** Manage reusable **Auth Profiles** and **Broker Profiles** in a dedicated **Settings** view. Configurations are persisted atomically to `/data/benchmarker-config.json` with **AES-256-GCM** password encryption at rest—stored passwords are never sent back to the browser.
- **Hardened Rootless Container:** Built on **Java 25 LTS** and **Spring Boot 4.2**, protected by strict **CSP** (`script-src 'self'`) and **CSRF** tokens, packaged in a shell-less **Google Distroless** image (`gcr.io/distroless/java25-debian13:nonroot`, UID/GID `65532`), and continuously scanned with **Trivy**.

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
  ghcr.io/prospectum-ict/mq-benchmarker:0.5.0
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
  ghcr.io/prospectum-ict/mq-benchmarker:0.5.0
```

If your organization prefers mounting a specific host directory instead of a named volume, append `:Z,U` so Podman maps directory ownership to the container's rootless `nonroot` user (`65532:65532`):

```bash
podman run -d --name mq-benchmarker \
  -p 8080:8080 \
  -v /opt/mqbench/data:/data:Z,U \
  -e APP_ADMIN_USER=mqbench \
  -e APP_ADMIN_PASS="change-me-immediately" \
  -e APP_MASTER_KEY="replace-with-strong-passphrase" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.5.0
```

### Docker Compose / Podman Compose

```yaml
services:
  mq-benchmarker:
    image: ghcr.io/prospectum-ict/mq-benchmarker:0.5.0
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
3. **Automatic Upgrade Migration:** Legacy `v0.4.x` `benchmarker-config.json` files are automatically migrated to `schemaVersion: 2` with encrypted credentials on startup.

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
- **Apache Maven 3.9+**

### Local Development

```bash
mvn spring-boot:run
```

Navigate to `http://localhost:8080` (default local login: `admin` / `benchmark`). Local profiles and `.master.key` are written to `./data/` (git-ignored).

### Package JAR & Build Container Image

```bash
mvn clean package
docker build -t mq-benchmarker:0.5.0 .
```

---

## Broker & Protocol Roadmap

- [x] **Apache Artemis & Red Hat AMQ Broker** — Native CORE & AMQP 1.0
- [ ] **Additional Shared Protocols** — OpenWire, MQTT 3.1.1 / 5.0, STOMP 1.2, and AMQP 0-9-1
- [ ] **Apache ActiveMQ** — OpenWire, AMQP 1.0 & STOMP
- [ ] **RabbitMQ** — AMQP 0-9-1, native AMQP 1.0 (RabbitMQ 4+), MQTT & STOMP
- [ ] **LavinMQ** — AMQP 0-9-1 & MQTT
- [ ] **NATS** — NATS Core (in-memory) & JetStream (persistent streams)
- [ ] **IBM MQ** — Native MQI (`SVRCONN` channel support) & AMQP 1.0
- [ ] **Enterprise Multi-User SSO** — Native OIDC / ADFS integration with role-based access

---

## License

Copyright © [Prospectum-ICT B.V.](https://prospectum-ict.nl) Licensed under the [Apache License, Version 2.0](LICENSE).
