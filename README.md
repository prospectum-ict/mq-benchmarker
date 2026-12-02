# 🚀 MQ Benchmarker

A lightweight, multi-protocol benchmark tool for MQ Brokers *(currently supporting Apache ActiveMQ Artemis, with additional brokers planned)*. Designed to stress-test your messaging infrastructure and pinpoint bottlenecks via an intuitive web dashboard. Combine with Prometheus and Grafana (or similar observability stacks) for deep broker-side metrics analysis.

## ✨ Features

- **Multi-Protocol:** Supports both native Artemis CORE and the open AMQP 1.0 standard out-of-the-box.
- **Web Dashboard:** No command-line hassle. Manage, monitor, and troubleshoot your benchmark live from your browser with a built-in terminal.
- **Enterprise Messaging Patterns:** Test with `SENDER`, `RECEIVER`, `BOTH`, or simulate backend traffic using `REQUESTER`/`RESPONDER` patterns *(in development)*.
- **Master/Worker Architecture:** Scale horizontally to thousands of threads via distributed worker nodes *(in development)*.

## 📦 Quick Start (Podman & Docker)

Start the benchmarker with **Podman** (or replace `podman` with `docker`):

```bash
podman run -d \
  --name mq-benchmarker \
  -p 8080:8080 \
  --cpus="2.0" \
  -m 2g \
  -e JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0" \
  ghcr.io/prospectum-ict/mq-benchmarker:0.4.0
```

Open your browser and navigate to [http://localhost:8080](http://localhost:8080).  
*(Default credentials: `admin` / `benchmark`)*

## ⚙️ Advanced Tuning (Java JVM)

When generating high message loads, always constrain container resources as shown in the Quick Start example to prevent Out-Of-Memory (OOM) issues on the host. Setting `JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"` alongside `-m 2g` ensures the JVM heap stays cleanly within container memory limits.

## 🗺️ Roadmap

- Persist and manage saved broker connection profiles
- 1-way and 2-way TLS (mTLS) support including keystore/truststore management
- Custom message headers for benchmark payloads
- Support for additional MQ brokers

## 🏢 About the Author

This open-source project is developed and maintained by **[Prospectum-ICT](https://prospectum-ict.nl)**.  
We specialize in Enterprise Integration, Middleware, and robust Message Queue architectures. Need help with your messaging infrastructure? Feel free to reach out!

## 📄 License

Licensed under the terms specified in [LICENSE](LICENSE) — Copyright © 2026 Prospectum-ICT B.V.

Apache, ActiveMQ, and Artemis are trademarks of the Apache Software Foundation.
