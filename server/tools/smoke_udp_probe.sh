#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

port="${SYNCINPUT_SMOKE_PORT:-18787}"
tmpdir="$(mktemp -d)"
pid=""

cleanup() {
  if [[ -n "$pid" ]]; then
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
  rm -rf "$tmpdir"
}
trap cleanup EXIT

SYNCINPUT_BIND="127.0.0.1:${port}" \
SYNCINPUT_UDP_BIND="127.0.0.1:${port}" \
SYNCINPUT_TOKEN="secret" \
SYNCINPUT_DATA_DIR="$tmpdir" \
  cargo run --quiet >"$tmpdir/server.log" 2>&1 &
pid="$!"

ready=0
for _ in $(seq 1 160); do
  if curl -fsS "http://127.0.0.1:${port}/health" >/dev/null 2>&1; then
    ready=1
    break
  fi
  sleep 0.25
done

if [[ "$ready" != "1" ]]; then
  echo "server did not become ready; log follows:" >&2
  cat "$tmpdir/server.log" >&2 || true
  exit 1
fi

curl -fsS "http://127.0.0.1:${port}/health"
python3 - "$port" <<'PY'
import json
import socket
import sys

port = int(sys.argv[1])
magic = b"SIUDP1\0\0"
msg = {
    "type": "nat.probe",
    "v": 1,
    "room_id": "room1",
    "device_id": "device1",
    "client_id": 1,
    "transport_token": "bad",
    "access_token": "wrong",
}

sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.settimeout(3)
sock.sendto(magic + json.dumps(msg, separators=(",", ":")).encode(), ("127.0.0.1", port))
data, _ = sock.recvfrom(16384)
if not data.startswith(magic):
    raise SystemExit(f"bad magic: {data[:16]!r}")

body = json.loads(data[len(magic):].decode())
if body.get("type") != "nat.probe.error":
    raise SystemExit(f"unexpected response: {body}")
print(json.dumps(body, ensure_ascii=False, sort_keys=True))
PY
