# SyncInput Remote Protocol v1

This is the first remote protocol for the VPS relay. The server is
authoritative: every accepted document update receives a monotonically
increasing room revision.

## Transport

- WebSocket endpoint: `GET /ws`
- First client message must be `client.hello`.
- JSON text frames are always valid.
- Binary frames may use SyncInput app-level compression:
  - magic: `53 49 31 00` (`SI1\0`)
  - algorithm byte: `01` for zstd
  - payload: compressed UTF-8 JSON envelope
- Clients must send `client.hello` uncompressed unless they already know the
  server supports compressed binary frames.

## Authentication

The server checks `SYNCINPUT_TOKEN` when it is set.

```json
{
  "type": "client.hello",
  "v": 1,
  "room_id": "default",
  "device_id": "win_01",
  "token": "secret",
  "capabilities": {
    "compression": ["none", "zstd"],
    "patch": true,
    "assets": true
  }
}
```

Tokens are only sent in `client.hello` for WebSocket and in REST auth for asset
upload. Edit messages do not carry tokens.

## Server Hello

```json
{
  "type": "server.hello",
  "v": 1,
  "server_id": "uuid",
  "client_id": 1,
  "room_id": "default",
  "rev": 0,
  "peers": [],
  "capabilities": {
    "compression": ["none", "zstd"],
    "compression_min_bytes": 1024,
    "patch": true,
    "assets": true,
    "max_message_bytes": 2097152,
    "max_document_bytes": 1048576,
    "max_asset_bytes": 20971520
  }
}
```

## State

The server sends the current room state immediately after `server.hello`.

```json
{
  "type": "state",
  "v": 1,
  "room_id": "default",
  "rev": 0,
  "payload": {
    "kind": "text",
    "text": ""
  }
}
```

The payload is intentionally opaque to the server. Current clients should use:

- `{"kind":"text","text":"..."}` for native text clients.
- `{"kind":"html","html":"..."}` for the existing rich WebView editor.

## Full Edit

```json
{
  "type": "edit.full",
  "v": 1,
  "room_id": "default",
  "device_id": "android_01",
  "seq": 7,
  "client_ts": 1782153000000,
  "base_rev": 3,
  "payload": {
    "kind": "text",
    "text": "hello"
  }
}
```

If `base_rev` equals the current server revision, the server accepts the edit,
increments `rev`, sends `ack` to the sender, and broadcasts `remote.edit` to
other clients.

```json
{
  "type": "ack",
  "v": 1,
  "room_id": "default",
  "seq": 7,
  "rev": 4,
  "client_ts": 1782153000000,
  "server_ts": 1782153000018
}
```

`client_ts` is optional and uses Unix milliseconds from the sender. The server
echoes it in `ack` and adds `server_ts` so clients can log round-trip latency
without changing the document state.

```json
{
  "type": "remote.edit",
  "v": 1,
  "room_id": "default",
  "device_id": "android_01",
  "seq": 7,
  "rev": 4,
  "payload": {
    "kind": "text",
    "text": "hello"
  }
}
```

If `base_rev` is stale, the server sends `conflict` with the latest state.
The client should replace its local state or rebase a future patch.

## Text Patch Message

For ordinary text input, clients should prefer `edit.patch` over `edit.full`.
Patch offsets use UTF-16 code units, matching JavaScript `String.length` and
Android/Kotlin `String.length`. This keeps Chinese text, Latin text, and most
mobile edits aligned with client-side cursor positions.

```json
{
  "type": "edit.patch",
  "v": 1,
  "room_id": "default",
  "device_id": "android_01",
  "seq": 8,
  "client_ts": 1782153000500,
  "base_rev": 12,
  "patch": {
    "kind": "text",
    "start": 5,
    "end": 7,
    "text": "abc"
  }
}
```

The server applies the replacement to the authoritative text payload, assigns a
new revision, sends `ack` to the sender, and broadcasts `remote.patch` to peers
that advertised `"patch": true`:

```json
{
  "type": "remote.patch",
  "v": 1,
  "room_id": "default",
  "device_id": "android_01",
  "seq": 8,
  "rev": 13,
  "patch": {
    "kind": "text",
    "start": 5,
    "end": 7,
    "text": "abc"
  }
}
```

Peers without patch support receive a normal `remote.edit` full payload. If the
server cannot apply a patch, the sender receives `conflict` or `apply_failed`
and should request or accept the full room state.

## Peer Signaling

WebRTC peers exchange offers, answers, ICE candidates, and transport hints
through the existing authenticated room WebSocket. The server does not inspect
the signaling payload; it only forwards it to online peers in the same room.

```json
{
  "type": "peer.signal",
  "v": 1,
  "room_id": "default",
  "device_id": "win_01",
  "seq": 31,
  "to": "android_01",
  "payload": {
    "kind": "offer",
    "sdp": "..."
  }
}
```

If `to` is omitted, the signal is broadcast to every other connected device in
the room. The forwarded message contains the sender as `from`:

```json
{
  "type": "peer.signal",
  "v": 1,
  "room_id": "default",
  "from": "win_01",
  "to": "android_01",
  "payload": {
    "kind": "offer",
    "sdp": "..."
  }
}
```

The sender receives a lightweight delivery acknowledgment:

```json
{
  "type": "signal.ack",
  "v": 1,
  "room_id": "default",
  "seq": 31,
  "delivered": 1,
  "server_ts": 1782153000800
}
```

Clients should keep the WebSocket relay active until the WebRTC data channel is
open and has exchanged a small app-level ping. If P2P setup fails, stalls, or
later loses health, clients keep using the relay path.

When the data channel is ready, clients may send an edit over P2P immediately
and still mirror the same edit to the server. The server includes the sender's
`seq` in `remote.edit` and `remote.patch`, so receivers can deduplicate a relay
echo that has already arrived over P2P.

## Assets

Large images should not be embedded as base64 in remote HTML. Upload binary
assets first, then put an `asset://<asset_id>` reference in the document.

1. Initialize upload:

```http
POST /v1/assets/init
Content-Type: application/json

{
  "room_id": "default",
  "device_id": "android_01",
  "token": "secret",
  "name": "image.png",
  "mime": "image/png",
  "size": 12345,
  "sha256": "optional64hex"
}
```

2. Upload bytes:

```http
PUT /v1/assets/<asset_id>
Authorization: Bearer secret
Content-Type: image/png
```

3. Insert a reference in text/html payload:

```json
{
  "kind": "html",
  "html": "<img src=\"/v1/assets/<asset_id>\">"
}
```

## Compression Policy

Compression is required as a protocol capability, not for every message.

- Small edit messages should usually stay uncompressed.
- `state`, `remote.edit`, and other large payloads may use zstd binary frames
  when the client advertised `"zstd"`.
- `edit.patch` and `remote.patch` are intentionally small and normally stay as
  JSON text frames.
- The default compression threshold is 1024 bytes.
- Authentication is kept out of edit messages, so document compression does not
  mix user-controlled text with the auth token.
