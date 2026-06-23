use serde::{Deserialize, Serialize};

pub const TRANSPORT_VERSION: u16 = 1;
pub const CONTROL_MAGIC: &[u8; 8] = b"SIUDP1\0\0";
pub const DEFAULT_MAX_CONTROL_BYTES: usize = 16 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type")]
pub enum ControlMessage {
    #[serde(rename = "nat.probe")]
    NatProbe(NatProbeRequest),
    #[serde(rename = "nat.probe.ok")]
    NatProbeOk(NatProbeOk),
    #[serde(rename = "nat.probe.error")]
    NatProbeError(NatProbeError),
    #[serde(rename = "peer.udp")]
    PeerUdp(PeerUdp),
    #[serde(rename = "peer.punch")]
    PeerPunch(PeerPunch),
    #[serde(rename = "peer.punch.ok")]
    PeerPunchOk(PeerPunch),
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct NatProbeRequest {
    #[serde(default = "default_version")]
    pub v: u16,
    pub room_id: String,
    pub device_id: String,
    pub client_id: u64,
    pub transport_token: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub access_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct NatProbeOk {
    #[serde(default = "default_version")]
    pub v: u16,
    pub server_id: String,
    pub room_id: String,
    pub device_id: String,
    pub client_id: u64,
    pub observed_addr: String,
    pub peers: Vec<UdpPeerEndpoint>,
    pub server_ts: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct NatProbeError {
    #[serde(default = "default_version")]
    pub v: u16,
    pub code: String,
    pub message: String,
    pub server_ts: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PeerUdp {
    #[serde(default = "default_version")]
    pub v: u16,
    pub room_id: String,
    pub peer: UdpPeerEndpoint,
    pub server_ts: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PeerPunch {
    #[serde(default = "default_version")]
    pub v: u16,
    pub room_id: String,
    pub device_id: String,
    pub client_id: u64,
    pub nonce: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct UdpPeerEndpoint {
    pub device_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_name: Option<String>,
    pub public_addr: String,
    pub seen_at_unix_ms: u64,
}

pub fn encode_control(message: &ControlMessage) -> Result<Vec<u8>, String> {
    let payload = serde_json::to_vec(message).map_err(|err| err.to_string())?;
    let mut frame = Vec::with_capacity(CONTROL_MAGIC.len() + payload.len());
    frame.extend_from_slice(CONTROL_MAGIC);
    frame.extend_from_slice(&payload);
    Ok(frame)
}

pub fn decode_control(frame: &[u8], max_bytes: usize) -> Result<ControlMessage, String> {
    if frame.len() > max_bytes {
        return Err("control frame too large".to_owned());
    }
    if frame.len() <= CONTROL_MAGIC.len() || &frame[..CONTROL_MAGIC.len()] != CONTROL_MAGIC {
        return Err("bad control frame magic".to_owned());
    }
    let message = serde_json::from_slice(&frame[CONTROL_MAGIC.len()..])
        .map_err(|err| format!("bad control json: {err}"))?;
    validate_version(&message)?;
    Ok(message)
}

fn validate_version(message: &ControlMessage) -> Result<(), String> {
    let version = match message {
        ControlMessage::NatProbe(message) => message.v,
        ControlMessage::NatProbeOk(message) => message.v,
        ControlMessage::NatProbeError(message) => message.v,
        ControlMessage::PeerUdp(message) => message.v,
        ControlMessage::PeerPunch(message) => message.v,
        ControlMessage::PeerPunchOk(message) => message.v,
    };
    if version == TRANSPORT_VERSION {
        Ok(())
    } else {
        Err(format!("unsupported transport version {version}"))
    }
}

fn default_version() -> u16 {
    TRANSPORT_VERSION
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn control_roundtrip() {
        let message = ControlMessage::NatProbe(NatProbeRequest {
            v: TRANSPORT_VERSION,
            room_id: "room".to_owned(),
            device_id: "device".to_owned(),
            client_id: 7,
            transport_token: "token".to_owned(),
            access_token: None,
        });

        let encoded = encode_control(&message).unwrap();
        assert!(encoded.starts_with(CONTROL_MAGIC));
        assert_eq!(
            decode_control(&encoded, DEFAULT_MAX_CONTROL_BYTES).unwrap(),
            message
        );
    }

    #[test]
    fn rejects_wrong_magic() {
        assert!(decode_control(b"hello", DEFAULT_MAX_CONTROL_BYTES).is_err());
    }

    #[test]
    fn peer_punch_roundtrip() {
        let message = ControlMessage::PeerPunch(PeerPunch {
            v: TRANSPORT_VERSION,
            room_id: "room".to_owned(),
            device_id: "device".to_owned(),
            client_id: 42,
            nonce: "nonce".to_owned(),
        });

        let encoded = encode_control(&message).unwrap();
        assert_eq!(
            decode_control(&encoded, DEFAULT_MAX_CONTROL_BYTES).unwrap(),
            message
        );
    }
}
