# Security Policy & Hardening Guide

**MQ Benchmarker** is developed and maintained by **Prospectum-ICT B.V.** under the Apache License 2.0. Because load and failover benchmarking tools intentionally generate high-throughput network traffic, security, abuse prevention, and supply-chain transparency are first-class architectural requirements.

---

## Supported Versions

Security patches are released for the latest minor release line:

| Version | Supported | Java Baseline | Runtime Base Image |
| :--- | :--- | :--- | :--- |
| `0.7.x` | Yes | Java 25 LTS | `gcr.io/distroless/java25-debian13:nonroot` |
| `< 0.7.0` | No | — | Upgrade to `0.7.x` |

---

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

* **Preferred:** Use [GitHub Private Vulnerability Reporting](https://github.com/prospectum-ict/mq-benchmarker/security/advisories/new) on this repository.
* **Email:** Send a report to **security@prospectum-ict.nl** including affected version, reproduction steps, and impact assessment.

We aim to acknowledge reports within **2 business days** and provide a remediation timeline or patch within **14 days** for critical/high-severity findings.

---

## Built-In Security Controls (NIS2 / DORA / EU CRA Alignment)

### 1. Distroless, Non-Root & Read-Only Container Runtime
* **No Shell or Package Manager:** The runtime image uses Google Distroless (`gcr.io/distroless/java25-debian13:nonroot`), eliminating `/bin/sh`, `apt`, `curl`, and OS-level post-exploitation tooling.
* **Unprivileged Execution:** Runs explicitly as numeric `UID:GID 65532:65532`, satisfying Kubernetes `PodSecurity` (`restricted`) and OpenShift `restricted-v2` SCCs out of the box.
* **Immutable Application Binaries:** `/app/app.jar` and `/app/sbom.cdx.json` are owned by `root:root` (`0:0`) with `0444` read-only permissions. Only `/data` (configuration/reports) and `/tmp` require write access.

### 2. Web UI Authentication, Session & Browser Hardening
* **Authentication & RBAC:** Protected by Spring Security (`BCrypt` password hashing). Administrative driver endpoints (`/api/drivers/**`) require `ROLE_ADMIN`.
* **CSRF & Cookie Hardening:** Enforces CSRF protection alongside `HttpOnly` and `SameSite=Strict` session cookies (`COOKIE_SECURE=true` supported for HTTPS deployments).
* **Strict HTTP Security Headers:** Enforces Content-Security-Policy (`default-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'`), `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `Cross-Origin-Opener-Policy: same-origin`, and `Cross-Origin-Resource-Policy: same-origin`.
* **Zero Information Leakage:** Stacktraces, exception class names, validation internals, and detailed Actuator health components are suppressed on all HTTP responses.
* **DOM-XSS Prevention:** Frontend views construct DOM trees exclusively via safe DOM APIs (`createElement`, `textContent`, `replaceChildren`) with zero external CDN dependencies.

### 3. Secrets at Rest & Credential Redaction
* **AES-256-GCM Encryption at Rest:** Broker credentials saved in Auth Profiles are encrypted using **AES-256-GCM** with a unique 96-bit `SecureRandom` IV per secret. When `APP_MASTER_KEY` is supplied, keys are derived via **PBKDF2-HMAC-SHA256** (210,000 iterations).
* **Automatic URI & Log Masking:** Passwords and sensitive query parameters are stripped via `ConnectionUriBuilder.maskSecrets(...)` before URIs are written to UI logs, `stdout`, or persisted JSON run reports.

### 4. XML / XSD & SSRF Hygiene
* **XXE Lockdown:** User-supplied XSD schemas are parsed with `FEATURE_SECURE_PROCESSING`, `disallow-doctype-decl=true`, external general/parameter entities disabled, `ACCESS_EXTERNAL_DTD=""`, `ACCESS_EXTERNAL_SCHEMA=""`, a 512 KB size cap, and a strict tree-depth limit.
* **Zero-Config Transport & Metadata Guard:** `BrokerHostGuard` parses single and composite failover URIs before connection establishment, restricting schemes strictly to broker protocols (`tcp`, `ssl`, `amqp`, `amqps`) and blocking non-broker transports (`vm://`, `jgroups://`, `http://`) as well as cloud instance metadata / link-local / wildcard addresses (`169.254.0.0/16`, `100.100.100.200`, `fd00:ec2::254`, `0.0.0.0`), including decimal, hex, and IPv6-mapped representations.

### 5. SIEM Audit Trail & Software Bill of Materials (SBOM)
* **Structured JSON Audit Logging:** `SECURITY_AUDIT` emits RFC 8259-compliant single-line JSON events to `stdout` for authentication successes/failures, posture warnings, and benchmark lifecycle actions.
* **Embedded CycloneDX SBOM:** Every build embeds a CycloneDX SBOM inside the JAR (`META-INF/sbom/application.cdx.json`) and inside the container image at `/app/sbom.cdx.json` for automated vulnerability scanning (Trivy, Grype, Dependency-Track).

---

## Recommended Hardened Deployment

### Docker Compose / Rootless Podman

```yaml
services:
  mq-benchmarker:
    image: ghcr.io/prospectum-ict/mq-benchmarker:0.7.0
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
      # Set to 'none' if exposed directly without a trusted TLS reverse proxy in front:
      FORWARDED_HEADERS_STRATEGY: "framework"
    volumes:
      - mqbench_data:/data
    ports:
      - "8080:8080"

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
        - protocol: TCP
          port: 1414    # IBM MQ MQI
