# Local runtime

The root Compose file runs Nginx, Spring Boot, and PostgreSQL on a project network. Nginx publishes the management port to loopback. Spring Boot uses the mounted Docker socket to provision separate Minecraft containers.

A game container is named gamecloud-<server UUID> and its world volume appends -world. Both carry dev.gamecloud.managed and dev.gamecloud.server labels. Backend replicas can share a database and daemon through durable work claims. Set DOCKER_SOCKET in .env if the engine uses a nonstandard local socket. See [architecture](../docs/architecture.md) for the provider contract.

## Local observability

Set `GAMECLOUD_MONITOR_TOKEN` to a random 64-character hexadecimal value and `GAMECLOUD_GRAFANA_PASSWORD` to a separate local password in the ignored project environment. Start the base stack with the observability overlay.

```bash
docker compose -f compose.yaml -f compose.observability.yaml up -d --build
```

Open [Grafana](http://127.0.0.1:3001/) and [Prometheus](http://127.0.0.1:9090/). Grafana uses the administrator login and provisions the GameCloud dashboard automatically. Both services bind to loopback. Prometheus discovers backend replicas over the Compose network and scrapes with a bearer token. Use the same Compose overlays when stopping the optional stack.

## AWS sandbox

See [the Terraform sandbox runbook](terraform/README.md). The optional Compose override forwards short-lived controller credentials from the operator shell.
