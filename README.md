# GameCloud

GameCloud is a self-hosted control plane for Minecraft Java Edition. It gives a small group one place to start and stop servers, keep portable world recovery points, and stop unused compute. The management dashboard runs on a trusted workstation. The local Docker provider is enabled by default, and AWS hosting is opt-in.

| Area | What it does |
| --- | --- |
| Server lifecycle | Records start, stop, restart, and delete requests in PostgreSQL and verifies readiness with the Minecraft protocol |
| World recovery | Verifies compressed backups with SHA-256, stages restores, and recovers worlds on a replacement runtime |
| Idle shutdown | Requires fresh zero-player observations, closes admission, checks again, and saves a verified recovery point before shutdown |
| Worker reliability | Coordinates replicas with PostgreSQL advisory locks, renewable claims, fencing tokens, and retryable provider operations |
| Operations | Shows player activity, runtime stats, operation history, recovery, usage estimates, and alerts |
| AWS sandbox | Defines a restricted Terraform foundation for EC2, S3, SSM, and an independent lease janitor |

**Stack** · Java 21, Spring Boot, Spring Security, PostgreSQL, Flyway, React, TypeScript, Vite, Nginx, Docker Compose, AWS SDK v2, Terraform, Micrometer, Prometheus, Grafana.

## Dashboard

![GameCloud server inventory showing a running local Minecraft server](docs/screenshots/server-inventory.png)

[Infrastructure monitoring](docs/screenshots/infrastructure-monitoring.png) · [Mobile monitoring](docs/screenshots/infrastructure-monitoring-mobile.png) · [Verified world backups](docs/screenshots/world-backups.png)

Screenshots use a disposable local account and real Docker server data.

## Run locally

From the repository root on a machine with Docker and Compose:

```bash
cp -n .env.example .env
docker compose up -d --build
docker compose ps
```

Open [GameCloud](http://127.0.0.1:8080/), register, and select **Create server**. Name the server, choose a Minecraft version and memory size, and accept the [Minecraft EULA](https://www.minecraft.net/eula) if you agree. Start the server, wait for the connection address, and join from Minecraft Java Edition. To try recovery, place a block, create a verified backup from **World recovery**, then use **Backups → Restore to new**. Stop individual game servers before `docker compose down` if you want them to stop with the dashboard. Game containers are managed separately from Compose.

Set `DASHBOARD_PORT` in `.env` if 8080 is in use. Use `DOCKER_SOCKET` for a nonstandard daemon socket. Keep the named database and archive volumes to retain metadata and recovery points. The [local infrastructure guide](infrastructure/README.md) describes the runtime and [Swagger UI](http://127.0.0.1:8080/swagger-ui/index.html) documents the API.

## Architecture

```mermaid
flowchart LR
    UI[React dashboard] --> Proxy[Nginx loopback endpoint]
    Proxy --> API[Spring Boot API and workers]
    API <--> DB[(PostgreSQL: intent, sessions, claims)]
    API --> Docker[Docker game containers]
    Docker --> Volume[(World volume)]
    API --> Local[(Local verified archives)]
    API -. opt-in .-> AWS[EC2 provider and SSM]
    AWS --> S3[(Private S3 recovery points)]
    API -. optional .-> Prom[Prometheus and Grafana]
```

### Lifecycle and recovery

```mermaid
stateDiagram-v2
    [*] --> Created
    Created --> Provisioning: accepted start
    Provisioning --> Starting: runtime recorded
    Starting --> Running: Minecraft protocol ready
    Running --> Stopping: manual or idle
    Stopping --> Stopped: provider confirms stop
    Stopped --> Provisioning: resume
    Running --> Failed: confirmed failure
    Failed --> Provisioning: eligible recovery
    Stopped --> Deleting: accepted delete
    Running --> Deleting: accepted delete
    Deleting --> Deleted: backup and removal confirmed
```

```mermaid
flowchart LR
    Intent[Persist operation] --> Claim[Acquire claim and fencing token]
    Claim --> Capture[Flush saves and capture archive]
    Capture --> Verify[Verify size and SHA-256]
    Verify --> Store[(Owned recovery point)]
    Claim --> Resume[Reclaim expired work]
    Store --> Stage[Validate and stage offline restore]
    Resume --> Stage
    Stage --> Boot[Start Minecraft and probe readiness]
```

### AWS sandbox

```mermaid
flowchart LR
    Client[Approved client and probe CIDRs] -->|TCP 25565| Game[EC2 in dedicated VPC]
    Backend[Local GameCloud controller] --> EC2[EC2 APIs]
    Backend --> SSM[Scoped SSM document]
    EC2 --> Game
    SSM --> Game
    Game -->|Expiring scoped URLs| Bucket[(Private versioned S3 bucket)]
    Backend --> Bucket
    Schedule[EventBridge schedule] --> Janitor[Lease Lambda]
    Janitor -->|Tagged termination| EC2
```

The AWS provider and world-management path are implemented: GameCloud builds a constrained EC2 request, checks Minecraft protocol readiness, uses a fixed SSM document for world operations, and stores checksum-verified backups in private versioned S3. Terraform successfully deployed all 30 managed sandbox foundation resources, and the foundation was later destroyed with Terraform. Post-destroy verification confirmed empty Terraform state and no remaining foundation or runtime resources. The application-level AWS live test was not performed, so no live EC2 readiness, cloud backup/restore, or AWS performance result is claimed. The benchmark results below are from local Docker runs. The [AWS runbook](infrastructure/terraform/README.md) covers permissions, estimated costs, emergency shutdown, and teardown. The [architecture guide](docs/architecture.md) explains each state boundary and the consistency trade-offs.

## Measured on local Docker

| Experiment | Observed result |
| --- | --- |
| Verified backup capture | 1.89 s median and 5.81× median compression across 6 captures |
| World replacement | 29.51 s median from recovery enablement to protocol readiness across 5 runs |
| Failure detection | 2.28 s median from Docker kill to detection across the same 5 runs |
| PostgreSQL claims | One winner in each of 3 trials with 48 attempts and 8 concurrent callers |
| Idle shutdown | 14.91–17.37% confirmed reduction in matched runtime across 2 short empty-server trials; one separate 45-second stopped interval measured 28.05% |

These runs used an arm64 Mac, Docker Engine 29.7.2 and small vanilla worlds. The idle measurement tracks confirmed stopped time against an always-on control. The [benchmark notes](benchmarks/README.md) include raw values, procedures, variability, and assumptions.

## Security and trade-offs

- The dashboard and local game ports bind to loopback. The Docker socket gives the backend broad control of the local daemon, so run it on a trusted host.
- The backend enforces ownership, CSRF and server quotas. Sessions and operation checkpoints are stored in PostgreSQL. HTTP rate limiting is per process.
- Recovery favors serialized effects and confirmation before replacement. A failover can wait for an advisory lock or lease, and progress after the last verified backup can be lost.
- The AWS template requires IMDSv2, encrypted EBS, private versioned S3 and restricted Minecraft ingress. The controller and guest have separate roles. The independent lease bounds runtime if the management backend goes offline. Budget alerts may arrive after usage.
- Backups currently require the same game version and provider. Versioned S3 objects can outlive logical backup deletion. The single-database design and quotas target a small sandbox.

Read the [security notes](docs/security.md) for the local trust boundary and publication checks.

## Verify

With Java 21, Maven, Node 22 and Docker installed:

```bash
mvn -B -ntp -f backend/pom.xml verify
npm --prefix frontend ci
npm --prefix frontend run build
docker compose config --quiet
docker compose build
terraform fmt -check -recursive infrastructure/terraform
terraform -chdir=infrastructure/terraform/environments/sandbox init -backend=false -input=false
terraform -chdir=infrastructure/terraform/environments/sandbox validate
```

[GitHub Actions](.github/workflows/verify.yml) runs backend tests including real PostgreSQL via Testcontainers, the frontend and container builds, and local Terraform validation. The manual Minecraft workflow requires EULA acceptance and uses disposable local infrastructure. See the [benchmark instructions](benchmarks/README.md) to run individual local scenarios.

[Interview guide](docs/interviews.md) · [Benchmark results](benchmarks/README.md) · [MIT license](LICENSE)
