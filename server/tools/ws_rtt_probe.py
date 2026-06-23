#!/usr/bin/env python3
import argparse
import os
import statistics
import time

from ws_smoke import WebSocket, hello, load_env_token, recv_until


def percentile(values, ratio):
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, round((len(ordered) - 1) * ratio)))
    return ordered[index]


def summary(name, values):
    if not values:
        print(f"{name}: no samples")
        return
    print(
        f"{name}: samples={len(values)} "
        f"min={min(values):.1f}ms "
        f"p50={statistics.median(values):.1f}ms "
        f"p95={percentile(values, 0.95):.1f}ms "
        f"max={max(values):.1f}ms "
        f"avg={statistics.mean(values):.1f}ms"
    )


def wait_for_type(ws, expected_type):
    while True:
        msg = ws.recv_json()
        if msg.get("type") == expected_type:
            return msg


def measure_ping(ws, samples, interval):
    values = []
    for index in range(samples):
        ts = int(time.time() * 1000)
        started = time.perf_counter()
        ws.send_json({"type": "ping", "ts": ts})
        msg = wait_for_type(ws, "pong")
        if msg.get("ts") != ts:
            raise RuntimeError(f"pong ts mismatch: {msg}")
        values.append((time.perf_counter() - started) * 1000)
        if interval > 0 and index + 1 < samples:
            time.sleep(interval)
    return values


def measure_edit_ack(ws, room, device, samples, interval, start_rev, start_text):
    values = []
    current_rev = start_rev
    current_text = start_text
    for seq in range(1, samples + 1):
        next_text = f"{seq % 10}"
        patch = {
            "kind": "text",
            "start": 0,
            "end": len(current_text),
            "text": next_text,
        }
        client_ts = int(time.time() * 1000)
        started = time.perf_counter()
        ws.send_json(
            {
                "type": "edit.patch",
                "v": 1,
                "room_id": room,
                "device_id": device,
                "seq": seq,
                "client_ts": client_ts,
                "base_rev": current_rev,
                "patch": patch,
            }
        )
        msg = wait_for_type(ws, "ack")
        elapsed_ms = (time.perf_counter() - started) * 1000
        if msg.get("seq") != seq:
            raise RuntimeError(f"ack seq mismatch: {msg}")
        current_rev = msg["rev"]
        current_text = next_text
        values.append(elapsed_ms)
        if interval > 0 and seq < samples:
            time.sleep(interval)
    return values


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="ws://127.0.0.1:8787/ws")
    parser.add_argument("--room", default=f"rtt_{int(time.time())}")
    parser.add_argument("--device", default="rtt_probe")
    parser.add_argument("--token", default=os.environ.get("SYNCINPUT_TOKEN"))
    parser.add_argument("--token-file")
    parser.add_argument(
        "--room-password",
        default=os.environ.get("SYNCINPUT_ROOM_PASSWORD", "rtt-password"),
    )
    parser.add_argument("--samples", type=int, default=40)
    parser.add_argument("--interval", type=float, default=0.03)
    args = parser.parse_args()

    if not args.token and args.token_file:
        args.token = load_env_token(args.token_file)

    ws = WebSocket(args.url)
    try:
        ws.send_json(
            hello(
                args.room,
                args.device,
                args.token,
                args.room_password,
                patch=True,
            )
        )
        recv_until(ws, "server.hello")
        state = recv_until(ws, "state")
        payload = state.get("payload") or {}
        start_text = payload.get("text") if payload.get("kind") == "text" else ""

        ping_values = measure_ping(ws, args.samples, args.interval)
        edit_values = measure_edit_ack(
            ws,
            args.room,
            args.device,
            args.samples,
            args.interval,
            state.get("rev", 0),
            start_text or "",
        )

        print(f"url={args.url} room={args.room}")
        summary("ping.pong", ping_values)
        summary("edit.patch_ack", edit_values)
    finally:
        ws.close()


if __name__ == "__main__":
    main()
