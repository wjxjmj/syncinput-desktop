#!/usr/bin/env python3
import argparse
import base64
import hashlib
import json
import os
import socket
import ssl
import struct
import time
from urllib.parse import urlparse


def load_env_token(path):
    if not path:
        return None
    with open(path, "r", encoding="utf-8") as handle:
        for line in handle:
            stripped = line.strip()
            if not stripped or stripped.startswith("#") or "=" not in stripped:
                continue
            key, value = stripped.split("=", 1)
            if key.strip() == "SYNCINPUT_TOKEN":
                return value.strip().strip("\"'")
    return None


class WebSocket:
    def __init__(self, url):
        parsed = urlparse(url)
        if parsed.scheme not in ("ws", "wss"):
            raise SystemExit("url must start with ws:// or wss://")
        self.host = parsed.hostname
        self.port = parsed.port or (443 if parsed.scheme == "wss" else 80)
        self.path = parsed.path or "/"
        if parsed.query:
            self.path += "?" + parsed.query
        raw = socket.create_connection((self.host, self.port), timeout=15)
        self.sock = ssl.create_default_context().wrap_socket(raw, server_hostname=self.host) if parsed.scheme == "wss" else raw
        self.sock.settimeout(15)
        self._handshake()

    def _handshake(self):
        key = base64.b64encode(os.urandom(16)).decode()
        request = (
            f"GET {self.path} HTTP/1.1\r\n"
            f"Host: {self.host}:{self.port}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            "\r\n"
        )
        self.sock.sendall(request.encode("ascii"))
        response = b""
        while b"\r\n\r\n" not in response:
            response += self.sock.recv(4096)
        if b" 101 " not in response.split(b"\r\n", 1)[0]:
            raise RuntimeError(response.decode("latin1", "replace"))
        accept_src = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        expected = base64.b64encode(hashlib.sha1(accept_src.encode()).digest()).decode()
        if f"Sec-WebSocket-Accept: {expected}".lower().encode() not in response.lower():
            raise RuntimeError("bad Sec-WebSocket-Accept")

    def send_json(self, value):
        self._send_frame(1, json.dumps(value, separators=(",", ":")).encode())

    def recv_json(self):
        opcode, payload = self._recv_frame()
        if opcode == 8:
            raise RuntimeError("websocket closed")
        if opcode != 1:
            raise RuntimeError(f"unexpected opcode {opcode}; smoke client only requests text frames")
        return json.loads(payload.decode())

    def close(self):
        try:
            self._send_frame(8, b"")
        finally:
            self.sock.close()

    def _send_frame(self, opcode, payload):
        mask = os.urandom(4)
        first = 0x80 | opcode
        length = len(payload)
        if length < 126:
            header = struct.pack("!BB", first, 0x80 | length)
        elif length < 65536:
            header = struct.pack("!BBH", first, 0x80 | 126, length)
        else:
            header = struct.pack("!BBQ", first, 0x80 | 127, length)
        masked = bytes(byte ^ mask[i % 4] for i, byte in enumerate(payload))
        self.sock.sendall(header + mask + masked)

    def _recv_frame(self):
        while True:
            first, second = self._read_exact(2)
            opcode = first & 0x0F
            length = second & 0x7F
            masked = second & 0x80
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
            mask = self._read_exact(4) if masked else b""
            payload = self._read_exact(length)
            if masked:
                payload = bytes(byte ^ mask[i % 4] for i, byte in enumerate(payload))
            if opcode == 9:
                self._send_frame(10, payload)
                continue
            if opcode == 10:
                continue
            return opcode, payload

    def _read_exact(self, size):
        data = b""
        while len(data) < size:
            chunk = self.sock.recv(size - len(data))
            if not chunk:
                raise RuntimeError("socket closed")
            data += chunk
        return data


def hello(room, device, token, room_password=None, patch=False):
    msg = {
        "type": "client.hello",
        "v": 1,
        "room_id": room,
        "device_id": device,
        "capabilities": {"compression": ["none"], "patch": patch, "assets": True},
    }
    if token:
        msg["token"] = token
    if room_password:
        msg["room_password"] = room_password
    return msg


def recv_until(ws, expected_type, timeout_seconds=5):
    deadline = time.time() + timeout_seconds
    while time.time() < deadline:
        msg = ws.recv_json()
        if msg.get("type") == expected_type:
            return msg
    raise RuntimeError(f"timed out waiting for {expected_type}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="ws://127.0.0.1:8787/ws")
    parser.add_argument("--room", default=f"smoke_{int(time.time())}")
    parser.add_argument("--token", default=os.environ.get("SYNCINPUT_TOKEN"))
    parser.add_argument("--token-file")
    parser.add_argument("--room-password", default=os.environ.get("SYNCINPUT_ROOM_PASSWORD", "smoke-password"))
    args = parser.parse_args()
    if not args.token and args.token_file:
        args.token = load_env_token(args.token_file)

    a = WebSocket(args.url)
    b = WebSocket(args.url)
    try:
        a.send_json(hello(args.room, "smoke_a", args.token, args.room_password, patch=True))
        b.send_json(hello(args.room, "smoke_b", args.token, args.room_password, patch=True))

        recv_until(a, "server.hello")
        state_a = recv_until(a, "state")
        recv_until(b, "server.hello")
        state_b = recv_until(b, "state")
        assert state_a["rev"] == 0, state_a
        assert state_b["rev"] == 0, state_b

        a.send_json({
            "type": "peer.signal",
            "v": 1,
            "room_id": args.room,
            "device_id": "smoke_a",
            "seq": 100,
            "to": "smoke_b",
            "payload": {"kind": "offer", "sdp": "test-offer"},
        })
        signal_ack = recv_until(a, "signal.ack")
        signal = recv_until(b, "peer.signal")
        assert signal_ack["delivered"] == 1, signal_ack
        assert signal["from"] == "smoke_a", signal
        assert signal["to"] == "smoke_b", signal
        assert signal["payload"]["sdp"] == "test-offer", signal

        a.send_json({
            "type": "edit.full",
            "v": 1,
            "room_id": args.room,
            "device_id": "smoke_a",
            "seq": 1,
            "client_ts": int(time.time() * 1000),
            "base_rev": 0,
            "payload": {"kind": "text", "text": "from-a"},
        })
        ack = recv_until(a, "ack")
        remote = recv_until(b, "remote.edit")
        assert ack["rev"] == 1, ack
        assert "client_ts" in ack and "server_ts" in ack, ack
        assert remote["rev"] == 1, remote
        assert remote["seq"] == 1, remote
        assert remote["payload"]["text"] == "from-a", remote

        b.send_json({
            "type": "edit.patch",
            "v": 1,
            "room_id": args.room,
            "device_id": "smoke_b",
            "seq": 2,
            "client_ts": int(time.time() * 1000),
            "base_rev": 1,
            "patch": {"kind": "text", "start": 5, "end": 6, "text": "b"},
        })
        ack = recv_until(b, "ack")
        remote = recv_until(a, "remote.patch")
        assert ack["rev"] == 2, ack
        assert "client_ts" in ack and "server_ts" in ack, ack
        assert remote["rev"] == 2, remote
        assert remote["seq"] == 2, remote
        assert remote["patch"]["text"] == "b", remote

        print(f"OK room={args.room} final_rev=2")
    finally:
        a.close()
        b.close()


if __name__ == "__main__":
    main()
