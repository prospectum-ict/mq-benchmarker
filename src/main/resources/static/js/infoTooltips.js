const FIELD_HELP_CATALOG = {
    // ==================== BENCHMARK VIEW: BROKER CONNECTION ====================
    savedTargets: {
        title: 'Broker Profile',
        hover: 'Select a saved broker profile from /data or run an ad-hoc connection.',
        body: 'Loads a stored broker endpoint, wire protocol, default queue naming patterns, URI tuning preset, and its bound AES-256-GCM encrypted Auth Profile.',
        recommendation: 'Editing the Broker URL, Type, or Protocol automatically detaches to Ad-hoc mode so stored credentials are never sent to untrusted hosts.'
    },
    brokerType: {
        title: 'Broker Type',
        hover: 'Target message broker platform and URI dialect.',
        body: 'Selects the target broker family so MQ Benchmarker applies matching protocol options, default ports, and URI parameter dialects while reusing shared wire-protocol drivers.',
        recommendation: 'Use Apache Artemis (or Red Hat AMQ in Settings) for CORE and AMQP 1.0 testing.'
    },
    brokerUrl: {
        title: 'Broker URL',
        param: 'tcp:// | ssl:// | amqp:// | amqps://',
        hover: 'Primary broker transport endpoint URI (validated against SSRF / host policy).',
        body: 'Base transport endpoint of the target broker acceptor. Do not append raw query strings manually when HA & URI Options is enabled; the URI builder merges and validates parameters safely.',
        recommendation: 'Use tcp://host:61616 for plain CORE/AMQP or ssl:// / amqps:// for TLS-enabled acceptors.'
    },
    protocol: {
        title: 'Wire Protocol',
        param: 'CORE | AMQP 1.0',
        hover: 'Wire protocol and client driver used on the TCP socket.',
        body: 'Artemis CORE uses the native Netty binary protocol with credit-based byte windows and journal confirmation windows. AMQP 1.0 uses OASIS standard frames via Apache Qpid JMS for cross-broker comparisons.',
        recommendation: 'Keep payload, persistence, and concurrency identical when comparing CORE against AMQP 1.0.'
    },
    channel: {
        title: 'MQ Channel',
        param: 'SVRCONN',
        hover: 'IBM MQ server-connection channel name.',
        body: 'Specifies the SVRCONN channel definition on an IBM MQ Queue Manager (used by native MQI / JMS client connections in Enterprise drivers).',
        recommendation: 'Match SHARECNV on the SVRCONN channel to your configured Max Connections multiplexing ratio.'
    },
    uriTuningEnabled: {
        title: 'HA & Client URI Options',
        hover: 'Enable cluster failover, flow-control windows, sync/async send overrides, and socket tuning.',
        body: 'Activates custom driver URI parameters for High Availability failover, reconnect backoff, consumer/producer flow-control credits, and synchronous vs. asynchronous send behavior.',
        recommendation: 'Click the gear icon to inspect each protocol parameter and preview the live effective URI.'
    },
    authProfileSelect: {
        title: 'Auth Profile',
        hover: 'Encrypted broker credentials bound to the selected Broker Profile.',
        body: 'References credentials encrypted with AES-256-GCM on /data. For security, stored Auth Profiles are strictly bound to their saved Broker Profile and cannot be redirected to ad-hoc URLs.',
        recommendation: 'Create reusable service-account credentials under Settings -> Auth Profiles.'
    },
    username: {
        title: 'Broker Username',
        hover: 'Ad-hoc broker authentication username (runtime memory only).',
        body: 'Plain username used for the current ad-hoc connection when no stored Auth Profile is selected.',
        recommendation: 'Use a dedicated benchmark account with permissions limited to benchmark.q.* addresses.'
    },
    password: {
        title: 'Broker Password',
        hover: 'Ad-hoc broker password (never written to disk or reports).',
        body: 'Runtime password used only in memory for ad-hoc runs. Never written to run reports, logs, or browser storage.',
        recommendation: 'Store recurring credentials in an encrypted Auth Profile instead of typing passwords repeatedly.'
    },

    // ==================== BENCHMARK VIEW: ARCHITECTURE ====================
    role: {
        title: 'Workload Role',
        hover: 'Defines whether this node produces, consumes, or runs request-reply loops.',
        body: 'BOTH runs producers and consumers concurrently in one JVM. SENDER and RECEIVER isolate one direction. REQUESTER and RESPONDER execute correlated request-reply messaging using JMSReplyTo and JMSCorrelationID.',
        recommendation: 'Latency semantics adapt to Role: SENDER/BOTH measure broker send acks, REQUESTER measures full RTT, and RECEIVER measures wall-clock JMSTimestamp transit (ms).'
    },
    queuePattern: {
        title: 'Request Queue Pattern',
        param: '{n} -> 1..N',
        hover: 'Queue naming template; {n} expands to 1..Queues.',
        body: 'Destination queue name pattern. The placeholder {n} expands to 1..N across the configured number of queues (e.g., benchmark.q.1 through benchmark.q.20). If {n} is omitted with >1 queue, .1..N is appended.',
        recommendation: 'Ensure matching address-settings (auto-create-queues, max-size-bytes) exist on the broker.'
    },
    replyQueuePattern: {
        title: 'Reply Queue Pattern',
        param: 'JMSReplyTo',
        hover: 'Reply destination template for REQUESTER and RESPONDER workloads.',
        body: 'Queue pattern attached as JMSReplyTo by REQUESTER threads and listened to by REQUESTER reply consumers while RESPONDER threads send correlated replies back.',
        recommendation: 'Keep {n} aligned with Request Pattern so reply traffic stripes across the same number of queues.'
    },
    maxConnections: {
        title: 'Max Connections (Cap per Side)',
        param: '1..5000 TCP / side',
        hover: 'Maximum physical TCP sockets per side (producer side and consumer side).',
        body: 'Upper bound on real JMS Connections (TCP sockets) opened per direction. Threads scale 1:1 with dedicated TCP connections up to this cap; when active threads exceed this cap, multiple JMS Sessions multiplex concurrently over shared sockets (analogous to IBM MQ SHARECNV).',
        recommendation: 'Default 100/side (200 sockets in BOTH mode) balances realism and safety. Raise to 250-500 for pure 1:1 socket scaling on CORE, or lower to 25-50 to benchmark high session multiplexing. Note: Qpid AMQP 1.0 spawns 2 native OS threads per connection—verify ulimit -n and memory above 250/side.'
    },
    producerThreads: {
        title: 'Producer Threads (per Queue)',
        hover: 'Concurrent producer threads per queue in Single Run mode.',
        body: 'Number of dedicated producer worker threads launched per destination queue during a Single Run (total producers = Queues × Producer Threads). In Stepped Benchmark mode, concurrency is controlled by Thread Steps instead.',
        recommendation: 'In closed-loop mode, latency obeys Little’s Law (W = N / throughput) once the broker saturates.'
    },
    consumerThreads: {
        title: 'Consumer Threads (per Queue)',
        hover: 'Concurrent consumer sessions per queue in Single Run mode.',
        body: 'Number of concurrent listener sessions per queue during a Single Run (total consumers = Queues × Consumer Threads). In Stepped Benchmark mode, consumer concurrency scales symmetrically with each thread step.',
        recommendation: 'Keep consumer concurrency at or above producer concurrency when transactionality is enabled so queues do not build backlog.'
    },
    queues: {
        title: 'Destination Queues',
        hover: 'Number of parallel queues across which workload threads are striped.',
        body: 'Stripes producers and consumers evenly across benchmark.q.1 .. benchmark.q.N. In brokers like Apache Artemis and RabbitMQ, each queue has its own internal delivery loop and memory accounting.',
        recommendation: 'Compare 1-2 queues (single-queue ordering/lock limit) against 10-20 queues (full broker journal & network capacity).'
    },

    // ==================== BENCHMARK VIEW: VOLUME & TUNING ====================
    savedTestSets: {
        title: 'Saved Test Set',
        hover: 'Apply a reusable workload configuration from Settings -> Test Sets.',
        body: 'Populates stop condition, thread steps, warmup/step timing, payload size, persistence, transactionality, and purge policy from a saved preset without altering your selected Broker Profile.',
        recommendation: 'Use "Save Set" in the card header to snapshot your current workload settings as a reusable preset.'
    },
    stopCondition: {
        title: 'Stop Condition / Run Mode',
        hover: 'Choose fixed message count, fixed duration, or automated Stepped Benchmark.',
        body: 'After X Seconds and After X Messages run a single fixed concurrency level. Stepped Benchmark (1..N) automatically ramps concurrency across multiple steps with per-step warmup and detects the broker saturation knee.',
        recommendation: 'Use Stepped Benchmark to discover optimal concurrency, then run a longer Single Run at that sweet spot.'
    },
    totalMessages: {
        title: 'Total Messages',
        hover: 'Exact message count before automatic shutdown in count-based Single Runs.',
        body: 'Atomic claim counters coordinate all producer (or consumer-only) threads so the run stops precisely at the requested total message volume.',
        recommendation: 'Size volume high enough for at least 15-30 seconds of steady-state traffic so JIT and broker buffers stabilize.'
    },
    duration: {
        title: 'Duration (Seconds)',
        hover: 'Measured execution window in seconds for time-based Single Runs.',
        body: 'Exact number of 1-second measurement ticks collected after connection setup (and optional queue purge) completes.',
        recommendation: 'Use 60-300 seconds when validating journal file rollovers, GC pauses, or HA failover.'
    },
    sweepSteps: {
        title: 'Thread Steps',
        param: '1..1000 (max 15 steps)',
        hover: 'Comma-separated concurrency levels executed sequentially.',
        body: 'Defines the total active worker threads at each step (sorted ascending, duplicates removed). In BOTH mode, step "50" runs 50 producers and 50 consumers simultaneously (50 P / 50 C) striped across your configured Queues.',
        recommendation: 'Include low steps (1, 5, 10) to capture unloaded baseline latency and higher steps (50..500) to locate saturation.'
    },
    sweepWarmupSec: {
        title: 'Warmup & Measured Step Duration (s)',
        hover: 'Left: unmeasured warmup seconds per step. Right: measured duration per step.',
        body: 'At every step, MQ Benchmarker first scales connections/threads, discards scaling transients, runs Warmup seconds to stabilize JIT and broker credit windows, then resets HdrHistogram and records Measured seconds.',
        recommendation: '5s warmup + 30s measured duration per step (35s/step) provides clean, reproducible p95/p99 percentiles.'
    },
    payloadSize: {
        title: 'Payload Size',
        hover: 'Message body size in bytes.',
        body: 'Size of each outbound JMS message payload. Throughput is reported in both msg/s and MB/s so you can distinguish IOPS limits (small payloads) from disk/network bandwidth limits (large payloads).',
        recommendation: 'Test 1-4 KB for typical enterprise events/orders and 16-64 KB for document or batch payloads.'
    },
    customPayloadSize: {
        title: 'Custom Size (Bytes)',
        hover: 'Exact payload size in bytes (1 B up to 10 MiB).',
        body: 'Arbitrary byte length for raw payloads or {{payload}} padding inside XSD envelopes.',
        recommendation: 'Note that Apache Artemis treats messages >= 100 KiB (minLargeMessageSize) as Large Messages streamed outside the standard journal.'
    },
    persistent: {
        title: 'Message Persistence',
        param: 'JMSDeliveryMode',
        hover: 'Persistent writes to broker disk/replicated store; Non-Persistent stays in RAM.',
        body: 'Persistent messages require durable storage (disk journal fsync or quorum replication) before the broker acknowledges a synchronous send. Non-Persistent messages bypass disk durability.',
        recommendation: 'Run Persistent vs. Non-Persistent back-to-back to isolate exact disk-journal I/O cost from CPU and network overhead.'
    },
    txEnabled: {
        title: 'JMS Transactionality',
        param: 'SESSION_TRANSACTED',
        hover: 'Yes commits every message synchronously; No uses Session.AUTO_ACKNOWLEDGE.',
        body: 'When enabled, both producers and consumers execute a blocking session.commit() per message. On persistent queues this requires synchronous journal commit records on BOTH send and consume, often making consumers heavier than producers.',
        recommendation: 'Monitor broker Address Memory when testing Transacted=Yes at high thread counts in case consumers lag behind producers.'
    },
    purgeQueues: {
        title: 'Purge Before Start',
        hover: 'Drain existing backlog from target benchmark queues before starting measurement.',
        body: 'Spawns bounded parallel consumer sessions to empty target request (and reply) queues before starting the benchmark clock. Defaults strictly to No (fail-closed) to protect shared or multi-node environments.',
        recommendation: 'Enable Yes after heavy transacted or sender-only runs so leftover backlog/paging does not skew your next test.'
    },
    customHeadersEnabled: {
        title: 'Custom JMS Headers',
        hover: 'Attach static or dynamic JMS properties (UUID, W3C traceparent, sequence) per message.',
        body: 'Applies organization-default or per-run JMS message properties to every message. Useful for benchmarking broker header serialization, routing rules, and consumer JMS selectors.',
        recommendation: 'Click the gear icon to configure header templates and preview rendered values.'
    },
    xmlEnvelopeEnabled: {
        title: 'XML / XSD Message Envelope',
        hover: 'Generate schema-valid XML messages from an XSD instead of synthetic static text.',
        body: 'Compiles an uploaded XSD into a high-speed template renderer producing valid XML payloads (as TextMessage or UTF-8 BytesMessage) with dynamic tokens and optional JMS header mirroring.',
        recommendation: 'Include {{payload}} in a body element to pad generated XML to your selected Payload Size.'
    },

    // ==================== BENCHMARK VIEW: EFFECTIVE URI & LIVE STATS ====================
    effectiveUriBar: {
        title: 'Effective Driver Connection URI',
        hover: 'Exact sanitized URI passed to the underlying JMS protocol client.',
        body: 'Displays the live protocol URI assembled by ConnectionUriBuilder from your Broker URL and HA / URI Options. Credentials and sensitive tokens are masked automatically, and targets are checked by BrokerHostGuard.',
        recommendation: 'Use Copy to paste the exact tuned client URI directly into your Spring Boot or Jakarta EE application config.'
    },
    statLatencyBox: {
        title: 'Live HdrHistogram Latency',
        hover: 'Real-time 1-second interval latency percentiles (p50, p95, p99, p99.9).',
        body: 'Recorded via lock-free HdrHistogram (3 significant digits). Depending on Role and URI send mode, measures synchronous broker send/commit acks (µs), Request-Reply RTT (µs), or wall-clock JMSTimestamp transit (ms).',
        recommendation: 'When Open-Loop target rate is active, HdrHistogram automatically applies Coordinated Omission compensation.'
    },
    statClientCpuBox: {
        title: 'Client Container CPU (Load Generator)',
        hover: 'CPU utilization of this MQ Benchmarker JVM—not the remote broker server.',
        body: 'Measures process CPU load inside the benchmark client container. Low values (e.g. 10-25%) mean worker threads spend most of their time waiting on network RTT or broker disk acknowledgments rather than client CPU.',
        recommendation: 'Keep below 80% for accurate tail-latency measurement; steps >= 80% are flagged as Client Bottleneck in reports.'
    },

    // ==================== URI & HA TUNING MODAL (DEEP PROTOCOL REFERENCE) ====================
    uriModalProtocol: {
        title: 'Protocol Dialect',
        param: 'CORE vs. AMQP 1.0',
        hover: 'Switches URI syntax between Artemis CORE and Qpid JMS AMQP 1.0.',
        body: 'Artemis CORE uses (tcp://n1:61616,tcp://n2:61616)?ha=true&... syntax, whereas Qpid AMQP 1.0 wraps multiple nodes inside failover:(amqp://n1:5672,amqp://n2:5672)?failover.*&jms.*.',
        recommendation: 'Changing protocol here updates the benchmark or profile protocol in lockstep.'
    },
    uriHaEnabled: {
        title: 'Cluster HA & Automatic Failover',
        param: 'CORE: ha=true | AMQP: failover:(...)',
        hover: 'Enables transparent client reconnection to a backup or peer broker node.',
        body: 'Instructs the client driver to maintain cluster failover state and automatically re-establish connections and sessions when the active broker stops, restarts, or steps down.',
        recommendation: 'Combine with Reconnect Attempts = -1 (or >= 15) so in-flight producers survive a full broker failover window.'
    },
    uriAdditionalNodes: {
        title: 'Backup / Cluster Nodes',
        param: 'tcp://host2:port, tcp://host3:port',
        hover: 'Comma-separated list of secondary broker endpoints for HA failover.',
        body: 'Additional broker acceptors combined with the primary Broker URL into a multi-node connector list. Supports backup nodes in Primary/Backup pairs or peer nodes in symmetric clusters.',
        recommendation: 'Use matching transport schemes (e.g., all tcp:// or all ssl:// / amqps://) across all listed nodes.'
    },
    uriInitialConnectAttempts: {
        title: 'Initial Connect Attempts',
        param: 'CORE: initialConnectAttempts | AMQP: failover.startupMaxReconnectAttempts',
        hover: 'Number of connection retries during initial benchmark startup (-1 = infinite).',
        body: 'Controls how many times the client retries establishing the very first TCP handshake if the primary node is temporarily unavailable when a run starts.',
        recommendation: 'Default 1 fails fast on typos in lab tests; set to 5 in production or automated CI pipelines.'
    },
    uriReconnectAttempts: {
        title: 'Failover Reconnect Attempts',
        param: 'CORE: reconnectAttempts | AMQP: failover.maxReconnectAttempts',
        hover: 'Retries after an established connection drops (0 = disabled, -1 = infinite).',
        body: 'Maximum reconnect attempts performed by the driver after an active connection is lost mid-run. Every reconnect event is tracked on the 1-second failover timeline.',
        recommendation: 'Use 15-30 (or -1) when testing live broker restarts/failover; leave 0 when you want immediate failure on drop.'
    },
    uriRetryInterval: {
        title: 'Retry Interval & Exponential Multiplier',
        param: 'CORE: retryInterval & retryIntervalMultiplier | AMQP: failover.reconnectDelay',
        hover: 'Initial delay (ms) before first reconnect attempt and backoff multiplier (×).',
        body: 'Sets the initial pause in milliseconds before the first reconnect attempt and multiplies the wait time after each consecutive failure (e.g. 1000ms -> 2000ms -> 4000ms) to avoid connection storms while a broker restarts.',
        recommendation: 'Production guidance: 1000 ms initial delay with a 2.0× multiplier.'
    },
    uriMaxRetryInterval: {
        title: 'Max Retry Interval (ms)',
        param: 'CORE: maxRetryInterval | AMQP: failover.maxReconnectDelay',
        hover: 'Upper ceiling in milliseconds for exponential reconnect backoff.',
        body: 'Caps the exponential retry delay so reconnect intervals never grow to several minutes during prolonged outages.',
        recommendation: 'Set between 5000 ms (fast lab failover detection) and 30000 ms (production storm protection).'
    },
    uriFailureCheckPeriod: {
        title: 'Failure Check Period & Connection TTL (CORE)',
        param: 'clientFailureCheckPeriod & connectionTTL (ms)',
        hover: 'Heartbeat ping interval (left) and dead-connection lease timeout (right) in ms.',
        body: 'clientFailureCheckPeriod controls how often the CORE client checks for silent network drops (half-open TCP sockets) by exchanging keepalive pings. connectionTTL tells the broker how long to keep server-side resources alive without client data before rolling back uncommitted transactions.',
        recommendation: 'Always keep connectionTTL >= 2× clientFailureCheckPeriod (e.g., 15000 ms check / 60000 ms TTL) to prevent false disconnects under GC or WAN jitter.'
    },
    uriConfirmationWindow: {
        title: 'Confirmation Window Size (CORE)',
        param: 'confirmationWindowSize (bytes)',
        hover: 'Command replay buffer enabling transparent session reattachment—and async confirmation windowing.',
        body: 'Allocates a client-side ring buffer (in bytes) of recent commands. First, if a TCP connection drops briefly and reconnects to the SAME broker before connectionTTL expires, Artemis replays unconfirmed packets without losing messages. Second, when non-blocking sends are used, the broker sends asynchronous command confirmations.',
        recommendation: 'Set to 1 MiB (1048576) for zero-loss session reattachment on flaky networks. Leave default (-1) when benchmarking pure baseline behavior.'
    },
    uriTopologyDiscovery: {
        title: 'Cluster Topology Load Balancing (CORE)',
        param: 'useTopologyForLoadBalancing',
        hover: 'Whether the CORE client switches to internal cluster node addresses advertised by the broker.',
        body: 'When true (Artemis default), the broker pushes its internal cluster topology back to the client, and new connections connect directly to internal node hostnames/IPs. Behind Kubernetes Ingress, OpenShift Routes, HAProxy, NAT, or VPN port-forwards, those internal pod/VM IPs are unreachable from the client!',
        recommendation: 'Set to false whenever connecting through a load balancer, reverse proxy, NAT gateway, or Kubernetes service/port-forward.'
    },
    uriRandomizeNodes: {
        title: 'Failover Node Selection Order (AMQP 1.0)',
        param: 'failover.randomize',
        hover: 'Sequential primary-first vs. randomized connection distribution across failover URIs.',
        body: 'Controls how Qpid JMS picks endpoints from the failover:(...) list. Sequential (false) always tries your primary Broker URL first and only uses secondary nodes on failure; Randomize (true) spreads connections across all listed active peers.',
        recommendation: 'Use Sequential for Active/Passive HA pairs and Randomize for Active/Active symmetric broker clusters.'
    },
    uriConsumerWindow: {
        title: 'Consumer Window Size (CORE Flow Control)',
        param: 'consumerWindowSize (bytes)',
        hover: 'Client-side prefetch byte buffer granted in advance per CORE consumer.',
        body: 'Controls how many bytes of messages Artemis pushes into each consumer’s local RAM buffer before waiting for consumption credits. 1 MiB maximizes streaming throughput; 0 Bytes disables client buffering so consumers pull one message at a time from the broker.',
        recommendation: 'Use 1-4 MiB for high-speed streaming, or 0 Bytes when many consumers share low-volume queues with slow processing.'
    },
    uriProducerWindow: {
        title: 'Producer Window Size (CORE Flow Control)',
        param: 'producerWindowSize (bytes)',
        hover: 'Maximum in-flight bytes a CORE producer may send before awaiting broker credit replenishment.',
        body: 'Credit-based backpressure window per producer (default 64 KiB). Over remote networks with 1-10ms RTT or large payloads, a 64 KiB window empties in a few messages, forcing producers to pause for credit frames even when the broker has capacity.',
        recommendation: 'Increase to 256 KiB or 1 MiB for high-throughput WAN/remote benchmarks; avoid -1 (unbounded) unless testing without broker flow control.'
    },
    uriAmqpPrefetch: {
        title: 'AMQP Consumer Link Credit (Prefetch)',
        param: 'jms.prefetchPolicy.all (messages)',
        hover: 'Number of AMQP 1.0 messages pre-dispatched per consumer link.',
        body: 'Sets the AMQP link credit granted by Qpid JMS to the broker. High prefetch (1000-5000) eliminates network round-trip idle time between deliveries; prefetch 1 enforces strict fair dispatch across competing consumers; 0 switches to explicit synchronous pull.',
        recommendation: 'Keep Default (1000) for throughput sweeps, or set 1-100 when benchmarking large payloads or strict round-robin fairness.'
    },
    uriSendMode: {
        title: 'Producer Send Mode (Sync vs. Async)',
        param: 'CORE: blockOnDurableSend | AMQP: jms.forceAsyncSend / jms.forceSyncSend',
        hover: 'Controls whether producer.send() blocks for a broker disk ack or returns after socket write.',
        body: 'Driver Default sends Persistent messages synchronously (waiting for broker journal fsync + network RTT) and Non-Persistent asynchronously. Force Async pipelines sends directly into the TCP socket buffer for maximum msg/s at the risk of losing in-flight messages on crash. Force Sync requires a broker round-trip even for Non-Persistent messages.',
        recommendation: 'MQ Benchmarker detects and labels the resulting mode (Sync Broker Ack vs. Async Socket Write) on all charts so comparisons stay transparent.'
    },
    uriAsyncAcks: {
        title: 'Asynchronous Consumer Acknowledgments',
        param: 'AMQP: jms.sendAcksAsync | CORE: dups-ok / batching',
        hover: 'Dispatches consumer acknowledgments asynchronously without blocking the listener thread.',
        body: 'Allows consumer threads to move immediately to the next prefetched message while acknowledgment frames flush on the I/O loop in the background.',
        recommendation: 'Enable when measuring peak consumer drain rate over high-latency network links with Auto-Acknowledge.'
    },
    uriTcpNoDelay: {
        title: 'Socket TCP_NODELAY',
        param: 'CORE: tcpNoDelay | AMQP: transport.tcpNoDelay',
        hover: 'Disables Nagle’s TCP packet coalescing algorithm for low-latency frame delivery.',
        body: 'When enabled (true), small protocol frames, credits, and transaction commits are flushed to the network NIC immediately instead of waiting up to 40 ms in the OS kernel for additional bytes.',
        recommendation: 'Keep Enabled (or Driver Default, which defaults to true in Netty) for any synchronous or request-reply latency test.'
    },
    uriVerifyHost: {
        title: 'TLS Hostname Verification',
        param: 'CORE: verifyHost | AMQP: transport.verifyHost',
        hover: 'Verifies that the broker X.509 certificate SAN/CN matches the target hostname.',
        body: 'Enforces RFC 6125 TLS hostname checking on ssl:// and amqps:// connections to prevent man-in-the-middle spoofing.',
        recommendation: 'Keep Enforced in enterprise environments; disable only in isolated labs when connecting by raw IP to a hostname-bound certificate.'
    },
    uriCustomParams: {
        title: 'Extra Driver Query Parameters',
        param: 'key=value&key2=value2',
        hover: 'Additional whitelisted client URI query options appended to the effective URI.',
        body: 'Appends advanced protocol options such as compressLargeMessages=true, minLargeMessageSize=102400, or jms.closeTimeout=15000. Unsafe filesystem/classpath injection parameters are blocked automatically.',
        recommendation: 'Verify the resulting Effective URI preview below before applying.'
    },

    // ==================== SETTINGS VIEW: AUTH, BROKER & TEST SETS ====================
    authName: {
        title: 'Auth Profile Name',
        hover: 'Descriptive display name for this encrypted credential pair.',
        body: 'Friendly identifier shown when linking credentials to a saved Broker Profile (e.g., "ACC Artemis Service Account").'
    },
    authUsername: {
        title: 'Stored Broker Username',
        hover: 'Service-account username stored in benchmarker-config.json.',
        body: 'Broker username paired with the encrypted password in this Auth Profile.'
    },
    authPassword: {
        title: 'Encrypted Broker Password',
        param: 'AES-256-GCM',
        hover: 'Encrypted at rest using APP_MASTER_KEY; never returned to the browser.',
        body: 'Encrypted immediately on the server with AES-256-GCM and random 96-bit IVs before writing to /data. The plaintext is never echoed back via REST APIs.',
        recommendation: 'When editing an existing Auth Profile, leave blank to retain the currently stored encrypted password.'
    },
    cfgBrokerName: {
        title: 'Broker Profile Name',
        hover: 'Friendly environment label displayed in dropdowns and benchmark reports.',
        body: 'Human-readable identifier recorded in RunReport metadata and comparison charts (e.g., "MQART01 ACC - CORE").'
    },
    cfgBrokerType: {
        title: 'Profile Broker Type',
        hover: 'Broker platform family for this saved target.',
        body: 'Selects Apache Artemis or Red Hat AMQ Broker (plus roadmap targets) to tailor protocol options and report badges.'
    },
    cfgProtocol: {
        title: 'Default Wire Protocol',
        hover: 'Default wire protocol loaded when selecting this Broker Profile.',
        body: 'Sets whether this profile connects via native Artemis CORE or OASIS AMQP 1.0.'
    },
    cfgBrokerUrl: {
        title: 'Profile Broker URL',
        hover: 'Base broker transport URL bound to this profile and its Auth Profile.',
        body: 'Target host and port validated by BrokerHostGuard. Stored Auth Profiles can only authenticate against their bound Broker Profile URL.'
    },
    cfgChannel: {
        title: 'Profile MQ Channel',
        hover: 'Default SVRCONN channel name for IBM MQ profiles.',
        body: 'Server-connection channel stored with the Broker Profile.'
    },
    cfgAuthProfile: {
        title: 'Linked Auth Profile',
        hover: 'Binds an encrypted Auth Profile to this Broker Profile.',
        body: 'Establishes a strict 1-to-1 trust binding between this saved Broker Profile and a stored encrypted Auth Profile so credentials cannot be misused against arbitrary hosts.'
    },
    cfgQueuePattern: {
        title: 'Default Request Queue Pattern',
        hover: 'Default queue template ({n} = 1..N) applied when selecting this profile.',
        body: 'Pre-fills the Request Pattern on the Benchmark tab whenever this Broker Profile is chosen.'
    },
    cfgReplyPattern: {
        title: 'Default Reply Queue Pattern',
        hover: 'Default reply queue template for REQUESTER/RESPONDER runs.',
        body: 'Pre-fills the Reply Pattern on the Benchmark tab whenever this Broker Profile is chosen.'
    },
    cfgDefaultQueues: {
        title: 'Default Queue Count',
        hover: 'Default number of parallel queues loaded with this Broker Profile.',
        body: 'Pre-fills the Queues architecture field when switching to this Broker Profile.'
    },
    cfgUriTuningEnabled: {
        title: 'Profile HA & URI Options',
        hover: 'Persist HA failover and flow-control URI settings directly on this Broker Profile.',
        body: 'Stores cluster backup nodes, reconnect policy, and window sizes with the Broker Profile so every benchmark against this environment uses identical client tuning.'
    },
    tsName: {
        title: 'Test Set Name',
        hover: 'Reusable name shown in the Test Set selector and default report labels.',
        body: 'Identifies this workload definition across protocol and broker comparisons (e.g., "Enterprise 2KB Persistent Sweep").'
    },
    tsMode: {
        title: 'Test Set Mode',
        hover: 'Stepped thread sweep, fixed duration single run, or fixed message count.',
        body: 'Determines the stop condition applied when loading this Test Set on the Benchmark view.'
    },
    tsSweepSteps: {
        title: 'Preset Thread Steps',
        hover: 'Comma-separated concurrency ramp steps (1..1000).',
        body: 'Concurrency series executed during a Thread Sweep (e.g., 1, 5, 10, 20, 50, 100, 250, 500).'
    },
    tsWarmupSec: {
        title: 'Preset Warmup & Step Duration (s)',
        hover: 'Unmeasured warmup seconds (left) and measured duration per step (right).',
        body: 'Total planned sweep duration equals Step Count × (Warmup + Measured Duration), excluding connection setup and queue purge time.'
    },
    tsSingleDurationSec: {
        title: 'Preset Single-Run Duration (s)',
        hover: 'Measured run time in seconds for fixed-duration Single Runs.',
        body: 'Number of 1-second measurement ticks executed when this Test Set runs in Fixed Duration mode.'
    },
    tsTotalMessages: {
        title: 'Preset Total Messages',
        hover: 'Target message volume for count-based Single Runs.',
        body: 'Total messages produced (or consumed in RECEIVER/RESPONDER roles) before automatic stop.'
    },
    tsPayloadPreset: {
        title: 'Preset Payload Size',
        hover: 'Standard or custom message payload size in bytes.',
        body: 'Message body size applied when selecting this Test Set.'
    },
    tsCustomPayloadSize: {
        title: 'Preset Custom Payload (Bytes)',
        hover: 'Custom message body size in bytes.',
        body: 'Exact payload byte count when Custom is selected.'
    },
    tsRole: {
        title: 'Preset Workload Role',
        hover: 'Override the active Role or keep whichever Role is currently selected.',
        body: '"Keep Current Role" lets you reuse the same Test Set across BOTH, SENDER, and REQUESTER modes without duplicating presets.'
    },
    tsPersistent: {
        title: 'Preset Persistence',
        hover: 'Durable (Persistent) vs. in-memory (Non-Persistent) delivery mode.',
        body: 'Sets JMSDeliveryMode when this Test Set is loaded.'
    },
    tsTxEnabled: {
        title: 'Preset Transactionality',
        hover: 'Local JMS transactions (Commit per message) vs. Auto-Acknowledge.',
        body: 'Controls synchronous per-message session commits when this Test Set is applied.'
    },
    tsPurgeQueues: {
        title: 'Preset Purge Policy',
        hover: 'Whether this Test Set enables pre-run queue draining.',
        body: 'Keep on No for shared acceptance environments; enable Yes only for dedicated isolated benchmark queues.'
    },

    // ==================== XSD ENVELOPE MODAL ====================
    envShowOptional: {
        title: 'Show Optional XSD Fields',
        hover: 'Reveal minOccurs="0" elements and optional XML attributes.',
        body: 'Displays optional schema elements and attributes so you can selectively include them in generated XML messages.'
    },
    envShowJmsCol: {
        title: 'JMS Header Property Mirroring',
        hover: 'Copy generated XML field values onto outbound JMS String Properties.',
        body: 'Mirrors selected XML element values (such as Operation, Sender, or ConversationId) onto JMS message properties so brokers can route or filter without parsing XML bodies.'
    },
    envRootElement: {
        title: 'XSD Root Element',
        hover: 'Select which global XSD element forms the outbound XML root tag.',
        body: 'Chooses the top-level root element when an uploaded XML Schema defines multiple global <xs:element> declarations.'
    },
    envJmsFormat: {
        title: 'JMS Payload Wire Format',
        param: 'TextMessage vs. BytesMessage',
        hover: 'Send rendered XML as UTF-16/String TextMessage or raw UTF-8 BytesMessage.',
        body: 'TextMessage is standard for JMS XML consumers; BytesMessage sends pre-encoded UTF-8 bytes directly, avoiding per-send String-to-UTF8 re-encoding overhead in client drivers.'
    }
};

const SECONDARY_INPUT_HOVERS = {
    sweepMeasureSec: 'Measured duration (seconds) recorded into step percentiles and throughput after warmup completes.',
    tsStepDurationSec: 'Measured duration (seconds) per concurrency step.',
    uriRetryMultiplier: 'Exponential backoff multiplier (e.g. 2.0 doubles the delay after each failed reconnect attempt).',
    uriConnectionTtl: 'Broker-side connection lease TTL in ms (keep >= 2x clientFailureCheckPeriod, e.g. 60000 ms).'
};

let popoverEl = null;
let activeTriggerBtn = null;
let pinnedTriggerBtn = null;
let hoverHideTimer = null;
let hoverShowTimer = null;

export function initInfoTooltips() {
    ensurePopoverMounted();
    decorateFormLabels();
    decorateDataHelpTargets();
    applySecondaryInputHovers();
    bindGlobalDismissListeners();
}

function ensurePopoverMounted() {
    if (popoverEl) return;
    popoverEl = document.createElement('div');
    popoverEl.id = 'mqbInfoPopover';
    popoverEl.className = 'info-popover';
    popoverEl.setAttribute('role', 'tooltip');
    popoverEl.hidden = true;

    popoverEl.addEventListener('mouseenter', () => {
        clearTimeout(hoverHideTimer);
    });
    popoverEl.addEventListener('mouseleave', () => {
        if (!pinnedTriggerBtn) {
            scheduleHidePopover();
        }
    });

    document.body.appendChild(popoverEl);
}

function decorateFormLabels() {
    // 1. Standard .form-row labels (left-hand 45% column across all cards and modals)
    const rowLabels = document.querySelectorAll('.form-row > label[for]:not(.checkbox-pill)');
    rowLabels.forEach(label => {
        if (label.parentElement?.classList.contains('form-label-wrap')) return;
        const fieldId = label.getAttribute('for');
        const meta = FIELD_HELP_CATALOG[fieldId];
        if (!meta) return;

        const wrap = document.createElement('div');
        wrap.className = 'form-label-wrap';
        label.parentNode.insertBefore(wrap, label);
        wrap.appendChild(label);
        wrap.appendChild(createInfoButton(fieldId, meta));

        applyControlHover(fieldId, meta);
    });

    // 2. Envelope modal compact option groups & filter toggles
    document.querySelectorAll('.env-option-group > label[for]').forEach(label => {
        const fieldId = label.getAttribute('for');
        const meta = FIELD_HELP_CATALOG[fieldId];
        if (!meta || label.nextElementSibling?.classList.contains('info-btn')) return;
        label.insertAdjacentElement('afterend', createInfoButton(fieldId, meta));
        applyControlHover(fieldId, meta);
    });

    document.querySelectorAll('.env-filter-bar > label.env-filter-check[for]').forEach(label => {
        const fieldId = label.getAttribute('for');
        const meta = FIELD_HELP_CATALOG[fieldId];
        if (!meta || label.nextElementSibling?.classList.contains('info-btn')) return;
        const group = document.createElement('span');
        group.className = 'inline-help-pair';
        label.parentNode.insertBefore(group, label);
        group.appendChild(label);
        group.appendChild(createInfoButton(fieldId, meta));
        applyControlHover(fieldId, meta);
    });
}

function decorateDataHelpTargets() {
    document.querySelectorAll('[data-help-key]').forEach(target => {
        if (target.querySelector(':scope > .info-btn')) return;
        const key = target.dataset.helpKey;
        const meta = FIELD_HELP_CATALOG[key];
        if (!meta) return;
        if (!target.getAttribute('title') && meta.hover) {
            target.setAttribute('title', meta.hover);
        }
        target.appendChild(createInfoButton(key, meta));
    });
}

function applyControlHover(fieldId, meta) {
    const hoverText = meta.hover || meta.body || '';
    if (!hoverText) return;

    const control = document.getElementById(fieldId);
    if (control && !control.dataset.preserveDynamicTitle) {
        if (!control.getAttribute('title')) {
            control.setAttribute('title', hoverText);
        }
    }
    const label = document.querySelector(`.form-label-wrap > label[for="${CSS.escape(fieldId)}"]`);
    if (label && !label.getAttribute('title')) {
        label.setAttribute('title', hoverText);
    }
}

function applySecondaryInputHovers() {
    Object.entries(SECONDARY_INPUT_HOVERS).forEach(([id, hoverText]) => {
        const el = document.getElementById(id);
        if (el) {
            el.setAttribute('title', hoverText);
        }
    });
}

function createInfoButton(helpKey, meta) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'info-btn';
    btn.dataset.helpRef = helpKey;
    btn.setAttribute('aria-label', `Info: ${meta.title}`);
    btn.setAttribute('aria-expanded', 'false');
    btn.textContent = 'i';

    btn.addEventListener('click', e => {
        e.preventDefault();
        e.stopPropagation();
        clearTimeout(hoverShowTimer);
        clearTimeout(hoverHideTimer);

        if (pinnedTriggerBtn === btn) {
            hidePopover();
            return;
        }
        pinnedTriggerBtn = btn;
        showPopoverForButton(btn, meta, true);
    });

    btn.addEventListener('mouseenter', () => {
        if (pinnedTriggerBtn && pinnedTriggerBtn !== btn) return;
        clearTimeout(hoverHideTimer);
        hoverShowTimer = setTimeout(() => {
            if (!pinnedTriggerBtn) {
                showPopoverForButton(btn, meta, false);
            }
        }, 110);
    });

    btn.addEventListener('mouseleave', () => {
        clearTimeout(hoverShowTimer);
        if (!pinnedTriggerBtn) {
            scheduleHidePopover();
        }
    });

    btn.addEventListener('focus', () => {
        if (!pinnedTriggerBtn) {
            showPopoverForButton(btn, meta, false);
        }
    });

    btn.addEventListener('blur', () => {
        if (!pinnedTriggerBtn) {
            scheduleHidePopover();
        }
    });

    return btn;
}

function showPopoverForButton(btn, meta, isPinned) {
    if (!popoverEl) return;

    if (activeTriggerBtn && activeTriggerBtn !== btn) {
        activeTriggerBtn.classList.remove('active');
        activeTriggerBtn.setAttribute('aria-expanded', 'false');
    }

    activeTriggerBtn = btn;
    btn.classList.toggle('active', Boolean(isPinned));
    btn.setAttribute('aria-expanded', 'true');

    popoverEl.replaceChildren();

    const header = document.createElement('div');
    header.className = 'info-popover-header';

    const titleEl = document.createElement('div');
    titleEl.className = 'info-popover-title';
    titleEl.textContent = meta.title;
    header.appendChild(titleEl);

    if (isPinned) {
        const closeBtn = document.createElement('button');
        closeBtn.type = 'button';
        closeBtn.className = 'info-popover-close';
        closeBtn.setAttribute('aria-label', 'Close info');
        closeBtn.textContent = '✕';
        closeBtn.addEventListener('click', e => {
            e.stopPropagation();
            hidePopover();
        });
        header.appendChild(closeBtn);
    }
    popoverEl.appendChild(header);

    if (meta.param) {
        const paramCode = document.createElement('code');
        paramCode.className = 'info-popover-param';
        paramCode.textContent = meta.param;
        popoverEl.appendChild(paramCode);
    }

    const bodyEl = document.createElement('div');
    bodyEl.className = 'info-popover-body';
    bodyEl.textContent = meta.body;
    popoverEl.appendChild(bodyEl);

    if (meta.recommendation) {
        const tipEl = document.createElement('div');
        tipEl.className = 'info-popover-tip';
        tipEl.textContent = meta.recommendation;
        popoverEl.appendChild(tipEl);
    }

    popoverEl.hidden = false;
    positionPopover(btn);
}

function positionPopover(anchorBtn) {
    if (!popoverEl || popoverEl.hidden) return;

    const rect = anchorBtn.getBoundingClientRect();
    const popRect = popoverEl.getBoundingClientRect();
    const margin = 10;
    const gap = 8;

    let left = rect.left + (rect.width / 2) - (popRect.width / 2);
    left = Math.max(margin, Math.min(window.innerWidth - popRect.width - margin, left));

    let top = rect.bottom + gap;
    if (top + popRect.height > window.innerHeight - margin && rect.top - gap - popRect.height >= margin) {
        top = rect.top - popRect.height - gap;
    }

    popoverEl.style.left = `${Math.round(left)}px`;
    popoverEl.style.top = `${Math.round(Math.max(margin, top))}px`;
}

function scheduleHidePopover() {
    clearTimeout(hoverHideTimer);
    hoverHideTimer = setTimeout(() => {
        if (!pinnedTriggerBtn) {
            hidePopover();
        }
    }, 150);
}

export function hidePopover() {
    clearTimeout(hoverShowTimer);
    clearTimeout(hoverHideTimer);
    if (activeTriggerBtn) {
        activeTriggerBtn.classList.remove('active');
        activeTriggerBtn.setAttribute('aria-expanded', 'false');
    }
    activeTriggerBtn = null;
    pinnedTriggerBtn = null;
    if (popoverEl) {
        popoverEl.hidden = true;
    }
}

function bindGlobalDismissListeners() {
    document.addEventListener('click', e => {
        if (!popoverEl || popoverEl.hidden) return;
        if (popoverEl.contains(e.target)) return;
        if (e.target.closest && e.target.closest('.info-btn')) return;
        hidePopover();
    });

    document.addEventListener('keydown', e => {
        if (e.key === 'Escape' && popoverEl && !popoverEl.hidden) {
            e.stopPropagation();
            hidePopover();
        }
    });

    window.addEventListener('scroll', () => {
        if (activeTriggerBtn && popoverEl && !popoverEl.hidden) {
            if (!document.body.contains(activeTriggerBtn) || activeTriggerBtn.offsetParent === null) {
                hidePopover();
            } else {
                positionPopover(activeTriggerBtn);
            }
        }
    }, true);

    window.addEventListener('resize', () => {
        if (activeTriggerBtn && popoverEl && !popoverEl.hidden) {
            positionPopover(activeTriggerBtn);
        }
    });
}
