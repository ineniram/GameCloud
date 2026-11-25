#!/usr/bin/env python3
"""Exercise the running GameCloud stack. Test worlds are deleted on exit."""

import argparse
import http.cookiejar
import json
import os
import secrets
import socket
import struct
import subprocess
import time
import urllib.error
import urllib.request
import uuid


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True).strip()


def varint(number):
    values = bytearray()
    while number > 127:
        values.append((number & 127) | 128)
        number >>= 7
    values.append(number)
    return bytes(values)


def read_varint(stream):
    value = 0
    for shift in range(0, 35, 7):
        byte = stream.read(1)
        if not byte:
            raise EOFError("Minecraft closed the status connection")
        value |= (byte[0] & 127) << shift
        if not byte[0] & 128:
            return value
    raise ValueError("Minecraft returned an invalid VarInt")


def probe(address):
    host, raw_port = address.rsplit(":", 1)
    port = int(raw_port)
    encoded_host = host.encode()
    # Status handshakes accept an unknown client protocol and report the real version.
    handshake = b"\x00" + varint(999) + varint(len(encoded_host)) + encoded_host
    handshake += struct.pack(">H", port) + b"\x01"
    with socket.create_connection((host, port), timeout=8) as connection:
        connection.sendall(varint(len(handshake)) + handshake + b"\x01\x00")
        with connection.makefile("rb") as stream:
            read_varint(stream)
            assert read_varint(stream) == 0, "Unexpected Minecraft status packet"
            length = read_varint(stream)
            assert 0 < length < 65536, "Unexpected Minecraft status length"
            return json.loads(stream.read(length))


def run(base_url, restart_backend, register):
    base = base_url.rstrip("/") + "/api"
    created = []
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    username = "smoke-" + uuid.uuid4().hex[:12] if register else os.environ.get("GAMECLOUD_TEST_USERNAME")
    password = secrets.token_urlsafe(24) if register else os.environ.get("GAMECLOUD_TEST_PASSWORD")
    if not username or not password:
        raise ValueError("Use --register for a disposable stack or set GAMECLOUD_TEST_USERNAME and GAMECLOUD_TEST_PASSWORD.")
    credentials = {"username": username, "password": password}

    def request(path, method="GET", body=None, expected=200, retry_session=True):
        headers = {"X-GameCloud-Request": "local"}
        if method != "GET":
            csrf = request("/auth/csrf", retry_session=False)
            headers[csrf["headerName"]] = csrf["token"]
        if body is not None:
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(base + path, method=method, headers=headers,
                                     data=None if body is None else json.dumps(body).encode())
        try:
            with opener.open(req, timeout=15) as response:
                assert response.status == expected, (path, response.status)
                payload = response.read()
                return json.loads(payload) if payload else None
        except urllib.error.HTTPError as error:
            details = error.read().decode()
            if error.code == 401 and retry_session and not path.startswith("/auth/"):
                request("/auth/login", "POST", credentials, retry_session=False)
                return request(path, method, body, expected, retry_session=False)
            if error.code == expected:
                return json.loads(details)
            raise RuntimeError(f"{method} {path}: HTTP {error.code} {details}") from error

    def wait(path, target, timeout=720):
        deadline = time.monotonic() + timeout
        previous = None
        while time.monotonic() < deadline:
            status = request(path)
            current = status["state"]
            if current != previous:
                print(f"{path.rsplit('/', 1)[-1]} {current}", flush=True)
                previous = current
            if current == target:
                return status
            if current == "FAILED":
                raise RuntimeError(status["failure"] + "\n" + request(path + "/logs")["text"][-4000:])
            time.sleep(2)
        raise TimeoutError(f"{path} did not reach {target}")

    def create(name, version):
        server = request("/servers", "POST", {
            "name": name,
            "version": version,
            "memoryMib": 1024,
            "maxPlayers": 4,
            "eulaAccepted": True,
        }, expected=201)
        path = "/servers/" + server["id"]
        created.append(path)
        return path

    suffix = uuid.uuid4().hex[:8]
    if register:
        request("/auth/register", "POST", credentials, expected=201)
    request("/auth/login", "POST", credentials, retry_session=False)
    versions = request("/options")["versions"]
    version, second_version = versions[0], versions[-1]
    try:
        first = create("Smoke primary " + suffix, version)
        second = create("Smoke secondary " + suffix, second_version)
        request(first + "/start", "POST", expected=202)
        request(first + "/start", "POST", expected=202)
        request(first + "/stop", "POST", expected=409)
        wait(first, "RUNNING")
        first_status = request(first + "/status")
        assert first_status["runtime"]["ready"]
        assert probe(first_status["connectionAddress"])["version"]["name"] == version
        first_container = first_status["runtime"]["infrastructureId"]
        assert request(first + "/logs")["text"]

        if restart_backend:
            docker("compose", "restart", "backend")
            deadline = time.monotonic() + 60
            while True:
                try:
                    recovered = request(first + "/status")
                    break
                except (RuntimeError, urllib.error.URLError, TimeoutError):
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(2)
            assert recovered["server"]["state"] == "RUNNING"
            assert recovered["runtime"]["infrastructureId"] == first_container
            assert recovered["connectionAddress"] == first_status["connectionAddress"]
            assert probe(recovered["connectionAddress"])["version"]["name"] == version
            print("Verified a running server survived a management backend restart.", flush=True)

        request(second + "/start", "POST", expected=202)
        second_record = wait(second, "RUNNING")
        second_status = request(second + "/status")
        assert first_status["connectionAddress"] != second_status["connectionAddress"]
        assert probe(second_status["connectionAddress"])["version"]["name"] == second_version

        docker("exec", first_container, "sh", "-c",
               "test -s /data/world/level.dat && printf '%s' \"$1\" > /data/world/.gamecloud-smoke",
               "sh", suffix)
        request(first + "/stop", "POST", expected=202)
        wait(first, "STOPPED")
        assert request(first + "/status")["connectionAddress"] is None
        # Remove the stopped test container to force recreation against the same named world volume.
        docker("container", "rm", first_container)
        request(first + "/start", "POST", expected=202)
        recreated = wait(first, "RUNNING")
        recreated_container = recreated["infrastructureId"]
        assert first_container != recreated_container
        request(first + "/restart", "POST", expected=202)
        wait(first, "RUNNING")
        assert docker("exec", recreated_container, "sh", "-c",
                      "test -s /data/world/level.dat && cat /data/world/.gamecloud-smoke") == suffix
        assert probe(request(first + "/status")["connectionAddress"])["version"]["name"] == version

        docker("container", "kill", second_record["infrastructureId"])
        wait(second, "FAILED")
        print("Verified Minecraft status protocol, unique ports, duplicate handling, logs, stop, "
              "restart, world volume reuse, and exit reconciliation.", flush=True)
    finally:
        cleanup_errors = []
        for path in created:
            try:
                current = request(path)["state"]
                if current in {"PROVISIONING", "STARTING", "STOPPING"}:
                    try:
                        wait(path, "STOPPED" if current == "STOPPING" else "RUNNING", 90)
                    except (RuntimeError, TimeoutError):
                        pass
                request(path, "DELETE", expected=202)
                wait(path, "DELETED", 120)
                server_id = path.rsplit("/", 1)[-1]
                assert not docker("container", "ls", "-aq", "--filter", f"label=dev.gamecloud.server={server_id}")
                assert not docker("volume", "ls", "-q", "--filter", f"label=dev.gamecloud.server={server_id}")
            except Exception as error:
                cleanup_errors.append(f"{path}: {error}")
        if cleanup_errors:
            raise RuntimeError("Could not clean up smoke test resources:\n" + "\n".join(cleanup_errors))
        if created:
            print("Verified cleanup of smoke test containers and volumes.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8080")
    parser.add_argument("--accept-eula", action="store_true",
                        help="Explicitly accept the Minecraft EULA for temporary smoke servers")
    parser.add_argument("--restart-backend", action="store_true",
                        help="Restart the Compose backend from this repository during the scenario")
    parser.add_argument("--register", action="store_true",
                        help="Create a disposable account in a dedicated test stack")
    args = parser.parse_args()
    if not args.accept_eula:
        parser.error("Read https://www.minecraft.net/eula and pass --accept-eula only if you accept it.")
    run(args.url, args.restart_backend, args.register)
