"""Demo receiver: sales succeeds; each appointment succeeds after two 500s."""

import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    appointment_attempts = {}

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        payload = json.loads(raw)
        appointment_id = payload.get("appointmentId")
        if appointment_id is None:
            attempt = 1
            status = 200
        else:
            attempt = Handler.appointment_attempts.get(appointment_id, 0) + 1
            Handler.appointment_attempts[appointment_id] = attempt
            status = 500 if attempt <= 2 else 200
        print(f"tentativa={attempt} status={status} payload={raw.decode()}", flush=True)
        body = json.dumps({"received": status == 200}).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


if __name__ == "__main__":
    print("Destinatário de demonstração em http://127.0.0.1:8090/webhook", flush=True)
    ThreadingHTTPServer(("127.0.0.1", 8090), Handler).serve_forever()
