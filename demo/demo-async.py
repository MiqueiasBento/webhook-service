"""Demonstra o contrato assíncrono usando apenas a biblioteca padrão do Python."""

import json
import os
import time
import urllib.error
import urllib.request
from pathlib import Path


API_BASE = os.environ.get("API_BASE", "http://127.0.0.1:8080")
RECEIVER_URL = os.environ.get("RECEIVER_URL", "http://127.0.0.1:8090/webhook")
TIMEOUT = float(os.environ.get("DEMO_TIMEOUT", "30"))


def api_key():
    if os.environ.get("API_KEY"):
        return os.environ["API_KEY"]
    if Path(".env").exists():
        for line in Path(".env").read_text().splitlines():
            if line.startswith("API_KEY="):
                return line.partition("=")[2].strip().strip("\"'")
    raise SystemExit("Defina API_KEY no ambiente ou em .env")


KEY = api_key()


def request(method, path, body=None):
    data = None if body is None else json.dumps(body).encode()
    headers = {"X-API-Key": KEY}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(API_BASE + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=10) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        raise SystemExit(f"{method} {path}: HTTP {error.code}: {error.read().decode()}") from error


def demonstrate(name, event_type, payload, expected_attempts):
    _, destination = request("POST", "/api/v1/destinations",
                             {"name": name, "url": RECEIVER_URL})
    event = {"destinationId": destination["id"], "eventType": event_type, "payload": payload}
    started = time.monotonic()
    code, accepted = request("POST", "/api/v1/events/async", event)
    elapsed = round((time.monotonic() - started) * 1000)
    assert code == 202 and accepted["status"] == "PENDING" and accepted["attemptCount"] == 0
    delivery_id = accepted["deliveryId"]
    print(f"{event_type}: HTTP 202 em {elapsed} ms; deliveryId={delivery_id}; estado=PENDING", flush=True)

    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        _, current = request("GET", f"/api/v1/deliveries/{delivery_id}")
        if current["status"] in ("DELIVERED", "FAILED"):
            print("Resultado persistido:", json.dumps(current, ensure_ascii=False), flush=True)
            if (current["status"], current["attemptCount"], current["responseStatus"]) != (
                    "DELIVERED", expected_attempts, 200):
                raise SystemExit("Resultado final diferente do esperado")
            return
        time.sleep(0.5)
    raise SystemExit(f"Tempo de espera excedido para deliveryId={delivery_id}")


if __name__ == "__main__":
    demonstrate("Vendas async", "pedido_criado", {"orderId": 1523}, 1)
    demonstrate("Agenda async", "consulta_marcada", {"appointmentId": time.time_ns()}, 3)
