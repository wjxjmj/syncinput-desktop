#!/usr/bin/env python3
import argparse

from ws_smoke import WebSocket, hello


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="ws://127.0.0.1:8787/ws")
    parser.add_argument("--room", default="public_probe")
    args = parser.parse_args()

    ws = WebSocket(args.url)
    try:
        ws.send_json(hello(args.room, "auth_probe", None))
        msg = ws.recv_json()
        assert msg.get("type") == "error", msg
        assert msg.get("code") == "unauthorized", msg
        print("OK public websocket auth gate")
    finally:
        ws.close()


if __name__ == "__main__":
    main()
