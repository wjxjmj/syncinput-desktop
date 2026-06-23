#!/usr/bin/env python3
import argparse
import html
from pathlib import Path


def load_token(path: str) -> str:
    return load_env_value(path, "SYNCINPUT_TOKEN")


def load_env_value(path: str, key: str) -> str:
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        if line.startswith(f"{key}="):
            return line.split("=", 1)[1].strip()
    return ""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--env-file", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--server-url", required=True)
    parser.add_argument("--device-id", required=True)
    parser.add_argument("--room-id", default="")
    parser.add_argument("--room-password", default="")
    parser.add_argument("--dark-mode", choices=["true", "false"], default="false")
    args = parser.parse_args()

    token = load_token(args.env_file)
    if not token:
        raise SystemExit("SYNCINPUT_TOKEN not found in env file")
    room_password = args.room_password or load_env_value(args.env_file, "SYNCINPUT_ROOM_PASSWORD")

    content = f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="remoteEnabled" value="true" />
    <boolean name="darkMode" value="{args.dark_mode}" />
    <string name="accessToken">{html.escape(token, quote=False)}</string>
    <string name="roomId">{html.escape(args.room_id, quote=False)}</string>
    <string name="roomPassword">{html.escape(room_password, quote=False)}</string>
    <string name="deviceId">{html.escape(args.device_id, quote=False)}</string>
    <string name="serverUrl">{html.escape(args.server_url, quote=False)}</string>
</map>
"""
    Path(args.out).write_text(content, encoding="utf-8", newline="\n")


if __name__ == "__main__":
    main()
