#!/usr/bin/env python3
import argparse
import json
import time

from ws_smoke import WebSocket, hello, recv_until
from ws_smoke_from_env import load_env_token, load_env_value


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--env-file", required=True)
    parser.add_argument("--url", default="ws://127.0.0.1:8787/ws")
    parser.add_argument("--room", default="default")
    parser.add_argument("--device", default="debug_sender")
    parser.add_argument("--room-password", default="")
    parser.add_argument("--text", required=True)
    args = parser.parse_args()

    token = load_env_token(args.env_file)
    if not token:
        raise SystemExit("SYNCINPUT_TOKEN not found in env file")
    room_password = args.room_password or load_env_value(args.env_file, "SYNCINPUT_ROOM_PASSWORD")
    if not room_password:
        raise SystemExit("room password required; pass --room-password or set SYNCINPUT_ROOM_PASSWORD")

    ws = WebSocket(args.url)
    try:
        ws.send_json(hello(args.room, args.device, token, room_password))
        recv_until(ws, "server.hello")
        state = recv_until(ws, "state")
        seq = int(time.time() * 1000)
        ws.send_json({
            "type": "edit.full",
            "v": 1,
            "room_id": args.room,
            "device_id": args.device,
            "seq": seq,
            "base_rev": state.get("rev", 0),
            "payload": {"kind": "text", "text": args.text},
        })
        ack = recv_until(ws, "ack")
        print(json.dumps({"ok": True, "rev": ack.get("rev")}, ensure_ascii=False))
    finally:
        ws.close()


if __name__ == "__main__":
    main()
