# GameCloud interview guide

## 30-second pitch

I built GameCloud, a control plane for Minecraft servers. It uses Spring Boot and PostgreSQL to coordinate Docker and an opt-in AWS provider. It verifies that players can connect, keeps checksum-verified backups, and shuts down empty servers. I tested recovery with two workers by killing the game container, deleting its world volume, and verifying that a block survived on the replacement.

## Two-minute explanation

A server can look healthy to Docker while Minecraft is still generating a world. Losing a container can also make a backup critical to recovery. GameCloud handles both through a shared database. When the dashboard requests a start, the API validates ownership and stores the operation. A Java worker claims it, creates the runtime through a provider interface, and updates the record when a Minecraft protocol probe succeeds. Spring Boot supplied the HTTP, security, configuration, scheduling, and telemetry pieces I needed. Java's AWS SDK let the cloud provider use typed requests and the same application lifecycle.

Both replicas share PostgreSQL. An advisory lock serializes each server's work, a renewable row lease permits takeover, and a fencing token rejects stale database writes. External calls can still finish after their caller loses the lease. Docker uses stable names, while EC2 uses stable client tokens and generation tags to make retries safe. Recovery verifies the saved archive before starting a replacement. For idle shutdown, the worker checks for fresh zero-player data, closes admission, rechecks, and persists a verified backup before stopping compute.

I tested real Minecraft, PostgreSQL and Docker locally. The median recovery was 29.51 seconds across five local fault trials. The AWS design adds restricted networking, S3, SSM, and two independent lease paths. I describe the AWS integration as pending until I can show real API responses, a successful restore, and account-level cleanup.

## Architecture walkthrough

1. **Browser to API.** React polls resource-specific endpoints through Nginx. An HTTP 202 signals recorded intent. JDBC-backed sessions and CSRF protection carry authentication across replicas.
2. **API to PostgreSQL.** A transaction checks ownership and quotas, then writes intent with a revision and stable operation ID. Flyway orders the schema changes for servers, archives, activity, claims, and sessions.
3. **Worker claim.** The scheduler chooses pending work per server. A PostgreSQL advisory lock and renewable leased row coordinate processes. Fencing authorizes guarded updates even after contention or takeover.
4. **Provider call.** Docker creates a container with a persistent world volume. AWS requests a tagged EC2 instance in the Terraform VPC. In both cases, the Minecraft status protocol determines readiness. The EC2 guest uses SSM as a management channel over HTTPS.
5. **Backup and recovery.** The worker flushes saves, builds an archive, verifies its size and SHA-256, then records the usable recovery point. Restore stages safe entries into the destination while it is offline. The game starts after the restore checkpoint is committed.
6. **Optimization and observability.** Player samples gate idle shutdown. Usage tracks confirmed observations and reports estimated costs. Micrometer records app measurements, Prometheus scrapes, and Grafana presents them. The application operation history shows server-specific retries and recovery events.
7. **Limits.** Shared PostgreSQL and one local Docker daemon remain important capacity and failure boundaries. A backup can lose changes since its capture. AWS emergency termination can override availability in favor of keeping the lease bounded.

## Source files to learn first

| File | Follow this path |
| --- | --- |
| [ServerService.java](../backend/src/main/java/dev/gamecloud/service/ServerService.java) | Ownership, quota enforcement and accepted operations |
| [LifecycleWorker.java](../backend/src/main/java/dev/gamecloud/service/LifecycleWorker.java) | Intent to provider call, readiness and failure |
| [ClaimStore.java](../backend/src/main/java/dev/gamecloud/reliability/ClaimStore.java), [WorkerCoordinator.java](../backend/src/main/java/dev/gamecloud/reliability/WorkerCoordinator.java), [WorkerFence.java](../backend/src/main/java/dev/gamecloud/reliability/WorkerFence.java) | What happens when two workers see the same operation |
| [WorldCoordinator.java](../backend/src/main/java/dev/gamecloud/world/WorldCoordinator.java), [WorldArchive.java](../backend/src/main/java/dev/gamecloud/world/WorldArchive.java) | Backup checkpoints, checksum checks and safe restore |
| [IdleShutdown.java](../backend/src/main/java/dev/gamecloud/operations/IdleShutdown.java), [RecoveryService.java](../backend/src/main/java/dev/gamecloud/reliability/RecoveryService.java) | Admission gates, failure decisions and replacement policy |
| [AwsProvider.java](../backend/src/main/java/dev/gamecloud/infrastructure/aws/AwsProvider.java), [AWS IAM policies](../infrastructure/terraform/modules/foundation/iam.tf) | Stable EC2 identity and separation of runtime permissions |
| [Dashboard](../frontend/src/main.tsx), [API client](../frontend/src/api.ts) | Polling, lifecycle controls and operational feedback |

## Interview questions

**Why use a database-backed worker instead of a queue?** PostgreSQL already holds the sources of truth for authorization, lifecycle and history. One transaction can record an operation and its metadata. A separate broker would aid fan-out at higher volume but would add delivery and transactional boundaries for this sandbox.

**Is the worker exactly-once?** The system records one accepted checkpoint per claim and allows retried external operations. A provider request can complete even if the response is lost. Deterministic resource identity, idempotent provider calls and observed-state reconciliation let the next worker converge.

**How did you prove world restoration?** The smoke tests wrote identifiable blocks via RCON, deleted the owned source volume, restored into a fresh volume and verified both protocol readiness and the expected block coordinates.

**Why can idle shutdown stop after observing zero players?** A zero observation alone starts the countdown. Before shutdown, the worker temporarily closes admission and rechecks active players. A failed sample or an already admitted player blocks shutdown.

**How do you defend the AWS cost claim?** The local benchmark measures confirmed stopped time against a matched always-on server. AWS charges are modeled separately. The design restricts hardware, uses a fixed lease and an independent janitor, and requires verified termination before replacement.

**What would you change for a wider deployment?** Protect and externalize the dashboard and metrics plane, add account recovery and tighter distributed rate limits, separate host permissions from application code, and validate concurrent load across several Docker hosts and cloud regions. Each change adds operational costs beyond the current local-first model.

## Core concepts

- **Containers and volumes** answer two different questions. The container packages the game runtime. The volume holds the files you want to keep when the container is replaced.
- **State machines** specify which operations are valid in each state. A running container still needs to pass a game-level health check before players can connect.
- **Asynchronous work** makes slow operations practical. A 202 means the request was saved. The worker does the slow part while the dashboard polls.
- **Idempotency** lets a caller safely repeat an operation. GameCloud returns the same pending start for a duplicate and checks for the existing resource before creating another.
- **Reconciliation** compares PostgreSQL's recorded intent with Docker's observed state. When a container exits, the worker changes the record to FAILED.
- **Concurrency** is managed with short row locks, revision checks, and per-server serialization. Docker itself allocates ports from the actual network namespace.
- **Provider abstraction** lets lifecycle code request a server without implementing Docker commands. A cloud provider could fulfill the same operations with different infrastructure.
- **Testing** uses mocks to exercise failures and real PostgreSQL and Minecraft to validate integration behavior. A Minecraft protocol response verifies more than a running process or an open TCP port.

## Phase 2

- **Authentication** verifies who is signing in. **Authorization** checks whether that account owns a particular server. Querying by owner protects list, status, logs, and mutations consistently.
- **Password hashing** makes offline guesses expensive. The browser uses an opaque session cookie. A CSRF token shows the client could read the application's response before sending a mutation.
- **A VPC** is an isolated AWS network. A subnet assigns addresses, a route table sends eligible traffic to an Internet Gateway, and a security group limits which connections can reach the instance.
- **IAM roles** grant temporary authority. The controller operates on deployment-tagged resources. The instance profile gives the guest a separate identity for Systems Manager transport. Its temporary transfer URLs grant access to individual backup objects. IMDSv2 requires a token to query guest metadata.
- **Terraform** tracks shared, long-lived infrastructure. The SDK launches short-lived game instances without rewriting the VPC.
- **Idempotency** handles ambiguous launches. The stable EC2 client token and resource tags let the worker retry and recover the same instance after a timeout.
- **Leases** cap the time a game can occupy cloud resources. The independent janitor expires instances even if the backend is offline. Budget notifications can arrive after charges accrue.
- **Readiness** is measured by whether Minecraft responds to its wire protocol. An EC2 instance can be running before the game is accepting connections.

## Phase 3

- **Separate storage from compute.** A game server can be deleted to stop compute charges, while its world archive remains in a filesystem or S3 bucket. PostgreSQL keeps ownership and integrity metadata.
- **Object storage** addresses complete objects by key. A presigned URL grants one temporary operation. The Minecraft guest has no general bucket access.
- **Consistency** starts with flushing Minecraft, then pausing normal saves while reading world files. Resuming saves in the same scoped script helps avoid leaving the world unsaved after a failed archive.
- **Compression and integrity** serve different purposes. Gzip reduces bytes and verifies a CRC. SHA-256 compares the archive against the recorded recovery point. Safe tar validation protects the filesystem when extracting it.
- **Staged restoration** prepares a replacement while Minecraft is offline. The marker identifies a successful switch so a retried job can finish without replacing the same world twice.
- **RPO** asks how much recent progress could be lost. **RTO** asks how long recovery takes, including game readiness after the restore. A verified restore test tells you more than a backup timestamp.
- **Retention and cost** limit recovery points and object age. With S3 versioning, deleting the current version in the app can leave older versions billable until lifecycle cleanup.
- **Failure boundaries** matter. A normal delete stops when its backup fails, while an independent cloud lease can terminate a host even when the backup system is unavailable.

## Phase 4

- **An empty server and a failed probe are different outcomes.** Treat only a fresh zero as evidence that an idle timer can advance.
- **Recheck at the boundary.** A player can join after the scheduler observes zero. Closing admission and checking again protects the game world and gives already admitted players precedence.
- **Make irreversible steps resumable.** Persist a verified backup checkpoint before stopping compute. A retry can inspect and finish the same operation, even after a process restart.
- **Separate logical identity from infrastructure identity.** A server UUID groups configuration, backups, and history. An infrastructure generation gives each replacement its own idempotent provisioning token.
- **Measure observations and model scenarios explicitly.** Runtime is observed from provider data. Costs apply a configurable rate to that runtime and to a matching always-on window. Player activity between conflicting observations remains unknown.
- **Deduplicate incidents in the database.** A partial unique index keeps one open incident while preserving resolved history. Separate operational alerts from raw polling errors.
- **Keep emergency controls independent.** An expiring infrastructure lease still ends even if the controller or backup system is unhealthy. The last verified backup is the available recovery point.

## Phase 5

- **A claim is a database decision.** A conditional write picks one worker. The renewal timer keeps ownership alive during long provider calls, and an expired row can be reclaimed.
- **A fencing token identifies an attempt.** Every guarded state mutation checks that token. An old process can finish a request later, so provider idempotency and reconciliation still matter.
- **Separate failure detection from recovery.** A network error is ambiguous. Confirm the provider state before destroying anything, cap attempts, and preserve a recovery point before replacing infrastructure.
- **Observability explains what happened using data.** Micrometer instruments the application. Actuator exposes the measurements. Prometheus samples them, and Grafana queries and plots them. Low-cardinality labels keep the metric store manageable.
- **The outbox connects a database event to external delivery.** It prevents multiple queued notifications for the same incident and records delivery retries. A remote acceptance followed by a lost response can still be ambiguous.
- **Benchmark one bottleneck at a time.** SQL claim contention and a lightweight HTTP route reveal useful limits for those components. A real Minecraft drill measures recovery readiness and data integrity under a different workload.

## Phase 6 talking points

- **Describe by ID after filtered inventory misses.** EC2 uses eventual consistency, so an empty list or an ID-not-found response during termination is ambiguous. The replacement path requires affirmative termination and preserves the original deadline.
- **Set limits at multiple layers.** Combine the logical-server quota and recovery generation cap with a guest timer, a scheduled janitor, restricted IAM and a manual cutoff. A cost estimate and AWS budget notifications are planning tools.
- **Show evidence with boundaries.** Keep a redacted event timeline for the approved cloud drill. Include the two generation IDs, the lease timestamp, checksum match, protocol readiness, and cleanup queries. A short demo of the local dashboard and recovery drill can accompany it. Report each measured stage with sample size and keep actual billing separate from estimated usage.

## Résumé entries

**GameCloud | Minecraft Infrastructure Control Plane**

Java 21, Spring Boot, React, TypeScript, PostgreSQL, Docker, AWS SDK, Terraform, Prometheus, Grafana

- Built a Java and React control plane that automates Minecraft provisioning on Docker and defines an opt-in AWS sandbox with Terraform, scoped IAM, and encrypted storage.
- Implemented SHA-256-verified backups and PostgreSQL worker leases with fencing, restoring a deleted Docker world to protocol readiness in a 29.51-second median across five local fault trials.
- Added player-aware shutdown with a verified backup gate, reducing observed compute runtime by 14.91–17.37% versus a matched always-on server in two short local trials.

**Repository description** · Self-hosted Minecraft infrastructure control plane with durable workers, verified world recovery, and player-aware idle shutdown.

## Prioritized study plan

1. **Run the product.** Create and start a local server. Follow one HTTP request from the dashboard through the API and database to the Docker provider. Explain the difference between accepted intent, a running container, and Minecraft protocol readiness.
2. **Trace recovery with two workers.** Read the claim store, worker coordinator, and fence. Draw a timeline where a worker loses its claim after a provider call, then explain what the replacement worker can verify and safely retry.
3. **Reproduce the world and idle tests.** Identify the backup checksum checkpoint, offline restore boundary, and final admission recheck. Read the benchmark inputs and practice explaining why the measured local runtime reduction is a different quantity from estimated AWS spend.
4. **Review the AWS trust boundaries.** Walk through the Terraform network, role separation, SSM workflow, private S3 transfers, lease janitor, and teardown checks. Describe the evidence that a live test would need before claiming cloud verification.
5. **Practice the pitch and one deep dive.** Give the short pitch without notes, then choose worker fencing or backup recovery and explain one trade-off, one failure case, and one test that verifies the behavior.
