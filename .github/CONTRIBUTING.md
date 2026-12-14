# Contributing to MQ Benchmarker

Thank you for your interest in contributing to **MQ Benchmarker**! Whether you are reporting a bug, improving documentation, tuning high-throughput worker paths, or sharing real-world broker test scenarios, community feedback helps keep benchmarks accurate and reproducible.

---

## Where to Start

- **Questions, Ideas & Roadmap:** Start in [GitHub Discussions](https://github.com/prospectum-ict/mq-benchmarker/discussions) to ask questions, propose benchmark scenarios, or weigh in on the roadmap.
- **Bug Reports:** Open a [GitHub Issue](https://github.com/prospectum-ict/mq-benchmarker/issues) with clear reproduction steps, broker version, protocol (`CORE`, `AMQP 1.0`, etc.), and container runtime details.
- **Security Vulnerabilities:** **Do not open a public issue or Pull Request.** Report suspected vulnerabilities privately via `security@mqbenchmarker.com` or follow the instructions in [`SECURITY.md`](/SECURITY.md).

---

## Feature Proposals & Open-Core Scope

MQ Benchmarker is maintained by **Prospectum-ICT** as an **Apache 2.0** open-source core alongside a commercial **Enterprise Edition** roadmap.

- **Small improvements** — bug fixes, test coverage, latency accuracy improvements, and documentation updates — can be submitted directly as a Pull Request.
- **New features, broker drivers, or architectural changes** — please open a topic in [GitHub Discussions](https://github.com/prospectum-ict/mq-benchmarker/discussions) **before** writing code. This avoids duplicated effort and ensures your proposal aligns with the open-source core scope.

---

## Local Development Setup

### Prerequisites

- **Java 25 LTS** (JDK 25)
- **Docker** or **rootless Podman** (for local broker testing and container verification)
- No global Maven installation is required — always use the included Maven Wrapper (`./mvnw` or `mvnw.cmd`).

### Build & Run Tests

Run the full build and verification suite from the repository root:

```bash
./mvnw clean verify
```

### Start a Local Test Broker

When running MQ Benchmarker locally from your IDE or via `./mvnw spring-boot:run` on port `8080`, start a standalone **Apache Artemis** broker exposing `61616` (`CORE`), `5672` (`AMQP 1.0`), and `8161` (Web Console):

```bash
docker run -d --rm --name artemis-dev \
  -e ARTEMIS_USER=artemis \
  -e ARTEMIS_PASSWORD=artemis \
  -p 61616:61616 -p 5672:5672 -p 8161:8161 \
  apache/artemis:latest-alpine
```

The built-in **Local Artemis (CORE)** (`tcp://localhost:61616`) and **Local Artemis (AMQP 1.0)** (`amqp://localhost:5672`) profiles connect out of the box with `artemis` / `artemis`.

*(Note: [`docker-compose.demo.yml`](/docker-compose.demo.yml) is intended for end-to-end container sandbox testing and already binds host port `8080`.)*

---

## Engineering & Security Standards

MQ Benchmarker is built for regulated enterprise environments. All contributions must preserve our runtime and security invariants:

1. **Hot-Path Discipline:** Avoid unnecessary object allocations, regex evaluation, or lock contention inside message producer/consumer measurement loops so microsecond latency (`p50`–`p99.9`) remains accurate.
2. **Zero-Trust & Input Hardening:** Maintain strict URI/SSRF validation (`BrokerHostGuard`), canonical path traversal checks on `/data` and driver directories, XXE-hardened XML/XSD parsing, and secret masking across logs, error responses, and exports.
3. **Rootless & Read-Only Container Compatibility:** Assume the application runs as non-root (`UID/GID 65532`) on a `--read-only` root filesystem with `--cap-drop=ALL` and `no-new-privileges`. Persistent data may only be written under `/data` (and ephemeral scratch files under `/tmp` when strictly necessary).
4. **Minimal Dependency Footprint:** Do not add new third-party runtime dependencies without prior discussion, keeping our CycloneDX SBOM compact and vulnerability scans clean.

---

## Submitting a Pull Request

1. Fork the repository and create a focused branch from `main` (e.g., `fix/amqp-failover-escaping` or `docs/podman-quickstart`).
2. Add or update unit/integration tests covering your changes.
3. Run `./mvnw clean verify` locally and ensure all checks pass.
4. Keep commits clean and atomic, and explain **what** changed and **why** in the Pull Request description.

---

## License & Code of Conduct

- **License (Inbound = Outbound):** By submitting a Pull Request or patch, you confirm that you have the right to submit the contribution and agree that it is licensed under the [Apache License, Version 2.0](/LICENSE) (per Section 5, *Submission of Contributions*).
- **Code of Conduct:** Participation in this project is governed by our [Code of Conduct](CODE_OF_CONDUCT.md). For community questions or conduct concerns, contact `community@mqbenchmarker.com`.
