use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::time::{SystemTime, UNIX_EPOCH};

pub const PROTOCOL_VERSION: u16 = 1;
pub const DEFAULT_PAYLOAD: &str = r#"{"kind":"text","text":""}"#;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ClientCapabilities {
    #[serde(default)]
    pub compression: Vec<String>,
    #[serde(default)]
    pub patch: bool,
    #[serde(default)]
    pub assets: bool,
}

impl ClientCapabilities {
    pub fn supports_zstd(&self) -> bool {
        self.compression.iter().any(|item| item == "zstd")
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClientHello {
    #[serde(default = "default_version")]
    pub v: u16,
    pub room_id: String,
    pub device_id: String,
    #[serde(default)]
    pub device_name: Option<String>,
    #[serde(default)]
    pub token: Option<String>,
    #[serde(default)]
    pub room_password: Option<String>,
    #[serde(default)]
    pub capabilities: ClientCapabilities,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EditFull {
    #[serde(default = "default_version")]
    pub v: u16,
    #[serde(default)]
    pub room_id: Option<String>,
    #[serde(default)]
    pub device_id: Option<String>,
    #[serde(default)]
    pub seq: Option<u64>,
    #[serde(default)]
    pub client_ts: Option<u64>,
    pub base_rev: u64,
    pub payload: Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReplacePatch {
    #[serde(default = "default_patch_kind")]
    pub kind: String,
    pub start: usize,
    pub end: usize,
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EditPatch {
    #[serde(default = "default_version")]
    pub v: u16,
    #[serde(default)]
    pub room_id: Option<String>,
    #[serde(default)]
    pub device_id: Option<String>,
    #[serde(default)]
    pub seq: Option<u64>,
    #[serde(default)]
    pub client_ts: Option<u64>,
    pub base_rev: u64,
    pub patch: ReplacePatch,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PeerSignal {
    #[serde(default = "default_version")]
    pub v: u16,
    #[serde(default)]
    pub room_id: Option<String>,
    #[serde(default)]
    pub device_id: Option<String>,
    #[serde(default)]
    pub seq: Option<u64>,
    #[serde(default)]
    pub to: Option<String>,
    pub payload: Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum ClientMessage {
    #[serde(rename = "client.hello")]
    ClientHello(ClientHello),
    #[serde(rename = "edit.full")]
    EditFull(EditFull),
    #[serde(rename = "edit.patch")]
    EditPatch(EditPatch),
    #[serde(rename = "peer.signal")]
    PeerSignal(PeerSignal),
    #[serde(rename = "state.get")]
    StateGet {
        #[serde(default)]
        seq: Option<u64>,
    },
    #[serde(rename = "ping")]
    Ping {
        #[serde(default)]
        ts: Option<u64>,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Peer {
    pub device_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub device_name: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ServerLimits {
    pub max_message_bytes: usize,
    pub max_document_bytes: usize,
    pub max_asset_bytes: usize,
    pub compression_min_bytes: usize,
}

#[derive(Debug, Clone)]
pub struct ServerTransport {
    pub udp_enabled: bool,
    pub udp_port: Option<u16>,
    pub transport_token: String,
}

pub fn default_payload() -> Value {
    serde_json::from_str(DEFAULT_PAYLOAD).expect("default payload is valid json")
}

pub fn server_hello(
    server_id: &str,
    client_id: u64,
    room_id: &str,
    rev: u64,
    peers: Vec<Peer>,
    limits: &ServerLimits,
    transport: Option<ServerTransport>,
) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "server.hello",
        "server_id": server_id,
        "client_id": client_id,
        "room_id": room_id,
        "rev": rev,
        "peers": peers,
        "capabilities": {
            "compression": ["none", "zstd"],
            "compression_min_bytes": limits.compression_min_bytes,
            "patch": true,
            "assets": true,
            "max_message_bytes": limits.max_message_bytes,
            "max_document_bytes": limits.max_document_bytes,
            "max_asset_bytes": limits.max_asset_bytes
        },
        "transport": transport.map(|transport| json!({
            "udp": {
                "enabled": transport.udp_enabled,
                "port": transport.udp_port,
                "token": transport.transport_token
            },
            "kcp": true
        }))
    })
}

pub fn state(room_id: &str, rev: u64, payload: Value) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "state",
        "room_id": room_id,
        "rev": rev,
        "payload": payload
    })
}

pub fn ack(room_id: &str, seq: Option<u64>, rev: u64, client_ts: Option<u64>) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "ack",
        "room_id": room_id,
        "seq": seq,
        "rev": rev,
        "client_ts": client_ts,
        "server_ts": unix_ms()
    })
}

pub fn remote_edit(
    room_id: &str,
    device_id: &str,
    seq: Option<u64>,
    rev: u64,
    payload: Value,
) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "remote.edit",
        "room_id": room_id,
        "device_id": device_id,
        "seq": seq,
        "rev": rev,
        "payload": payload
    })
}

pub fn remote_patch(
    room_id: &str,
    device_id: &str,
    seq: Option<u64>,
    rev: u64,
    patch: ReplacePatch,
) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "remote.patch",
        "room_id": room_id,
        "device_id": device_id,
        "seq": seq,
        "rev": rev,
        "patch": patch
    })
}

pub fn peer_signal(
    room_id: &str,
    from_device_id: &str,
    to_device_id: Option<&str>,
    payload: Value,
) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "peer.signal",
        "room_id": room_id,
        "from": from_device_id,
        "to": to_device_id,
        "payload": payload
    })
}

pub fn signal_ack(room_id: &str, seq: Option<u64>, delivered: usize) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "signal.ack",
        "room_id": room_id,
        "seq": seq,
        "delivered": delivered,
        "server_ts": unix_ms()
    })
}

pub fn conflict(room_id: &str, seq: Option<u64>, current_rev: u64, payload: Value) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "conflict",
        "room_id": room_id,
        "seq": seq,
        "current_rev": current_rev,
        "payload": payload
    })
}

pub fn presence(room_id: &str, count: usize, peers: Vec<Peer>) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "presence",
        "room_id": room_id,
        "count": count,
        "peers": peers
    })
}

pub fn pong(ts: Option<u64>) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "pong",
        "ts": ts
    })
}

pub fn error(code: &str, message: impl AsRef<str>) -> Value {
    json!({
        "v": PROTOCOL_VERSION,
        "type": "error",
        "code": code,
        "message": message.as_ref()
    })
}

pub fn validate_id(name: &str, value: &str) -> Result<(), String> {
    if value.is_empty() {
        return Err(format!("{name} is empty"));
    }
    if value.len() > 128 {
        return Err(format!("{name} is too long"));
    }
    if !value
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err(format!(
            "{name} may only contain ASCII letters, digits, '-' and '_'"
        ));
    }
    Ok(())
}

pub fn serialized_size(value: &Value) -> usize {
    serde_json::to_vec(value)
        .map(|buf| buf.len())
        .unwrap_or(usize::MAX)
}

fn default_version() -> u16 {
    PROTOCOL_VERSION
}

fn default_patch_kind() -> String {
    "text".to_owned()
}

fn unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(u128::from(u64::MAX)) as u64)
        .unwrap_or(0)
}
