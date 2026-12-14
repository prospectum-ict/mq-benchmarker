# Engineering Invariants — MQ Benchmarker

Every pull request, refactoring, and AI-assisted code change in this repository MUST satisfy all invariants below before merge.

## 1. Fail-Closed Security & Operational Defaults
- **No weak/default credentials at startup:** Startup must fail fast when authentication is enabled and credentials are unset, `< 12` characters, or equal to known defaults/placeholders, unless `APP_ALLOW_INSECURE_DEFAULTS=true` is explicitly configured for localhost demos.
- **No implicit trust in proxy headers:** `server.request.header.forwarded.strategy` must default to `none`. Never trust `X-Forwarded-*` unless explicitly opted in behind a trusted proxy.
- **Destructive operations default to `false`:** Queue purging (`purgeQueues`), unpinned JAR uploads, and incomplete/experimental runtime surfaces must default strictly to `false` / locked in the backend—never rely solely on UI dropdown defaults.
- **Unwired features stay locked:** Any subsystem not yet wired end-to-end into `BenchmarkEngine` (e.g., external driver plugins prior to `v0.8.0`) must be disabled/locked at the API and `SecurityFilterChain` level (including when `APP_SECURITY_ENABLED=false`) and must not ship placeholder checksums in classpath resources.

## 2. API-First Credential & Storage Integrity
- **Stored credentials bind to saved endpoints:** Decrypted passwords from `AuthProfile` records may only be used with their linked saved `BrokerProfile` (`brokerUrl`, `protocol`, `additionalNodes`) without ad-hoc TLS verification downgrades. Ad-hoc URLs may only use inline request credentials.
- **Never overwrite unreadable user data:** Parse failures on `benchmarker-config.json` or `test-sets.json` must create a deduplicated `*.corrupt-<timestamp>` forensic backup copy, keep the original file intact, and lock mutations with `ConfigurationCorruptException` (`HTTP 409 Conflict`).
- **Never swallow decryption failures:** AES-GCM authentication/key failures must throw `CredentialDecryptionException` (`HTTP 409 Conflict`), never return `""`.
- **HTTP status discipline with `api.js`:** Because `spring.web.error.include-message=never` is active and `api.js` redirects `POST`/`DELETE` `403 Forbidden` responses to `/login.html` (treating `403` as an expired CSRF/session), business/state/lock rejections must return explicit JSON `{"error": "..."}` bodies with `400 Bad Request` or `409 Conflict`—never `403` or silent `200 OK`.

## 3. Concurrency, Resource Lifecycle & Low-vCPU Discipline
- **No blocking I/O inside coarse monitor locks:** `stop()` must be non-blocking and lock-free (`AtomicReference<EngineLifecycleState>`), aborting in-flight connection handshakes asynchronously.
- **Per-run state isolation:** All JMS factories, listener containers, producer slots, threads, counters, and session caches must live inside a run-scoped `RunContext`. State must remain `STOPPING` until all resources of that `RunContext` are closed before transitioning to `IDLE`.
- **No `parallelStream()` for I/O:** Blocking network/broker operations must execute on semaphore-bounded Java 25 Virtual Thread executors (`Executors.newVirtualThreadPerTaskExecutor()`), never on `ForkJoinPool.commonPool()`.
- **Reuse per-session broker links:** Never call `session.createProducer(...)` or `session.createConsumer(...)` per message inside hot loops or `onMessage` callbacks.

## 4. Measurement & Telemetry Honesty
- **Explicit latency provenance:** Every live view, `RunReport`, and export must record what is measured (`latencyMetric`), its true resolution (`latencyUnit`: `us` for `System.nanoTime()`, `ms` for wall-clock `JMSTimestamp`), pacing (`CLOSED_LOOP` vs. `OPEN_LOOP` with HdrHistogram `recordValueWithExpectedInterval`), and resolved `effectiveSendMode` (`SYNC_*` vs. `ASYNC_*`).
- **No fabricated precision:** Never multiply millisecond wall-clock deltas into `1 µs` floors or hide negative NTP clock-skew samples.
- **Monotonic knee detection:** Stepped Benchmark optimal-concurrency detection must compare candidate steps against the highest optimal step throughput achieved so far, not merely the previous step.

## 5. Build, Spring Boot 4.2 / Jackson 3 & Supply-Chain Hygiene
- **Zero production test-shortcuts:** Never add production constructors with dummy secrets or fail-open `catch` blocks for tests. Keep test brokers (`artemis-server`) strictly in `<scope>test</scope>` with `<includeTestScope>false</includeTestScope>` on `cyclonedx-maven-plugin`.
- **Jackson 3 backward compatibility:** New fields added to persisted `RunReport` Java records must use nullable reference types (`String`, `Long`, `Double`) so existing JSON files on `/data` deserialize cleanly without `FAIL_ON_NULL_FOR_PRIMITIVES` errors.
- **Eclipse JDT / JSpecify `@NullMarked` cleanliness:** Avoid unbound instance method references on non-annotated types when passing lambdas into `@NullMarked` generic consumers/predicates (prefer `x -> x.close()`), and register every custom `app.*` property in `META-INF/additional-spring-configuration-metadata.json` so IDE diagnostics stay at **0 problems**.
- **Single-build verified releases:** CI and release pipelines must run `./mvnw test`, `./verify-hardening.sh`, and a blocking Trivy `CRITICAL,HIGH` gate (`exit-code: '1'`), pushing the exact verified image ID without rebuilding.
