#!/usr/bin/env python3
"""Run the destructive world-recovery scenario against an isolated local GameCloud stack."""

import argparse
import http.cookiejar
import json
import secrets
import time
import urllib.error
import urllib.request
import uuid

from minecraft_smoke import docker, probe


class Client:
    def __init__(self, url):
        self.url = url.rstrip("/") + "/api"
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        credentials = {"username": "recovery-" + uuid.uuid4().hex[:10], "password": secrets.token_urlsafe(24)}
        self.request("/auth/register", "POST", credentials, 201)
        self.request("/auth/login", "POST", credentials)

    def request(self, path, method="GET", body=None, expected=200):
        headers = {"X-GameCloud-Request": "local-test"}
        if method != "GET":
            token = self.request("/auth/csrf")
            headers[token["headerName"]] = token["token"]
        if body is not None:
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.url + path, method=method, headers=headers,
                                         data=None if body is None else json.dumps(body).encode())
        try:
            with self.opener.open(request, timeout=15) as result:
                status = result.status
                payload = result.read()
        except urllib.error.HTTPError as error:
            status, payload = error.code, error.read()
        if status != expected:
            raise RuntimeError(f"{method} {path}: expected {expected}, got {status}: {payload.decode()}")
        return json.loads(payload) if payload else None

    def wait(self, describe, fetch, target, timeout=300):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            state = fetch()
            if state and state["state"] == target:
                return state
            if state and state["state"] == "FAILED":
                raise RuntimeError(f"{describe} failed: {state}")
            time.sleep(0.5)
        raise TimeoutError(f"{describe} did not reach {target}")


def run(url):
    client = Client(url)
    version = client.request("/options")["versions"][0]
    spec = {"name": "Recovery Smoke", "version": version, "memoryMib": 1024,
            "maxPlayers": 4, "eulaAccepted": True}
    paths = []

    def create(restore=None):
        payload = dict(spec)
        if restore is not None:
            payload["restoreBackupId"] = restore
        server = client.request("/servers", "POST", payload, 201)
        path = "/servers/" + server["id"]
        paths.append(path)
        client.request(path + "/world/schedule", "PUT", {"minutes": None})
        return path

    def start(path):
        client.request(path + "/start", "POST", expected=202)
        server = client.wait("Minecraft readiness", lambda: client.request(path), "RUNNING")
        endpoint = client.request(path + "/status")["connectionAddress"]
        assert probe(endpoint)["version"]["name"] == version
        return server["infrastructureId"]

    def backup(path):
        started = time.monotonic()
        queued = client.request(path + "/backups", "POST", expected=202)
        result = client.wait("backup", lambda: next((b for b in client.request("/backups")["backups"]
                             if b["id"] == queued["id"]), None), "READY")
        elapsed = time.monotonic() - started
        assert result["checksum"] and result["sizeBytes"] > 0
        print(json.dumps({"operation": "backup", "seconds": round(elapsed, 3),
                          "compressedBytes": result["sizeBytes"], "rawBytes": result["rawBytes"],
                          "rawToCompressed": round(result["rawBytes"] / result["sizeBytes"], 3)}), flush=True)
        return result["id"]

    def restore_timing(path, started, mode):
        client.wait("restore", lambda: client.request(path + "/world")["restore"], "READY")
        print(json.dumps({"operation": mode, "seconds": round(time.monotonic() - started, 3)}), flush=True)

    def remove(path):
        try:
            state = client.request(path)["state"]
            if state == "DELETED":
                return
            if state in {"STARTING", "PROVISIONING", "STOPPING"}:
                client.wait("cleanup transition", lambda: client.request(path),
                            "STOPPED" if state == "STOPPING" else "RUNNING")
            client.request(path, "DELETE", expected=202)
            client.wait("delete", lambda: client.request(path), "DELETED")
        except Exception as error:
            print(f"Cleanup failed for {path}: {error}", flush=True)
            raise

    try:
        source = create()
        original = start(source)
        docker("exec", original, "rcon-cli", "forceload add 0 0")
        first_result = docker("exec", original, "rcon-cli", "setblock 0 100 0 minecraft:diamond_block")
        assert "Changed" in first_result, first_result
        first = backup(source)
        second_result = docker("exec", original, "rcon-cli", "setblock 0 100 0 minecraft:gold_block")
        assert "Changed" in second_result, second_result
        second = backup(source)
        remove(source)
        source_id = source.rsplit("/", 1)[-1]
        assert not docker("ps", "-aq", "--filter", f"label=dev.gamecloud.server={source_id}")
        assert not docker("volume", "ls", "-q", "--filter", f"label=dev.gamecloud.server={source_id}")
        assert any(b["serverId"] == source_id and b["kind"] == "SHUTDOWN" and b["state"] == "READY"
                   for b in client.request("/backups")["backups"])
        print("Original container and volume removed after a verified automatic backup.", flush=True)

        started = time.monotonic()
        target = create(first)
        restore_timing(target, started, "restore-new")
        ready_started = time.monotonic()
        replacement = start(target)
        print(json.dumps({"operation": "start-restored", "seconds": round(time.monotonic() - ready_started, 3)}),
              flush=True)
        assert replacement != original
        assert "Test passed" in docker("exec", replacement, "rcon-cli",
                                       "execute if block 0 100 0 minecraft:diamond_block")
        client.request(target + "/stop", "POST", expected=202)
        client.wait("stop", lambda: client.request(target), "STOPPED")
        client.request(target + "/world/restore", "POST", {"backupId": second, "replaceWorld": False}, 409)
        started = time.monotonic()
        client.request(target + "/world/restore", "POST", {"backupId": second, "replaceWorld": True}, 202)
        restore_timing(target, started, "restore-replacement")
        replacement = start(target)
        assert "Test passed" in docker("exec", replacement, "rcon-cli",
                                       "execute if block 0 100 0 minecraft:gold_block")
        print("Minecraft protocol readiness and both restored in-game blocks verified.", flush=True)
    finally:
        for path in reversed(paths):
            remove(path)
        for entry in client.request("/backups")["backups"]:
            client.request("/backups/" + entry["id"], "DELETE", expected=202)
        deadline = time.monotonic() + 60
        while client.request("/backups")["backups"]:
            if time.monotonic() >= deadline:
                raise RuntimeError("Recovery test backups were not removed.")
            time.sleep(1)
        print("World recovery test resources removed.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:18383")
    parser.add_argument("--accept-eula", action="store_true")
    args = parser.parse_args()
    if not args.accept_eula:
        parser.error("Read https://www.minecraft.net/eula and pass --accept-eula for the test worlds.")
    run(args.url)
