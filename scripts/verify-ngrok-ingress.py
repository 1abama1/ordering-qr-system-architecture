"""Run hardware transport checks against an isolated production-profile Compose stack."""

import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile
import uuid


ROOT = Path(__file__).resolve().parents[1]
ORIGIN = "https://menu-qr-system.vercel.app"
DEVICES = "/api/hardware/devices"
PAIRINGS = "/api/hardware/pairings"
REQUEST_HEADERS = {
    "authorization", "content-type", "ngrok-skip-browser-warning", "idempotency-key", "x-correlation-id"
}


def request(connect, method, path, expected, *, body=None, token=None, headers=None):
    headers = dict(headers or {})
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body)
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    connection = connect()
    try:
        connection.request(method, path, body, headers)
        response = connection.getresponse()
        if response.status not in expected:
            raise AssertionError(f"{method} {path}: expected {expected}, got {response.status}")
        data = response.read()
        return response.headers, json.loads(data) if data and "json" in response.headers.get("Content-Type", "") else None
    finally:
        connection.close()


def verify_preflight(https):
    for path, method in ((DEVICES, "GET"), (PAIRINGS, "POST")):
        headers, _ = request(https, "OPTIONS", path, (200, 204), headers={
            "Origin": ORIGIN,
            "Access-Control-Request-Method": method,
            "Access-Control-Request-Headers": ", ".join(sorted(REQUEST_HEADERS)),
        })
        assert headers["Access-Control-Allow-Origin"] == ORIGIN
        assert method in headers["Access-Control-Allow-Methods"].replace(" ", "").split(",")
        assert REQUEST_HEADERS == set(headers["Access-Control-Allow-Headers"].lower().replace(" ", "").split(","))
        assert headers["Access-Control-Allow-Credentials"] is None

    headers, _ = request(https, "OPTIONS", PAIRINGS, (403,), headers={
        "Origin": "https://unlisted.example", "Access-Control-Request-Method": "POST",
    })
    assert headers["Access-Control-Allow-Origin"] is None


def verify_hardware(https, password):
    # The edge appends https after client values. Nginx must keep only the last value.
    headers, problem = request(https, "GET", DEVICES, (401,), headers={
        "Origin": ORIGIN, "X-Forwarded-Proto": "https, http",
    })
    assert problem["code"] == "UNAUTHORIZED"
    assert headers["Access-Control-Allow-Origin"] == ORIGIN
    assert headers["X-Correlation-ID"] == problem["correlationId"]

    _, staff = request(https, "POST", "/api/staff/auth/login", (200,),
                       body={"username": "ingress-admin", "password": password})
    staff_token = staff["accessToken"]
    request(https, "GET", DEVICES, (200,), token=staff_token, headers={"Origin": ORIGIN})
    _, pairing = request(https, "POST", PAIRINGS, (201,), token=staff_token,
                         body={"name": "Ingress test gateway"}, headers={"Origin": ORIGIN})
    device_data = {"contract": "hardware.v1"}
    _, enrollment = request(https, "POST", "/api/device/enroll", (200,),
                            body={**device_data, "pairingCode": pairing["pairingCode"]})
    device_data["deviceId"] = enrollment["deviceId"]
    _, auth = request(https, "POST", "/api/device/auth/token", (200,),
                      body={**device_data, "deviceSecret": enrollment["deviceSecret"]})
    token = auth["accessToken"]
    request(https, "GET", "/api/device/config", (200,), token=token)
    request(https, "POST", "/api/device/heartbeat", (204,), token=token, body={
        **device_data, "sessionId": str(uuid.uuid4()), "state": "READY", "paused": False,
        "simulation": False, "serialConnected": True, "arduinoDetected": True, "firmwareVersion": "1.0.0",
        "protocolVersion": 1, "safe": True, "currentPosition": 1, "buttonControllerOnline": True,
        "capabilities": ["BUTTONS", "CONVEYOR"], "supportedActions": ["MOVE_TO"],
    })


def verify_websocket(https):
    key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
    expected_accept = base64.b64encode(
        hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()
    ).decode("ascii")
    connection = https()
    try:
        connection.request("GET", "/ws", headers={
            "Origin": ORIGIN, "Upgrade": "websocket", "Connection": "Upgrade",
            "Sec-WebSocket-Version": "13", "Sec-WebSocket-Key": key, "Sec-WebSocket-Protocol": "v12.stomp",
        })
        response = connection.getresponse()
        assert response.status == 101, f"WebSocket: expected 101, got {response.status}"
        assert response.headers["Sec-WebSocket-Accept"] == expected_accept
        assert response.headers["Sec-WebSocket-Protocol"] == "v12.stomp"
    finally:
        connection.close()


def verify_http(compose, edge_http, nginx_http):
    # For HTTP the edge must append http even if the client claims https.
    for method, path in (("GET", DEVICES), ("POST", PAIRINGS), ("PUT", DEVICES), ("DELETE", DEVICES),
                         ("POST", "/api/device/enroll"), ("GET", "/api/device/config")):
        _, problem = request(edge_http, method, path, (426,), headers={"X-Forwarded-Proto": "https"})
        assert problem["code"] == "TLS_REQUIRED"

    for header in (None, "https-not-a-scheme", "https,"):
        headers = {} if header is None else {"X-Forwarded-Proto": header}
        _, problem = request(nginx_http, "GET", DEVICES, (426,), headers=headers)
        assert problem["code"] == "TLS_REQUIRED"
    _, problem = request(nginx_http, "GET", DEVICES, (401,), headers={"X-Forwarded-Proto": "http, HTTPS"})
    assert problem["code"] == "UNAUTHORIZED"

    # One request enters Nginx on its backend interface. The other goes directly to Tomcat.
    for address in ("172.30.254.10", "127.0.0.1:8080"):
        result = compose("exec", "-T", "backend", "curl", "-sS", "--max-time", "10",
                         "-w", "\n%{http_code}", "-H", "X-Forwarded-Proto: https",
                         f"http://{address}{DEVICES}", capture=True)
        body, status = result.strip().rsplit("\n", 1)
        assert status == "426" and json.loads(body)["code"] == "TLS_REQUIRED", address


def main():
    password = secrets.token_hex(24)
    with tempfile.TemporaryDirectory(prefix="ordering-ingress-") as directory:
        test_dir = Path(directory).resolve()
        cert = test_dir / "edge.pem"
        subprocess.run([
            os.environ.get("OPENSSL", "openssl"), "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-days", "1", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
            "-keyout", str(test_dir / "edge.key"), "-out", str(cert),
        ], check=True, capture_output=True)
        env = {
            **{name: value for name, value in os.environ.items() if not name.startswith("COMPOSE_")},
            "APP_PROFILE": "prod", "DB_PASSWORD": secrets.token_hex(24), "JWT_SECRET": secrets.token_hex(32),
            "QR_SECRET": secrets.token_hex(32), "DEVICE_JWT_SECRET": secrets.token_hex(32),
            "ALLOWED_ORIGINS": ORIGIN, "GUEST_MENU_URL": ORIGIN + "/menu",
            "BOOTSTRAP_ADMIN_USERNAME": "ingress-admin", "BOOTSTRAP_ADMIN_PASSWORD": password,
            "INGRESS_TEST_CERTS": test_dir.as_posix(),
        }
        empty_env_file = test_dir / "compose.env"
        empty_env_file.touch()
        command = [
            "docker", "compose", "--project-name", f"ordering-ingress-{uuid.uuid4().hex[:10]}",
            "--env-file", str(empty_env_file), "-f", "compose.yml", "-f", "src/test/ingress/compose.yml",
        ]

        def compose(*args, capture=False, check=True):
            return subprocess.run([*command, *args], cwd=ROOT, env=env, check=check, text=True,
                                  stdout=subprocess.PIPE if capture else None).stdout

        def port(service, container_port):
            address = compose("port", service, str(container_port), capture=True).strip()
            host, published_port = address.rsplit(":", 1)
            assert host == "127.0.0.1", f"{service} published on unexpected address {host}"
            return int(published_port)

        compose("config", "--quiet")
        try:
            compose("up", "--build", "--wait", "--wait-timeout", "180")
            for service in ("nginx", "edge"):
                compose("exec", "-T", service, "nginx", "-t")
            context = ssl.create_default_context(cafile=str(cert))
            https_port, edge_http_port, nginx_http_port = port("edge", 443), port("edge", 80), port("nginx", 80)

            def https():
                return http.client.HTTPSConnection("127.0.0.1", https_port, timeout=10, context=context)

            verify_preflight(https)
            verify_hardware(https, password)
            verify_websocket(https)
            verify_http(compose, lambda: http.client.HTTPConnection("127.0.0.1", edge_http_port, timeout=10),
                        lambda: http.client.HTTPConnection("127.0.0.1", nginx_http_port, timeout=10))
            print("Passed TLS, CORS, device lifecycle and WebSocket checks through Nginx.")
        except (AssertionError, OSError, subprocess.CalledProcessError):
            compose("ps", "--all", check=False)
            compose("logs", "--tail", "80", check=False)
            raise
        finally:
            compose("down", check=False)


if __name__ == "__main__":
    main()
