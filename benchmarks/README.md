# Local world recovery benchmark

Two runs of the destructive recovery smoke test were completed on macOS 15.7.4, arm64, with Docker Engine 29.7.2. The Docker VM reported 10 CPUs and 7.75 GiB RAM. The Minecraft 1.21.11 image was cached. Each run used a newly generated vanilla world, a 1 GiB JVM heap, a 2-vCPU container limit, and an isolated PostgreSQL instance and archive volume.

The script uses a monotonic client clock from the HTTP request to the observed verified or restored status, polling every 0.5 seconds. Backup and restore timings include queue delay. The raw size is the sum of archived files before gzip. The compression ratio is raw bytes divided by stored bytes. Minecraft startup is measured separately from archive restoration.

| Run | Backup | Uncompressed bytes | Stored bytes | Ratio | Duration |
| --- | --- | ---: | ---: | ---: | ---: |
| 1 | Diamond block | 2,457,493 | 372,219 | 6.602× | 2.629 s |
| 1 | Gold block | 2,471,782 | 391,732 | 6.310× | 2.090 s |
| 2 | Diamond block | 2,457,903 | 422,983 | 5.811× | 1.687 s |
| 2 | Gold block | 2,468,179 | 425,204 | 5.805× | 1.577 s |

| Run | New server restore | Stopped server replacement | Start restored server to playable |
| --- | ---: | ---: | ---: |
| 1 | 1.614 s | 0.538 s | 34.633 s |
| 2 | 1.107 s | 3.112 s | 64.553 s |

In each run, deleting the source server created and verified a shutdown recovery point and removed the source container and volume. Minecraft protocol checks confirmed readiness after restoration. Actual in-game block queries verified the diamond block in the new server, then the gold block after replacing its stopped world. The observed timings describe these small local worlds only. Larger archives, remote S3 traffic, and EC2 bootstrap can change recovery time.

Run from the repository root on a disposable Compose project, after explicitly accepting the Minecraft EULA for the test worlds.

~~~bash
export COMPOSE_PROJECT_NAME=gamecloud-recovery DASHBOARD_PORT=18383 GAMECLOUD_AWS_ENABLED=false
docker compose up -d --build
python3 -u scripts/world_recovery_smoke.py --accept-eula
docker compose down -v
~~~

## Phase 4 idle lifecycle benchmark

Run two matched Minecraft 1.21.11 servers with 1 GiB JVM heaps and identical Docker resource limits. The always-on control keeps its idle policy disabled. The treatment uses a 60-second idle timeout and a deliberate 20-second stopped interval before resume. Both use real Minecraft RCON and protocol responses. No players join. The script sets a real emerald block on the treatment and verifies it after resume. The second run verifies the control's container start timestamp is unchanged and probes its readiness at the end.

The benchmark runs on macOS 15.7.4 arm64 with Docker Engine 29.7.2, 10 Docker CPUs, 7.75 GiB Docker memory, cached Minecraft image, single backend, PostgreSQL, and local archive storage. The sample size is two independent matched runs with fresh worlds.

| Measurement | Run 1 | Run 2 |
| --- | ---: | ---: |
| Countdown observed to shutdown request | 59.720 s | 59.464 s |
| Detection lag after estimated deadline | — | 0.352 s |
| Queue to verified backup | 0.316 s | 0.330 s |
| Shutdown request to stopped | 7.199 s | 9.926 s |
| Resume request to verified readiness | 23.202 s | 40.080 s |
| Backup size | 363,727 bytes | 518,165 bytes |
| Matched experiment window | 115.288 s | 134.653 s |
| Confirmed stopped time before resuming | 20.023 s | 20.081 s |
| Conservative compute runtime reduction | 17.368% | 14.913% |

Detection lag compares the first observed STOPPING response with the previously published deadline. Run 1 did not record deadline lag. The backup duration is the database interval between queue and verification. Other timestamps use the script's monotonic clock. The conservative runtime reduction divides confirmed stopped time by the common comparison window. It excludes any additional savings during startup or shutdown. The treatment backed up and resumed successfully in both runs. Startup uses an existing Docker volume rather than restoring the backup to replacement infrastructure. Separate recovery smoke tests above cover restoration onto a fresh world volume. Positive player counts and reconnect races use controlled tests. No authenticated client joined the benchmark servers.

These are local runtime measurements from a deliberately short experiment. Equivalent AWS compute savings depend on the deployment window, idle duration, fixed instance type, per-hour rate, and other service charges. No AWS resources were provisioned for these measurements.

~~~bash
export COMPOSE_PROJECT_NAME=gamecloud-idle-benchmark DASHBOARD_PORT=18484 GAMECLOUD_AWS_ENABLED=false
docker compose up -d --build
python3 -u scripts/idle_lifecycle_smoke.py --accept-eula
docker compose down -v
~~~

Use --off-seconds to vary the treatment's stopped interval. Keep the server specifications and comparison window matched.

## Phase 5 failure recovery and contention

Two runs used an arm64 Mac with macOS 15.7.4 and Docker Engine 29.7.2. Docker reported 10 CPUs and 7.75 GiB RAM. The disposable stack used two Java 21 backend replicas, PostgreSQL 17, a shared archive volume, and a Minecraft 1.21.11 server with a 1 GiB JVM heap. Run 2 also collected Prometheus metrics from both replicas.

The driver killed both management processes while the server was starting, reused the same session after restart, and verified Minecraft readiness. It wrote a diamond block, verified an archive, killed the owned game container, removed its volume, enabled recovery, and verified the block in a single replacement after Minecraft reported ready.

| Measurement | Trial 1 | Trial 2 |
| --- | ---: | ---: |
| Restart of backend to observed Minecraft ready | 31.367 s | 21.439 s |
| Docker kill request to detected failure | 2.275 s | 2.364 s |
| Recovery enabled to replacement ready | 25.240 s | 39.704 s |
| Verified recovered archive | 405,837 B | 465,359 B |
| Synthetic HTTP requests per second | 408.68 | 749.69 |
| Synthetic HTTP median latency | 12.012 ms | 8.375 ms |
| Synthetic HTTP p95 latency | 23.062 ms | 18.127 ms |

HTTP measurements use 80 unauthenticated CSRF-bootstrap requests at concurrency eight after the world is restored. They exercise the local proxy, session creation, and PostgreSQL, with a warm stack. They are neither a gameplay workload nor production capacity estimates. Polling resolution bounds the reported readiness and detection timings.

Three PostgreSQL contention trials issued 48 claim attempts for one server with eight concurrent callers. There was one winner per trial. The observed batches took 25 ms, 23 ms, and 18 ms, approximately 1,920–2,667 claim attempts per second. A new worker claimed the abandoned row after 1.015–1.024 s using a deliberately short one-second database test lease. These measurements exclude Docker and AWS calls. The integration test also rejects stale tokens and a guarded metadata write after expiry. Runtime uses a 15-second renewable lease by default.

~~~bash
export COMPOSE_PROJECT_NAME=gamecloud-phase5-drill DASHBOARD_PORT=18585 GAMECLOUD_FAILURE_TEST=1 GAMECLOUD_AWS_ENABLED=false
docker compose up -d --build --scale backend=2
python3 -u scripts/failure_recovery_smoke.py --accept-eula
docker compose down -v
~~~

The script accepts only a disposable Phase 5 project name and verifies ownership labels before destroying its test container and volume. Use the opt-in only after accepting the Minecraft EULA for the test world. The broader test suite covers interrupted archive replay, failed uploads, duplicate provisioning, retry limits and ownership with controlled fixtures. No AWS provisioning or Discord send was part of the benchmark.

## Phase 6 cloud measurement protocol

No AWS drill has run. Cloud measurements and actual AWS billing are pending account setup and explicit provisioning approval. The [approved-run checklist and estimate](../infrastructure/terraform/README.md#phase-6-approval-gate) defines the environment and resource limits. The intended sample is one original and one sequential replacement in us-east-1, both Linux t3.small with a 1 GiB vanilla game heap.

| Measurement | Record these boundaries |
| --- | --- |
| EC2 provisioning | Accepted GameCloud start request to EC2 instance ID, then first EC2 running observation |
| Bootstrap | EC2 launch timestamp to successful cloud-init completion, with the guest reporting the installed SSM agent version |
| Minecraft readiness | Start request to a successful Minecraft status response, then successful allowlisted player join |
| S3 backup | Backup request to upload acknowledgement and recorded SHA-256 verification, with archive bytes |
| S3 restore | First restore command to verified archive apply and the original marker observed in-game |
| Replacement | Original termination requested and confirmed, then recovery queued, new EC2 ID, restore and Minecraft readiness |
| Worker interruption | Worker stopped to claim takeover and successful operation checkpoint |
| Termination and cleanup | Termination request to explicit termination, then last owned resource removed |
| Compute and cost | Each launch-to-termination interval, summed billable usage assumptions, and actual billing once the sandbox data settles |

Use UTC wall-clock events with a monotonic client timer for intervals. Record polling frequency, the AMI and image identifiers, the world size, and whether the second launch reused any cached data. Report missing or failed stages individually. Redact credentials, signed URLs, account IDs, and client addresses from public artifacts. One sandbox run measures that configuration and workload.

### Phase 6 local regression

One disposable Docker trial with two backends and Minecraft 1.21.11 passed the worker interruption and verified world recovery scenario. The backends took 20.99 seconds from forced interruption to confirmed Minecraft readiness. Failure took 0.72 seconds to detect and the recovered server took 20.17 seconds to respond after recovery was enabled. The verified archive was 330,123 bytes. The test confirmed the original diamond block after the old volume was removed. These are local measurements from one trial using the Phase 5 script and its polling intervals.

The separate idle control trial observed a 60.00-second countdown, 6.67 seconds from shutdown request to stopped, and 13.84 seconds from resume request to protocol readiness. The verified shutdown archive was 536,155 bytes, and the original emerald block survived. The control stayed up throughout the trial. The basic lifecycle, independent backup/restore script, and Chrome desktop and mobile regression also passed. All disposable test containers, world volumes, and Compose networks were removed.

## Phase 7 local verification and workload design

The fourth independent local fault-recovery trial used Minecraft 1.21.11, the same 1 GiB Java heap, and two workers. The client waited for protocol readiness after backend interruption (21.857 s) and after deletion of the original world volume and recovery (32.757 s). Detection took 2.282 s. The replacement verified the original diamond block from a 369,975-byte archive. The separate 80-request local CSRF workload at concurrency eight measured 18.740 ms median and 38.760 ms p95. It provides no estimate of gameplay request latency.

The fifth fault trial reran the same script after the Maven dependency patches. Worker interruption to readiness took 43.133 s, detection took 2.288 s, and recovery enabled to replacement ready took 29.513 s. The verified archive was 436,066 bytes. The local 80-request workload measured 12.616 ms median and 28.900 ms p95.

Across all five available fault trials, recovery-to-ready median was 29.513 s (range 20.169–39.704 s) and failure detection median was 2.282 s (range 0.715–2.364 s). Treat each range as observed variability. These trials used the same application, provider, and fault script, with ordinary local host load varying across runs.

The latest two verified local backups took 1.672 s and 2.612 s, and compressed by 5.537× and 5.505×. The new-server and stopped-server restores took 1.082 s and 2.709 s. The restored server took 24.763 s to reach protocol readiness. Across six comparable captures, median queue-to-verification time was 1.889 s (range 1.577–2.629 s), and median compression was 5.808× (range 5.505×–6.602×). These values describe small vanilla test worlds.

The extended idle-stop trial used a separate two-worker local stack and a predeclared 45-second stopped interval. The treatment was confirmed stopped for 45.067 s in a 160.655 s comparison window, or 28.052% of the control's elapsed runtime. Shutdown took 9.741 s and resume reached protocol readiness in 40.196 s. The server preserved the emerald block and produced a verified 519,298-byte archive. This was one short empty-server trial. Its duration differs from the matched 20-second trials above, so it is reported separately.

### Matched gaming-session protocol

For a more representative comparison, use two equivalent fresh worlds, the same Minecraft release, view distance, heap, player cap, and host. Start both servers before the measurement window. Have the same test clients repeat a prewritten ten-minute sequence of joining, moving through the pre-generated chunks, and placing blocks on each server. Alternate which server receives the first join across trials. Players then leave both servers for the same predeclared 5-, 20-, and 45-minute intervals. Keep the control active. Enable a one-minute idle policy on the treatment and resume it at the next scheduled play window. Record observed stopped intervals, readiness delays, verified archive bytes, and preserved markers. Repeat each interval at least three times and report any failed runs alongside the successful runs.

Compare the sum of intervals confirmed stopped with the matched elapsed runtime of the always-on control. Count physical running time if separately verified at the provider. Record S3 and other residual services separately for any AWS cost projection. The current short local trials use the actual idle state machine and confirm world preservation but do not include this authenticated-player workload. The longer trace remains a protocol for a future measured run.
