#!/usr/bin/env python3
"""Measure an idle Minecraft shutdown and resume against a matched always-on control."""

import argparse
import json
import time
from datetime import datetime, timezone

from minecraft_smoke import docker, probe
from world_recovery_smoke import Client


def scenario(url, idle_minutes, off_seconds):
    client = Client(url)
    version = client.request("/options")["versions"][0]
    spec = {"name": "Idle benchmark", "version": version, "memoryMib": 1024,
            "maxPlayers": 4, "eulaAccepted": True}
    paths = []

    def create(name):
        record = client.request("/servers", "POST", {**spec, "name": name}, 201)
        path = "/servers/" + record["id"]
        paths.append(path)
        client.request(path + "/world/schedule", "PUT", {"minutes": None})
        return path

    def start(path, endpoint="/start"):
        client.request(path + endpoint, "POST", expected=202)
        result = client.wait("Minecraft ready", lambda: client.request(path), "RUNNING")
        address = client.request(path + "/status")["connectionAddress"]
        assert probe(address)["version"]["name"] == version
        return result

    def wait_for(description, read, check, timeout=180):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            value = read()
            if check(value):
                return value
            time.sleep(1)
        raise TimeoutError(description)

    try:
        treatment = create("Idle shutdown treatment")
        control = create("Always-on control")
        control_initial = start(control)
        control_started = docker("inspect", "--format", "{{.State.StartedAt}}", control_initial["infrastructureId"])
        original = start(treatment)
        docker("exec", original["infrastructureId"], "rcon-cli", "forceload add 0 0")
        assert "Changed" in docker("exec", original["infrastructureId"], "rcon-cli",
                                   "setblock 0 100 0 minecraft:emerald_block")
        monitor = wait_for("Fresh zero-player observation", lambda: client.request(treatment + "/activity"),
                           lambda item: item["health"] == "EMPTY")
        assert monitor["online"] == 0 and monitor["capacity"] == 4 and monitor["lastObservedAt"]
        client.request(treatment + "/activity/policy", "PUT", {
            "enabled": True, "minutes": idle_minutes, "action": "STOP"})
        window_start = time.monotonic()
        countdown = wait_for("Idle countdown", lambda: client.request(treatment + "/activity"),
                             lambda item: item["estimatedShutdownAt"] is not None)
        assert countdown["online"] == 0
        # Reset one countdown and verify a fresh one appears.
        cancelled = client.request(treatment + "/activity/suspend", "POST", {"minutes": 0})
        assert cancelled["estimatedShutdownAt"] is None
        renewed = wait_for("New idle countdown", lambda: client.request(treatment + "/activity"),
                 lambda item: item["estimatedShutdownAt"] is not None)
        countdown_observed = time.monotonic()
        client.wait("Idle policy became eligible", lambda: client.request(treatment), "STOPPING", 180)
        detected = time.monotonic()
        detection_lag = (datetime.now(timezone.utc) - datetime.fromisoformat(renewed["estimatedShutdownAt"])).total_seconds()
        client.wait("Idle shutdown completed", lambda: client.request(treatment), "STOPPED", 180)
        stopped = time.monotonic()
        control_at_stop = client.request(control)
        assert control_at_stop["state"] == "RUNNING"
        backup = next(item for item in client.request("/backups")["backups"]
                      if item["serverId"] == original["id"] and item["kind"] == "SHUTDOWN")
        assert backup["state"] == "READY" and backup["checksum"]
        time.sleep(off_seconds)
        begin_resume = time.monotonic()
        resumed = start(treatment, "/resume")
        ready = time.monotonic()
        assert resumed["id"] == original["id"]
        assert "Test passed" in docker("exec", resumed["infrastructureId"], "rcon-cli",
                                     "execute if block 0 100 0 minecraft:emerald_block")
        whitelist = docker("exec", resumed["infrastructureId"], "sh", "-c", "grep '^white-list=' /data/server.properties")
        assert whitelist == "white-list=false", whitelist

        report = wait_for("Durable usage history", lambda: client.request(treatment + "/usage"),
                          lambda item: item["totals"]["automaticShutdowns"] == 1 and len(item["sessions"]) == 2)
        assert report["totals"]["computeMs"] > 0 and report["totals"]["idleMs"] > 0
        assert any(item["reason"] == "IDLE_STOP" for item in report["sessions"])
        control_status = client.request(control + "/status")
        assert control_status["server"]["state"] == "RUNNING"
        assert probe(control_status["connectionAddress"])["version"]["name"] == version
        assert control_started == docker("inspect", "--format", "{{.State.StartedAt}}", control_initial["infrastructureId"])
        control_report = client.request(control + "/usage")
        assert control_report["totals"]["automaticShutdowns"] == 0
        assert any(item["kind"] == "IDLE_QUEUED" for item in client.request(treatment + "/activity/timeline"))

        # Within the same wall-clock window, the healthy control was running throughout.
        # Treatment was definitively off from observed STOPPED to the resume request.
        window_seconds = ready - window_start
        guaranteed_off_seconds = begin_resume - stopped
        backup_latency = (datetime.fromisoformat(backup["updatedAt"]) -
                          datetime.fromisoformat(backup["createdAt"])).total_seconds()
        print(json.dumps({
            "minecraft": version,
            "idleMinutes": idle_minutes,
            "countdownObservedToShutdownRequestSeconds": round(detected - countdown_observed, 3),
            "shutdownDetectionLagSeconds": round(detection_lag, 3),
            "verifiedBackupSeconds": round(backup_latency, 3),
            "shutdownRequestToStoppedSeconds": round(stopped - detected, 3),
            "resumeToReadySeconds": round(ready - begin_resume, 3),
            "matchedWindowSeconds": round(window_seconds, 3),
            "definiteOffSeconds": round(guaranteed_off_seconds, 3),
            "conservativeRuntimeReductionPercent": round(100 * guaranteed_off_seconds / window_seconds, 3),
            "backupBytes": backup["sizeBytes"],
            "gameCloudObservedComputeMs": report["totals"]["computeMs"],
            "gameCloudObservedIdleMs": report["totals"]["idleMs"],
        }), flush=True)
        print("Verified live zero players, countdown reset, backup, idle stop, resume, world, readiness, and usage.", flush=True)
    finally:
        for path in reversed(paths):
            state = client.request(path)
            if state["state"] == "DELETED":
                continue
            if state["state"] == "STOPPING":
                client.wait("Idle stop for cleanup", lambda path=path: client.request(path), "STOPPED")
            client.request(path, "DELETE", expected=202)
            client.wait("Delete test server", lambda path=path: client.request(path), "DELETED")
        for item in client.request("/backups")["backups"]:
            client.request("/backups/" + item["id"], "DELETE", expected=202)
        wait_for("Backup cleanup", lambda: client.request("/backups"), lambda item: not item["backups"], 60)
        print("Cleaned up idle benchmark servers, worlds, and backups.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:18484")
    parser.add_argument("--idle-minutes", type=int, default=1)
    parser.add_argument("--off-seconds", type=int, default=20)
    parser.add_argument("--accept-eula", action="store_true")
    args = parser.parse_args()
    if not args.accept_eula:
        parser.error("Read https://www.minecraft.net/eula and pass --accept-eula for the test worlds.")
    scenario(args.url, args.idle_minutes, args.off_seconds)
