# Security Policy & Hardening Guide

**MQ Benchmarker** is developed and maintained by **Prospectum ICT B.V.** under the Apache License 2.0. Because load and failover benchmarking tools intentionally generate high-throughput network traffic, safe-by-default configuration, abuse prevention, and supply-chain transparency are core architectural requirements.

---

## Supported Versions

Security patches are released for the latest release on the active minor track:

| Version | Supported | Java Baseline | Runtime Base Image |
| :--- | :--- | :--- | :--- |
| `0.7.2+` | Yes | Java 25 LTS | `gcr.io/distroless/java25-debian13:nonroot` |
| `< 0.7.2` | No | — | Upgrade to `0.7.2` or newer |

---

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

* **Preferred:** Use [GitHub Private Vulnerability Reporting](https://github.com/prospectum-ict/mq-benchmarker/security/advisories/new) on this repository.
* **Email:** Send a report to **`security@mqbenchmarker.com`** including affected version, reproduction steps, and impact assessment.

We aim to acknowledge reports within **2 business days** and provide a remediation timeline or patch within **14 days** for critical/high-severity findings.

---

## Built-In Security Controls (Supporting NIS2, DORA & EU CRA Controls)

MQ Benchmarker includes technical controls designed to help regulated enterprise teams support internal governance, operational resilience, and supply-chain obligations under **NIS2**, **DORA**, and the **EU Cyber Resilience Act (CRA)**. Regulatory compliance always depends on your organization's broader deployment architecture, secret management, and network segmentation.

### 1. Distroless, Non-Root & Read-Only Container Runtime
* **No Shell or Package Manager:** The runtime image uses Google Distroless (`gcr.io/distroless/java25-debian13:nonroot`), eliminating `/bin/sh`, `apt`, `curl`, and OS-level post-exploitation utilities.
* **Unprivileged Execution:** Runs explicitly as numeric `UID:GID 65532:65532`, compatible out of the box with Kubernetes `PodSecurity` (`restricted`) and OpenShift `restricted-v2` SCCs.
* **Immutable Application Binaries:** `/app/app.jar` and `/app/sbom.cdx.json` are owned by `root:root` (`0:0`) with `0444` read-only permissions. Only `/data` (configuration, reports, and `audit.log`) and `/tmp` require write access.

### 2. Fail-Closed Authentication, Proxy Hygiene & Browser Hardening
* **Fail-Fast Default Password Rejection:** When web authentication is enabled (`APP_SECURITY_ENABLED=true`, default), startup aborts immediately if `APP_SECURITY_PASSWORD` (or `APP_ADMIN_PASS`) is unset, shorter than 12 characters, equal to the username, or set to a known default/placeholder (`benchmark`, `admin`, `change-me-immediately`, etc.). Local sandbox evaluation requires an explicit opt-in via `APP_ALLOW_INSECURE_DEFAULTS=true`.
* **Sign-In Brute-Force Throttling:** `POST /login` enforces a memory-bounded per-IP rate limiter (`APP_LOGIN_MAX_ATTEMPTS=5` within `APP_LOGIN_WINDOW_SECONDS=60`), rejecting excess attempts with HTTP `429 Too Many Requests` (`Retry-After`) before `BCrypt` evaluation and emitting a `UI_LOGIN` `RATE_LIMITED` audit record.
* **Untrusted Forwarded Headers by Default:** `FORWARDED_HEADERS_STRATEGY` defaults to `none` so clients connecting directly to port `8080` cannot spoof `X-Forwarded-For` or `X-Forwarded-Proto` to falsify `audit.log` IPs or bypass login rate limiting. Enable `framework` **only** when the container sits behind a trusted reverse proxy that strips or overwrites client-supplied `X-Forwarded-*` headers.
* **Locked Dynamic Driver Loading:** External runtime JAR plugin management (`/api/drivers/**`) is locked by default (`APP_DRIVERS_LOCKED=true`) in `v0.7.x` while `BenchmarkEngine` executes built-in drivers directly, and mutation routes are denied at the filter chain even when `APP_SECURITY_ENABLED=false`.
* **CSRF, Cookies & Security Headers:** Enforces CSRF token rotation alongside `HttpOnly` and `SameSite=Strict` session cookies (`COOKIE_SECURE=true` for HTTPS deployments), strict `Content-Security-Policy` (`default-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'`), `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `Cross-Origin-Opener-Policy: same-origin`, and `Cross-Origin-Resource-Policy: same-origin`.
* **Zero Information Leakage & Safe DOM Rendering:** Stacktraces, exception class names, binding details, and internal Actuator health components are suppressed on HTTP responses. Frontend modules render untrusted text via `textContent` / `createElement` without external CDN dependencies.

### 3. Secrets at Rest, Key Separation & Strict Credential Binding
* **External Master Key Mode (`APP_MASTER_KEY` configured — recommended for shared/production use):** Broker passwords saved in Auth Profiles are encrypted at rest (`enc:v1:...`) using **AES-256-GCM** with a unique 96-bit `SecureRandom` IV per write and a 256-bit key derived in memory via **PBKDF2-HMAC-SHA256** (`210,000` iterations) plus a random salt in `/data/.master.salt`. Keeping `APP_MASTER_KEY` in your platform secret store separates volume backups from decryption material. If `APP_MASTER_KEY` does not match the encrypted file, decryption fails explicitly with HTTP `409 Conflict` rather than silently returning an empty password.
* **Standalone Local Key Mode (`APP_MASTER_KEY` omitted):** For single-user evaluation, MQ Benchmarker generates `/data/.master.key` (`0600` POSIX permissions) and emits a `LOCAL_VOLUME_MASTER_KEY` warning at startup. **Important limitation:** because `.master.key` resides on the same `/data` volume as `benchmarker-config.json`, this mode prevents credential exposure through the Web UI, REST responses, and logs, but **does not** protect secrets against an actor who obtains read access to the entire `/data` volume. Note also that `docker-compose.demo.yml` uses fixed sandbox credentials bound strictly to `127.0.0.1` and must never be used outside local evaluation.
* **Strict Profile-to-Endpoint Credential Binding:** Stored encrypted credentials (`authProfileId`) are decrypted **only** when executing against a saved `BrokerProfile` to which that `AuthProfile` is linked, using that profile's saved `brokerUrl`, `protocol`, and `additionalNodes` without ad-hoc TLS verification downgrades (`verifyHost=false`). Ad-hoc custom broker URLs only use credentials explicitly supplied in the request itself.
* **Corruption Quarantine & Data-Loss Prevention:** If `benchmarker-config.json` or `test-sets.json` cannot be parsed on startup or read, MQ Benchmarker creates a forensic copy (`*.corrupt-<timestamp>`), leaves the original file untouched, and locks write operations (`HTTP 409 Conflict`) instead of overwriting existing profiles with defaults.
* **Safe Destructive Defaults:** Pre-run queue draining (`purgeQueues`) defaults strictly to `false` across the backend API, Web UI, and imported Test Sets.

### 4. XML / XSD Lockdown & Scope of `BrokerHostGuard`
* **XXE Lockdown:** User-supplied XSD schemas are parsed and validated with `FEATURE_SECURE_PROCESSING`, `disallow-doctype-decl=true`, external general/parameter entities disabled, `ACCESS_EXTERNAL_DTD=""`, `ACCESS_EXTERNAL_SCHEMA=""`, a 512 KB schema cap, and bounded tree depth.
* **What `BrokerHostGuard` Enforces:**
  * Restricts transport schemes strictly to `tcp`, `ssl`, `amqp`, and `amqps` across primary and composite failover URIs (blocking `vm://`, `jgroups://`, `http://`, nested query URIs, `#` fragments, and `@` userinfo).
  * Blocks wildcard (`0.0.0.0`, `::`), multicast, link-local (`169.254.0.0/16`, `fe80::/10`), and cloud metadata/fabric endpoints including AWS/GCP/Azure IMDS (`169.254.169.254`, `fd00:ec2::254`), Azure WireServer (`168.63.129.16`), Oracle Cloud IMDS (`192.0.0.192`), and Alibaba Cloud IMDS (`100.100.100.200`) across standard, decimal, hex, IPv6-mapped (`::ffff:0:0/96`), and NAT64 (`64:ff9b::/96`) representations.
  * Requires DNS hostnames to resolve at benchmark start (`APP_SECURITY_REQUIRE_RESOLVABLE_HOST=true`) and enforces a minimum 30-second JVM positive DNS cache TTL (`networkaddress.cache.ttl=30`) to narrow `TTL=0` DNS-rebinding windows while preserving TLS SNI hostname verification.
* **Boundaries & Network-Layer Responsibilities (`BrokerHostGuard` is not a firewall replacement):**
  * Loopback (`127.0.0.0/8`, `::1`) and private enterprise networks (RFC 1918 / IPv6 ULA) are **permitted by default** so the tool can test internal message brokers. You can block them via `APP_SECURITY_BLOCK_LOOPBACK=true` and `APP_SECURITY_BLOCK_PRIVATE_NETWORKS=true`.
  * Because underlying JMS client drivers open and reconnect TCP sockets independently over long-running tests, complete immunity against DNS rebinding across cache expiry and strict DTAP environment separation **must** be enforced via container/cluster egress controls (such as the Kubernetes `NetworkPolicy` below).

### 5. SIEM Audit Trail, Verified Release Pipeline & CycloneDX SBOM
* **Structured NDJSON Audit Logging:** `SECURITY_AUDIT` writes single-line RFC 8259 JSON records to `stdout` and rotating `/data/audit.log` files (`250 MB` total cap) for login successes, failures, rate-limit lockouts, posture warnings, profile changes, and benchmark starts/stops.
* **Single-Build Verified Container Releases:** CI and release workflows build the container image once, run `./verify-hardening.sh`, enforce a blocking Trivy gate (`CRITICAL` and `HIGH` CVEs fail the build via `exit-code: '1'`), and push the exact verified image ID without rebuilding.
* **Embedded CycloneDX SBOM:** Every build embeds a runtime-scoped CycloneDX SBOM inside `/app/sbom.cdx.json` (and `META-INF/sbom/application.cdx.json`) and attaches the SBOM + SHA-256 digest to each GitHub Release.

---

## Recommended Hardened Deployment

### Docker Compose / Rootless Podman

```yaml
services:
  mq-benchmarker:
    image: ghcr.io/prospectum-ict/mq-benchmarker:0.7.2
    read_only: true
    tmpfs:
      - /tmp:rw,noexec,nosuid,size=64m
    cap_drop:
      - ALL
    security_opt:
      - no-new-privileges:true
    environment:
      APP_SECURITY_USERNAME: "bench-admin"
      APP_SECURITY_PASSWORD: "${APP_SECURITY_PASSWORD:?Set a strong password (>= 16 chars)}"
      APP_MASTER_KEY: "${APP_MASTER_KEY:?Set an external master encryption secret}"
      COOKIE_SECURE: "true"
      # Safe default is 'none'. Set to 'framework' ONLY behind a trusted TLS reverse proxy:
      FORWARDED_HEADERS_STRATEGY: "none"
    volumes:
      - mqbench_data:/data
    ports:
      - "127.0.0.1:8080:8080"

volumes:
  mqbench_data:
```

## Environment Isolation via Kubernetes NetworkPolicy (DTAP)

In shared Kubernetes or OpenShift clusters, enforce environment separation at the network layer so a benchmarker instance in an acceptance/performance namespace can never reach production message brokers:

```yaml
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: mq-benchmarker-egress-lockdown
  namespace: messaging-bench
spec:
  podSelector:
    matchLabels:
      app.kubernetes.io/name: mq-benchmarker
  policyTypes:
    - Egress
  egress:
    # Allow DNS resolution via kube-dns / CoreDNS
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: kube-system
      ports:
        - protocol: UDP
          port: 53
        - protocol: TCP
          port: 53
    # Allow broker traffic ONLY to the designated test/acceptance messaging namespace
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: messaging-acc
      ports:
        - protocol: TCP
          port: 61616   # Artemis / AMQ CORE
        - protocol: TCP
          port: 61617   # Artemis / AMQ CORE TLS
        - protocol: TCP
          port: 5672    # AMQP 1.0
        - protocol: TCP
          port: 5671    # AMQP 1.0 TLS
```
