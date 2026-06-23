#!/usr/bin/env python3
import argparse
import os
import runpy
import sys
from pathlib import Path


def load_env_token(path):
    return load_env_value(path, "SYNCINPUT_TOKEN")


def load_env_value(path, key):
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        if line.startswith(f"{key}="):
            return line.split("=", 1)[1].strip()
    return ""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--env-file", required=True)
    parser.add_argument("--url", default="ws://127.0.0.1:8787/ws")
    parser.add_argument("--room", default="default")
    parser.add_argument("--room-password", default="")
    args = parser.parse_args()

    token = load_env_token(args.env_file)
    if not token:
        raise SystemExit("SYNCINPUT_TOKEN not found in env file")
    room_password = args.room_password or load_env_value(args.env_file, "SYNCINPUT_ROOM_PASSWORD") or "smoke-password"

    sys.argv = [
        "ws_smoke.py",
        "--url",
        args.url,
        "--room",
        args.room,
        "--token",
        token,
        "--room-password",
        room_password,
    ]
    runpy.run_path(
        os.path.join(os.path.dirname(__file__), "ws_smoke.py"),
        run_name="__main__",
    )


if __name__ == "__main__":
    main()
