#!/usr/bin/env bash
set -euo pipefail

api_base="${API_BASE:-http://127.0.0.1:8080}"
receiver_url="${RECEIVER_URL:-http://127.0.0.1:8090/webhook}"
if [[ -z "${API_KEY:-}" && -f .env ]]; then
  API_KEY="$(python3 - <<'PY'
from pathlib import Path
for line in Path('.env').read_text().splitlines():
    if line.startswith('API_KEY='):
        print(line.partition('=')[2].strip().strip('"\''))
        break
PY
)"
fi
: "${API_KEY:?Defina API_KEY no ambiente ou em .env antes de executar a demonstração}"

create_destination() {
  local response
  if ! response="$(curl --fail-with-body -sS -X POST "$api_base/api/v1/destinations" \
    -H 'Content-Type: application/json' \
    -H "X-API-Key: $API_KEY" \
    -d "{\"name\":\"$1\",\"url\":\"$receiver_url\"}")"; then
    echo "Falha no cadastro. Verifique a API Key e WEBHOOK_ALLOW_PRIVATE_DESTINATIONS=true." >&2
    return 1
  fi
  printf '%s' "$response" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])'
}

publish_delivery() {
  local destination_id="$1" event_type="$2" payload="$3" expected_attempts="$4"
  local response delivery_id stored
  if ! response="$(curl --fail-with-body -sS -X POST "$api_base/api/v1/events" \
    -H 'Content-Type: application/json' \
    -H "X-API-Key: $API_KEY" \
    -d "{\"destinationId\":$destination_id,\"eventType\":\"$event_type\",\"payload\":$payload}")"; then
    echo "Falha ao publicar o evento $event_type." >&2
    return 1
  fi
  echo "$response"
  delivery_id="$(printf '%s' "$response" | python3 -c '
import json,sys
result=json.load(sys.stdin)
expected=int(sys.argv[1])
if (result.get("status"),result.get("attemptCount"),result.get("responseStatus")) != ("DELIVERED",expected,200):
    raise SystemExit("Resultado da entrega diferente do esperado")
print(result["deliveryId"])
' "$expected_attempts")"
  stored="$(curl --fail-with-body -sS -H "X-API-Key: $API_KEY" \
    "$api_base/api/v1/deliveries/$delivery_id")"
  printf '%s\n%s\n' "$response" "$stored" | python3 -c '
import json,sys
initial,stored=(json.loads(line) for line in sys.stdin)
if initial != stored:
    raise SystemExit("Resultado consultado difere do resultado da entrega")
print("Histórico persistido confirmado: deliveryId=" + str(stored["deliveryId"]))
'
}

sales_id="$(create_destination 'Logistica')"
schedule_id="$(create_destination 'Agenda')"

echo "Evento de vendas (uma tentativa):"
publish_delivery "$sales_id" pedido_criado '{"orderId":1523}' 1

echo "Evento de agendamento (falha 500 duas vezes antes do sucesso):"
appointment_id="$(date +%s%N)"
publish_delivery "$schedule_id" consulta_marcada "{\"appointmentId\":$appointment_id}" 3
