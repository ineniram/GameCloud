#!/usr/bin/env python3
"""Exercise a disposable two-replica GameCloud deployment and a real lost Minecraft world volume."""

import argparse
import concurrent.futures
import json
import os
import statistics
import time
import urllib.error
import urllib.request

from minecraft_smoke import docker, probe
from world_recovery_smoke import Client


def run(url):
    project = os.environ.get("COMPOSE_PROJECT_NAME", "")
    if not project.startswith("gamecloud-phase5-") or os.environ.get("GAMECLOUD_FAILURE_TEST") != "1":
        raise RuntimeError("Use a disposable gamecloud-phase5-* Compose project and set GAMECLOUD_FAILURE_TEST=1.")
    client = Client(url)
    version = client.request("/options")["versions"][0]
    spec = {"name": "Failure recovery smoke", "version": version, "memoryMib": 1024,
            "maxPlayers": 4, "eulaAccepted": True}
    created = client.request("/servers", "POST", spec, 201)
    identifier = created["id"]
    path = "/servers/" + identifier

    def wait_api():
        deadline = time.monotonic() + 75
        while time.monotonic() < deadline:
            try:
                client.request("/auth/me")
                return
            except (RuntimeError, OSError):
                time.sleep(1)
        raise RuntimeError("The authenticated API did not return after restart.")

    def monitoring():
        return client.request(path + "/monitoring")

    def ready():
        server = client.wait("Minecraft ready", lambda: client.request(path), "RUNNING", 300)
        address = client.request(path + "/status")["connectionAddress"]
        assert probe(address)["version"]["name"] == version
        return server

    def owned(resource, volume=False):
        fmt = "{{index .Labels \"dev.gamecloud.server\"}}" if volume else \
              "{{index .Config.Labels \"dev.gamecloud.server\"}}"
        assert docker("volume" if volume else "container", "inspect", "--format", fmt, resource) == identifier

    try:
        replicas = docker("compose", "ps", "-q", "backend").splitlines()
        assert len(replicas) == 2, replicas
        client.request(path + "/world/schedule", "PUT", {"minutes": None})
        client.request(path + "/start", "POST", expected=202)
        client.wait("Provisioned container before restart", lambda: client.request(path), "STARTING")
        restarted = time.monotonic()
        docker("compose", "kill", "-s", "SIGKILL", "backend")
        docker("compose", "up", "-d", "--no-build", "--scale", "backend=2", "backend")
        wait_api()
        old = ready()
        restart_to_ready = time.monotonic() - restarted
        original = old["infrastructureId"]
        owned(original)
        assert len(docker("ps", "-aq", "--filter", f"label=dev.gamecloud.server={identifier}").splitlines()) == 1

        docker("exec", original, "rcon-cli", "forceload add 0 0")
        assert "Changed" in docker("exec", original, "rcon-cli", "setblock 0 100 0 minecraft:diamond_block")
        backup = client.request(path + "/backups", "POST", expected=202)
        archive = client.wait("Verified backup", lambda: next(
            (entry for entry in client.request("/backups")["backups"] if entry["id"] == backup["id"]), None), "READY")
        assert archive["checksum"]

        fault_at = time.monotonic()
        docker("kill", original)
        client.wait("Failed container detected", lambda: client.request(path), "FAILED", 90)
        detection = time.monotonic() - fault_at
        owned(original)
        docker("container", "rm", original)
        volume = "gamecloud-" + identifier + "-world"
        owned(volume, volume=True)
        docker("volume", "rm", volume)

        recovery_at = time.monotonic()
        client.request(path + "/monitoring/recovery", "PUT", {"enabled": True, "maxAttempts": 2})
        deadline=time.monotonic()+90
        while time.monotonic()<deadline:
            checkpoint=client.request(path)
            if checkpoint["pendingOperation"]=="RECOVER" or checkpoint["state"]=="RUNNING":
                break
            time.sleep(.5)
        else:
            raise RuntimeError("Recovery was not queued.")
        restored = ready()
        recovery_to_ready = time.monotonic() - recovery_at
        assert restored["id"] == identifier and restored["infrastructureId"] != original
        assert "Test passed" in docker("exec", restored["infrastructureId"], "rcon-cli",
                                      "execute if block 0 100 0 minecraft:diamond_block")
        assert len(docker("ps", "-aq", "--filter", f"label=dev.gamecloud.server={identifier}").splitlines()) == 1
        view = monitoring()
        assert view["recovery"]["policy"]["attempts"] == 1
        assert view["recovery"]["policy"]["lastBackupId"] == backup["id"]
        assert any(row["kind"] == "RECOVER" and row["status"] == "SUCCEEDED" for row in view["history"])
        assert view["resource"]["memoryBytes"] > 0
        assert view["resource"]["cpuPercent"] >= 0
        assert not view["externalAlertsEnabled"]

        def api_request(_):
            began = time.monotonic()
            with urllib.request.urlopen(url + "/api/auth/csrf", timeout=10) as response:
                assert response.status == 200
                response.read()
            return (time.monotonic() - began) * 1000

        started = time.monotonic()
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            latencies = sorted(pool.map(api_request, range(80)))
        elapsed = time.monotonic() - started
        print(json.dumps({
            "minecraft": version, "backendReplicas": len(replicas),
            "backendRestartToReadySeconds": round(restart_to_ready, 3),
            "failureDetectionSeconds": round(detection, 3),
            "recoveryToReadySeconds": round(recovery_to_ready, 3),
            "recoveredBackupBytes": archive["sizeBytes"],
            "apiRequests": len(latencies), "apiConcurrency": 8, "apiRequestsPerSecond": round(len(latencies) / elapsed, 2),
            "apiMedianMs": round(statistics.median(latencies), 3), "apiP95Ms": round(latencies[75], 3)
        }), flush=True)
        print("Verified real restart during startup, two replicas, one replacement, and recovery after volume loss.", flush=True)
    finally:
        try:
            current = client.request(path)
            if current["state"] in {"PROVISIONING", "STARTING"}:
                client.wait("Startup before cleanup", lambda: client.request(path), "RUNNING")
            if current["state"] != "DELETED":
                client.request(path, "DELETE", expected=202)
                client.wait("World cleanup", lambda: client.request(path), "DELETED")
            for item in client.request("/backups")["backups"]:
                client.request("/backups/" + item["id"], "DELETE", expected=202)
            deadline = time.monotonic() + 60
            while client.request("/backups")["backups"] and time.monotonic() < deadline:
                time.sleep(1)
            assert not client.request("/backups")["backups"]
            assert not docker("ps", "-aq", "--filter", f"label=dev.gamecloud.server={identifier}")
            assert not docker("volume", "ls", "-q", "--filter", f"label=dev.gamecloud.server={identifier}")
            print("Removed isolated test worlds, containers, and archives.", flush=True)
        except Exception:
            # The runner owns the disposable project and reports any leaked resources.
            raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:18585")
    parser.add_argument("--accept-eula", action="store_true")
    args = parser.parse_args()
    if not args.accept_eula:
        parser.error("Read https://www.minecraft.net/eula and pass --accept-eula for these test worlds.")
    run(args.url.rstrip("/"))
