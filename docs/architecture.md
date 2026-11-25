# GameCloud architecture

~~~mermaid
flowchart LR
    Browser --> Nginx["Nginx on localhost"]
    Nginx --> Security["Spring Security session and CSRF"]
    Security --> API["Spring REST and OpenAPI"]
    API --> DB[("PostgreSQL with Flyway")]
    Worker["Lifecycle worker"] --> DB
    API --> Provider["Infrastructure provider"]
    Worker --> Provider
    Adapter["Minecraft adapter"] --> Provider
    Provider --> AWS["EC2 provider"]
    AWS --> Instance["EC2 with Docker and Minecraft"]
    LeaseJanitor["EventBridge + Lambda"] --> Instance
    Provider --> Docker["Docker Engine"]
    Docker --> Minecraft["Minecraft Java container"]
    Minecraft --> Volume[("World volume")]
    API --> WorldJobs["Backup and restore requests"]
    Worker --> WorldJobs
    WorldJobs --> DB
    WorldJobs --> Local["Local archives"]
    WorldJobs --> S3[("Private S3 bucket")]
    WorldJobs --> SSM["Scoped SSM command"]
    SSM --> Instance
    Player["Minecraft client"] -->|Loopback port| Minecraft
~~~

1. React fetches configuration options, then submits a name, version, heap, player cap, and EULA decision. Spring validates the body and allowlist. A PostgreSQL inventory lock serializes concurrent capacity checks and inserts.
2. Create returns a CREATED record. Start locks the server row and persists PROVISIONING with a pending START. Duplicates reuse the pending operation. Conflicts return 409.
3. The worker processes pending operations and monitors RUNNING records. A bounded executor and an in-process guard serialize work per server. Database revision checks prevent stale observations from overwriting newer API requests.
4. The Docker provider creates labeled resources using deterministic UUID-based names. Docker allocates a unique loopback port. The worker records the address after the Minecraft health check passes. Live status and bounded logs come directly from Docker.
5. The worker resumes interrupted operations against existing resources. A confirmed exit reconciles RUNNING to FAILED. Transient Docker inspection errors preserve the last known state until the daemon is reachable.
6. Failed starts attempt to stop partial containers and preserve world data and logs. Delete removes the verified container and then its world volume before persisting the DELETED tombstone.

~~~mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> PROVISIONING: start
    STOPPED --> PROVISIONING: start
    FAILED --> PROVISIONING: retry
    PROVISIONING --> STARTING: container started
    STARTING --> RUNNING: Minecraft ready
    RUNNING --> STOPPING: stop or restart
    STOPPING --> STOPPED: stop complete
    STOPPING --> PROVISIONING: restart continues
    PROVISIONING --> FAILED: infrastructure error
    STARTING --> FAILED: exit or timeout
    RUNNING --> FAILED: unhealthy or exited
    STOPPING --> FAILED: stop error
    CREATED --> DELETING: delete
    RUNNING --> DELETING: delete
    STOPPED --> DELETING: delete
    FAILED --> DELETING: delete
    DELETING --> FAILED: cleanup error
    DELETING --> DELETED: resources removed
    DELETED --> [*]
~~~

## Trade-offs and AWS extension

PostgreSQL is the durable operation store. A bounded, scheduled worker is sufficient for four servers. Backend replicas share PostgreSQL claims and fencing checks. Docker owns host port allocation. PostgreSQL stores the last observed port, which can change across starts.

The provider invokes Docker using argument vectors without a shell. Ownership labels prevent accidental collisions under trusted use. A Docker administrator can modify labels and has broad daemon control.

## Identity and ownership

Registration stores a BCrypt password hash. Login verifies it and creates a fresh backend session. The browser holds an opaque HTTP-only cookie and requests a CSRF token before mutation. Inventory and direct lookups have owner predicates at the repository boundary. Cross-owner requests receive 404 before the provider is called. Legacy records remain unassigned until an operator assigns them.

Local Compose serves the management console on loopback. TLS and secure cookies are needed for any separate external management deployment. Rate limits apply per backend process. Sessions live in PostgreSQL, so backend replicas share authentication state. Account recovery remains future work.

## EC2 lifecycle and Terraform boundaries

Phase 2 routes each server to its persisted hosting provider. AWS-disabled mode creates no EC2 client. Terraform defines the shared subnet, security groups, roles, and lease janitor. The application creates and manages individual game instances.

The database stores the hosting configuration and immutable lease deadline. AWS launch requests use a stable per-server client token, deployment and server ownership tags, a fixed AMI, a standard-credit T3 instance type, IMDSv2, and an encrypted auto-deleted root disk. The worker rediscovers the instance by tags after interruption and refuses conflicting identities. Cloud-init installs Docker and the world agent, then creates an offline Minecraft container with an online-mode player allowlist. SSM applies a selected restore point before the worker starts the game.

A Minecraft TCP status exchange verifies the game version before reporting RUNNING. Stop uses EC2 stop, start reuses stopped instances, and deletion waits for EC2 termination. Throttling and transport errors retry within the lease. Failed starts attempt termination. A periodic inventory check reports deployment-tagged instances without a current server record.

The application, a guest timer, and a Terraform-managed EventBridge/Lambda janitor enforce the deadline. The janitor covers management outages and stopped instances. Quotas count every active cloud record, including stopped and failed servers, until deletion. AWS account charges may lag cleanup.

Cloud instances use one public subnet, no NAT gateway, restricted TCP 25565 ingress, and HTTPS egress. The management backend's source IP must be in the ingress CIDRs so it can check readiness. EBS world data persists through stop and start and is erased on termination. Verified S3 archives remain available until storage retention or explicit deletion. EC2 console output is eventually consistent and may be incomplete.

## World recovery lifecycle

~~~mermaid
stateDiagram-v2
    [*] --> Queued
    Queued --> Capturing
    Capturing --> Capturing: worker retry or replay
    Capturing --> Stored: atomic file or conditional S3 upload
    Stored --> Verified: validate archive and SHA-256
    Capturing --> Failed: flush or upload failure
    Stored --> Failed: integrity failure
    Verified --> RestoreQueued: owner and compatibility checks
    RestoreQueued --> Staged: retrieve, verify and extract offline
    Staged --> Restored: rename staged world
    RestoreQueued --> RestoreFailed: missing or corrupt archive
    Staged --> RestoreFailed: extraction or disk failure
    Verified --> Retired: delete or expire when unpinned
~~~

PostgreSQL records jobs before external I/O. Server-row locks serialize backup, restore, and lifecycle admission, and a single worker serializes external operations for each server. The account quota lock reserves capacity before returning 202. A repeat request for a pending backup returns its existing ID. On restart, a creating job checks the object store before capturing again. A restore stays pinned until it completes or fails, and its stable marker makes a committed directory switch replayable.

Live capture uses RCON save-off and save-all flush. A bounded world script re-enables saving on ordinary failure and completion. A killed Minecraft process or guest can interrupt this process. The snapshot corresponds to the flush, so play after that flush may require a more recent backup. Only the vanilla world directory is archived. Configuration, credentials, and plugins are excluded.

A normal destructive delete is gated by a verified backup. AWS stop also takes a backup while the agent is available. Backup failure preserves compute for an operator retry. Independent emergency termination still enforces lease expiry and can lose progress. The local executor is bounded. Phase 5 adds durable claims and fencing for multiple backend replicas.

S3 stores private objects by account and backup UUID. The controller verifies owner and version before issuing an eight-minute GET or a conditional PUT signed for the exact key, compressed length, and SHA-256. The guest has limited SSM transport permissions and receives no general S3 permission. The command document permits only fixed world actions on deployment-tagged EC2 instances. S3 lifecycle expiration handles abandoned objects, and local cleanup scans old untracked archives and partial files. S3 versioning retains deleted bytes until noncurrent expiry.

## Phase 4 player-aware lifecycle

~~~mermaid
stateDiagram-v2
    [*] --> Starting
    Starting --> Observed: Minecraft readiness verified
    Observed --> Counting: current zero-player sample
    Counting --> Observed: reconnect, stale sample, failure, pause
    Counting --> Admission: timeout and fresh zero under row lock
    Admission --> Observed: player arrived or gate unavailable
    Admission --> BackingUp: empty whitelist and fresh RCON zero
    BackingUp --> Observed: backup fails and gate reopens
    BackingUp --> Committed: backup verified and checkpoint persisted
    Committed --> Hibernated: provider confirms stop or termination
    Hibernated --> Starting: resume same logical ID
    Counting --> EmergencyExpiry: independent AWS lease
    Admission --> EmergencyExpiry: independent AWS lease
    BackingUp --> EmergencyExpiry: independent AWS lease
~~~

The existing single worker owns world I/O and provider operations per server. PostgreSQL records each observation, idle timer, policy, and gate checkpoint. API calls and automated admission queue lifecycle changes under the same server-row lock. The worker reads Docker counts from RCON inside the owned container and AWS counts from its status protocol. A failed parse or connection increments failures and clears the timer. A long gap restarts the timer at the next healthy observation. Player counts are collected without storing player names.

The final gate saves the original vanilla whitelist state inside the owned volume, empties the list, verifies that the whitelist is active and empty, and samples RCON again. Automation refuses operator-enabled worlds, since operators can bypass the whitelist. The gate requires a non-kicking whitelist configuration so a connection admitted just before the gate can be observed and preserved. New AWS launches carry the gate-capability tag. Earlier instances retain manual lifecycle behavior. The app hides the join address during idle shutdown, and the game rejects new player logins. A disk marker allows recovery after a backend restart. A durable DB checkpoint prevents recapturing a completed backup if stop or terminate needs retry.

Docker stop preserves infrastructure and the world volume. AWS stop preserves EBS and the original emergency deadline. AWS terminate clears the runtime identifiers only after confirmed deletion, then increments a durable generation. Resume pins a verified compatible backup, issues a stable EC2 client token for the new generation, and restores before Minecraft starts. Expired or missing recovery points block silent generation of a different world. The independent janitor remains authoritative at lease expiry.

Compute sessions persist provisioning, running observations and confirmed terminal state, immutable hosting configuration, and the reason the session ended. Player classification uses only adjacent successful samples within 15 seconds and leaves mixed edges unclassified. A same-hardware always-on counterfactual uses each server’s own observation window. Rates are configurable planning assumptions. Storage and IPv4 are estimated separately from compute.

Operational alerts use a partial unique index to keep one open incident per scope and kind. A fresh healthy response, successful backup, or resolved quota can close its incident. Alerts and the activity timeline rely on application-observed events. Docker daemon administrators, game operators, and simultaneous changes made outside GameCloud remain trusted actors. Phase 5 extends this design with the PostgreSQL worker claims described below.

## Phase 5 coordination and failure recovery

~~~mermaid
flowchart LR
    UI[Authenticated dashboard] --> Gateway[Local gateway]
    Gateway --> A[Backend replica A]
    Gateway --> B[Backend replica B]
    A --> DB[(PostgreSQL sessions, claims, history)]
    B --> DB
    DB --> Work[One active claim per server]
    Work --> Runtime[Docker or EC2]
    Work --> Archive[Local storage or S3]
    A --> Metrics[Protected Actuator]
    B --> Metrics
    Metrics --> Prometheus
    Prometheus --> Grafana
    DB --> Outbox[Optional paced alert outbox]
~~~

The worker holds a PostgreSQL session advisory lock for each server while it performs a work step. Each step also claims a row with a renewable token and an expiry. An operation keeps its ID across state transitions. The token is checked before provider mutations and under a short database transaction before guarded state changes. Claim history and release are committed together. A replacement claims a released or expired lease and resumes persisted lifecycle or world state. Exponential backoff is capped, and five classified transient failures exhaust an operation retry budget. Normal readiness waits are distinct from retries.

A healthy advisory session can delay takeover even after the row lease expires. This favors serialized effects. If the database connection is lost during an external call, the previous request may still be executing when the new worker claims the row. Database fencing protects metadata and checkpoints. AWS client tokens and generation tags, Docker's deterministic resource names, exclusive world scripts, and conditional object writes protect retried provider operations. The execution model permits retries and reconciliation after uncertain external effects.

~~~mermaid
stateDiagram-v2
    [*] --> Ready
    Ready --> Suspect: provider observation failed
    Suspect --> Ready: healthy observation
    Suspect --> Confirmed: confirmed exit or repeated degraded observations
    Ready --> Confirmed: Docker exit
    Confirmed --> Incident: persist failure and alert
    Incident --> Blocked: policy disabled or unsafe replacement
    Incident --> Claimed: eligible bounded recovery
    Claimed --> Reconciled: inspect old infrastructure
    Reconciled --> Restore: replacement needs verified backup
    Reconciled --> Boot: surviving local volume
    Restore --> Boot: restore verified and applied
    Boot --> Ready: Minecraft readiness
    Boot --> Incident: limited retry
    Claimed --> Blocked: original lease expires
~~~

The cloud recovery worker waits for the old instance to be absent and requires at least two minutes left in the original lease before reserving replacement. It increments hosting generation without extending the lease or reserving a separate tenant slot. A still-active degraded EC2 instance is escalated for operator review. Expiry remains independent in the AWS janitor. Intentionally stopped servers are ineligible. Recovery attempts reset only after ten minutes of verified readiness in the healthy session.

Micrometer exposes HTTP request latency and status, operation, provisioning, backup and restore timers, reconciliation errors, retries, workers, and game counts. Hibernation and recovery are operation kinds. Labels use bounded categories and carry no owner or server identifiers. The in-app monitoring endpoint checks ownership before Docker stats. Main logs use ECS JSON with HTTP correlation, operation and worker IDs. Provider failure logging uses categories and avoids signed URLs and user credentials.

One backing PostgreSQL and one common Docker daemon are required for the bundled replica mode. Local archives need a common mounted volume. Separate workers on different Docker daemons must be assigned a provider route before sharing this worker pool. Session cookies are backed by JDBC, including across replica restarts. Outbox sends use an allowlisted HTTPS origin, no redirects, fenced durable delivery rows, bounded retry and a deployment-wide pace gate. A crash after Discord accepts a message may cause a replay.

## Phase 6 AWS preflight findings

- **EC2 consistency.** If deployment-tagged inventory misses a recorded instance, the provider describes its exact ID. It accepts explicit termination as evidence and retries ambiguous results. An active instance obtained through the fallback must still match the server, deployment, management, and generation tags. Long-stale records whose IDs have aged out of the EC2 API may need operator reconciliation.
- **Launch and quota.** Terraform restricts the controller's EBS launch authorization to encrypted 12 GiB gp3. SDK requests also require IMDSv2, use T3 Standard credits, and delete the root disk and ENI on termination. The controller uses a PostgreSQL inventory lock for logical-server quotas. The optional absolute recovery generation limit complements the existing per-incident retry policy, whose attempts can reset after stable readiness. Direct EC2 calls using the controller role sit outside the application's quotas.
- **Guest bootstrap and networking.** The t3.small game container is capped at 1.5 GiB with a 1 GiB JVM heap. The bootstrap verifies SSM Agent 3.3.2746.0 or later for environment-variable interpolation. The sole inbound rule admits Minecraft traffic from explicit source CIDRs. The guest needs outbound HTTPS for packages, Minecraft, SSM, and S3. Mutable package and image sources remain a supply-chain dependency.
- **Storage and leases.** Terraform restricts S3 to encrypted private storage and TLS, and the backend signs short-lived URLs per backup key and transfer method. SSM history and the trusted Docker host remain sensitive. Versioning means physical storage may exceed logical quotas. The guest timer and the scheduled AWS janitor operate independently of worker availability. The janitor uses the earlier of lease tag expiry and the configured EC2 launch-age ceiling on each poll. AWS API or scheduling delays can delay cleanup.
- **Credential review.** The AWS provider defaults to disabled. The Compose override requires a session token and forwards controller credentials only at runtime. A pattern scan of the project source found no AWS access key IDs or private-key blocks. This was a local source scan.
- **Verification scope.** Local tests cover request construction, EC2 consistency handling, ownership checks and durable coordination. Actual IAM enforcement, SSM connectivity and restore, t3.small memory headroom, lease execution, and AWS teardown require the approved cloud drill.
