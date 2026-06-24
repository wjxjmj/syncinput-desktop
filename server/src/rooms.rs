use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use anyhow::{Result, anyhow};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use syncinput_transport::control::UdpPeerEndpoint;
use tokio::sync::{Mutex, RwLock, mpsc::UnboundedSender};
use tokio::task::JoinHandle;
use tokio::time::sleep;
use tracing::warn;
use uuid::Uuid;

use crate::protocol::{
    Peer, ReplacePatch, ack, conflict, peer_signal, presence, remote_edit, remote_patch,
    serialized_size, signal_ack, validate_id,
};
use crate::storage::{Storage, StoredRoom, now_unix_ms};

#[derive(Debug, Clone)]
pub struct OutboundMessage {
    pub value: Value,
    pub compressible: bool,
}

#[derive(Debug, Clone)]
struct ClientSession {
    client_id: u64,
    device_id: String,
    device_name: Option<String>,
    supports_patch: bool,
    transport_token: String,
    udp_endpoint: Option<UdpPeerEndpoint>,
    tx: UnboundedSender<OutboundMessage>,
}

#[derive(Debug, Clone)]
struct Room {
    rev: u64,
    payload: Value,
    password_hash: Option<String>,
    clients: Vec<ClientSession>,
}

#[derive(Debug, Clone)]
pub struct JoinSnapshot {
    pub client_id: u64,
    pub rev: u64,
    pub payload: Value,
    pub peers: Vec<Peer>,
    pub transport_token: String,
}

#[derive(Debug, Clone)]
pub enum ApplyResult {
    Applied { ack: Value },
    Conflict { message: Value },
}

pub struct Rooms {
    storage: Storage,
    inner: RwLock<HashMap<String, Room>>,
    pending_saves: Mutex<HashMap<String, JoinHandle<()>>>,
    next_client_id: AtomicU64,
    server_id: String,
    max_document_bytes: usize,
}

impl Rooms {
    pub fn new(storage: Storage, max_document_bytes: usize) -> Arc<Self> {
        Arc::new(Self {
            storage,
            inner: RwLock::new(HashMap::new()),
            pending_saves: Mutex::new(HashMap::new()),
            next_client_id: AtomicU64::new(1),
            server_id: Uuid::new_v4().to_string(),
            max_document_bytes,
        })
    }

    pub fn server_id(&self) -> &str {
        &self.server_id
    }

    pub async fn join(
        &self,
        room_id: &str,
        device_id: &str,
        device_name: Option<String>,
        room_password: Option<&str>,
        supports_patch: bool,
        tx: UnboundedSender<OutboundMessage>,
    ) -> Result<JoinSnapshot> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        validate_id("device_id", device_id).map_err(anyhow::Error::msg)?;

        let loaded = self
            .storage
            .load_room(room_id)
            .await?
            .unwrap_or_else(|| StoredRoom::empty(room_id));

        let client_id = self.next_client_id.fetch_add(1, Ordering::Relaxed);
        let transport_token = Uuid::new_v4().to_string();
        let mut store_password_init = None;
        let snapshot = {
            let mut rooms = self.inner.write().await;
            if !rooms.contains_key(room_id) {
                let mut loaded = loaded.clone();
                if loaded.password_hash.is_none() {
                    let hash = room_password_hash(room_id, room_password)?;
                    loaded.password_hash = Some(hash);
                    loaded.updated_at_unix_ms = now_unix_ms();
                    store_password_init = Some(loaded.clone());
                }
                rooms.insert(
                    room_id.to_owned(),
                    Room {
                        rev: loaded.rev,
                        payload: loaded.payload,
                        password_hash: loaded.password_hash,
                        clients: Vec::new(),
                    },
                );
            }
            let room = rooms
                .get_mut(room_id)
                .ok_or_else(|| anyhow!("room is not active"))?;
            verify_room_password(room_id, room.password_hash.as_deref(), room_password)?;
            room.clients.push(ClientSession {
                client_id,
                device_id: device_id.to_owned(),
                device_name,
                supports_patch,
                transport_token: transport_token.clone(),
                udp_endpoint: None,
                tx,
            });

            JoinSnapshot {
                client_id,
                rev: room.rev,
                payload: room.payload.clone(),
                peers: peers(&room.clients),
                transport_token,
            }
        };

        if let Some(store) = store_password_init {
            if let Err(err) = self.storage.save_room(&store).await {
                self.leave(room_id, client_id).await;
                return Err(err);
            }
        }
        self.broadcast_presence(room_id).await;
        Ok(snapshot)
    }

    pub async fn leave(&self, room_id: &str, client_id: u64) {
        let mut should_broadcast = false;
        {
            let mut rooms = self.inner.write().await;
            if let Some(room) = rooms.get_mut(room_id) {
                let before = room.clients.len();
                room.clients.retain(|client| client.client_id != client_id);
                should_broadcast = room.clients.len() != before;
            }
        }

        if should_broadcast {
            self.broadcast_presence(room_id).await;
        }
    }

    pub async fn state(&self, room_id: &str) -> Result<(u64, Value)> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        let loaded = self
            .storage
            .load_room(room_id)
            .await?
            .unwrap_or_else(|| StoredRoom::empty(room_id));
        let rooms = self.inner.read().await;
        if let Some(room) = rooms.get(room_id) {
            return Ok((room.rev, room.payload.clone()));
        }
        Ok((loaded.rev, loaded.payload))
    }

    pub async fn apply_full(
        &self,
        room_id: &str,
        source_client_id: u64,
        source_device_id: &str,
        seq: Option<u64>,
        client_ts: Option<u64>,
        base_rev: u64,
        payload: Value,
    ) -> Result<ApplyResult> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        validate_id("device_id", source_device_id).map_err(anyhow::Error::msg)?;

        let payload_size = serialized_size(&payload);
        if payload_size > self.max_document_bytes {
            return Err(anyhow!(
                "payload too large: {payload_size} > {}",
                self.max_document_bytes
            ));
        }

        let (store, recipients, outbound, result) = {
            let mut rooms = self.inner.write().await;
            let room = rooms
                .get_mut(room_id)
                .ok_or_else(|| anyhow!("room is not active"))?;

            if base_rev != room.rev {
                let message = conflict(room_id, seq, room.rev, room.payload.clone());
                return Ok(ApplyResult::Conflict { message });
            }

            room.rev += 1;
            room.payload = payload.clone();
            let rev = room.rev;
            let outbound = remote_edit(room_id, source_device_id, seq, rev, payload.clone());
            let recipients = room
                .clients
                .iter()
                .filter(|client| {
                    client.client_id != source_client_id && client.device_id != source_device_id
                })
                .map(|client| client.tx.clone())
                .collect::<Vec<_>>();
            let store = StoredRoom {
                room_id: room_id.to_owned(),
                password_hash: room.password_hash.clone(),
                rev,
                payload,
                updated_at_unix_ms: now_unix_ms(),
            };
            let result = ApplyResult::Applied {
                ack: ack(room_id, seq, rev, client_ts),
            };
            (store, recipients, outbound, result)
        };

        self.schedule_save(store).await;
        for tx in recipients {
            let _ = tx.send(OutboundMessage {
                value: outbound.clone(),
                compressible: true,
            });
        }

        Ok(result)
    }

    pub async fn apply_patch(
        &self,
        room_id: &str,
        source_client_id: u64,
        source_device_id: &str,
        seq: Option<u64>,
        client_ts: Option<u64>,
        base_rev: u64,
        patch: ReplacePatch,
    ) -> Result<ApplyResult> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        validate_id("device_id", source_device_id).map_err(anyhow::Error::msg)?;

        if patch.kind != "text" {
            return Err(anyhow!("unsupported patch kind: {}", patch.kind));
        }

        let (store, recipients, patch_message, full_message, result) = {
            let mut rooms = self.inner.write().await;
            let room = rooms
                .get_mut(room_id)
                .ok_or_else(|| anyhow!("room is not active"))?;

            if base_rev != room.rev {
                let message = conflict(room_id, seq, room.rev, room.payload.clone());
                return Ok(ApplyResult::Conflict { message });
            }

            let current_text = room
                .payload
                .get("text")
                .and_then(Value::as_str)
                .ok_or_else(|| anyhow!("patch requires text payload"))?;
            let next_text = apply_text_replace(current_text, &patch)?;
            let payload = json!({
                "kind": "text",
                "text": next_text
            });

            let payload_size = serialized_size(&payload);
            if payload_size > self.max_document_bytes {
                return Err(anyhow!(
                    "payload too large: {payload_size} > {}",
                    self.max_document_bytes
                ));
            }

            room.rev += 1;
            room.payload = payload.clone();
            let rev = room.rev;
            let recipients = room
                .clients
                .iter()
                .filter(|client| {
                    client.client_id != source_client_id && client.device_id != source_device_id
                })
                .map(|client| (client.tx.clone(), client.supports_patch))
                .collect::<Vec<_>>();
            let patch_message = remote_patch(room_id, source_device_id, seq, rev, patch);
            let full_message = remote_edit(room_id, source_device_id, seq, rev, payload.clone());
            let store = StoredRoom {
                room_id: room_id.to_owned(),
                password_hash: room.password_hash.clone(),
                rev,
                payload,
                updated_at_unix_ms: now_unix_ms(),
            };
            let result = ApplyResult::Applied {
                ack: ack(room_id, seq, rev, client_ts),
            };
            (store, recipients, patch_message, full_message, result)
        };

        self.schedule_save(store).await;
        for (tx, supports_patch) in recipients {
            let _ = tx.send(OutboundMessage {
                value: if supports_patch {
                    patch_message.clone()
                } else {
                    full_message.clone()
                },
                compressible: !supports_patch,
            });
        }

        Ok(result)
    }

    pub async fn send_signal(
        &self,
        room_id: &str,
        source_client_id: u64,
        source_device_id: &str,
        seq: Option<u64>,
        to_device_id: Option<&str>,
        payload: Value,
    ) -> Result<Value> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        validate_id("device_id", source_device_id).map_err(anyhow::Error::msg)?;
        if let Some(to_device_id) = to_device_id {
            validate_id("to", to_device_id).map_err(anyhow::Error::msg)?;
        }

        let (message, recipients) = {
            let rooms = self.inner.read().await;
            let room = rooms
                .get(room_id)
                .ok_or_else(|| anyhow!("room is not active"))?;
            let recipients = room
                .clients
                .iter()
                .filter(|client| client.client_id != source_client_id)
                .filter(|client| {
                    to_device_id
                        .map(|target| client.device_id == target)
                        .unwrap_or(true)
                })
                .map(|client| client.tx.clone())
                .collect::<Vec<_>>();
            let message = peer_signal(room_id, source_device_id, to_device_id, payload);
            (message, recipients)
        };

        let delivered = recipients.len();
        for tx in recipients {
            let _ = tx.send(OutboundMessage {
                value: message.clone(),
                compressible: true,
            });
        }
        Ok(signal_ack(room_id, seq, delivered))
    }

    pub async fn register_udp_endpoint(
        &self,
        room_id: &str,
        device_id: &str,
        client_id: u64,
        transport_token: &str,
        public_addr: String,
        seen_at_unix_ms: u64,
    ) -> Result<Vec<UdpPeerEndpoint>> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        validate_id("device_id", device_id).map_err(anyhow::Error::msg)?;

        let (endpoint, peers, recipients) = {
            let mut rooms = self.inner.write().await;
            let room = rooms
                .get_mut(room_id)
                .ok_or_else(|| anyhow!("room is not active"))?;

            let session = room
                .clients
                .iter_mut()
                .find(|client| client.client_id == client_id && client.device_id == device_id)
                .ok_or_else(|| anyhow!("client session is not active"))?;

            if session.transport_token != transport_token {
                return Err(anyhow!("invalid transport token"));
            }

            let endpoint = UdpPeerEndpoint {
                device_id: session.device_id.clone(),
                device_name: session.device_name.clone(),
                public_addr,
                seen_at_unix_ms,
            };
            session.udp_endpoint = Some(endpoint.clone());

            let peers = room
                .clients
                .iter()
                .filter(|client| client.client_id != client_id)
                .filter_map(|client| client.udp_endpoint.clone())
                .collect::<Vec<_>>();
            let recipients = room
                .clients
                .iter()
                .filter(|client| client.client_id != client_id)
                .map(|client| client.tx.clone())
                .collect::<Vec<_>>();
            (endpoint, peers, recipients)
        };

        let message = peer_signal(
            room_id,
            device_id,
            None,
            json!({
                "kind": "udp.endpoint",
                "peer": endpoint
            }),
        );
        for tx in recipients {
            let _ = tx.send(OutboundMessage {
                value: message.clone(),
                compressible: false,
            });
        }

        Ok(peers)
    }

    async fn schedule_save(&self, store: StoredRoom) {
        let mut pending = self.pending_saves.lock().await;
        if let Some(handle) = pending.remove(&store.room_id) {
            handle.abort();
        }
        let storage = self.storage.clone();
        let room_id = store.room_id.clone();
        let task_room_id = room_id.clone();
        let handle = tokio::spawn(async move {
            sleep(Duration::from_millis(350)).await;
            if let Err(err) = storage.save_room(&store).await {
                warn!("save room {} failed: {}", task_room_id, err);
            }
        });
        pending.insert(room_id, handle);
    }

    async fn broadcast_presence(&self, room_id: &str) {
        let (message, recipients) = {
            let rooms = self.inner.read().await;
            let Some(room) = rooms.get(room_id) else {
                return;
            };
            let peers = peers(&room.clients);
            let message = presence(room_id, room.clients.len(), peers);
            let recipients = room
                .clients
                .iter()
                .map(|client| client.tx.clone())
                .collect::<Vec<_>>();
            (message, recipients)
        };

        for tx in recipients {
            let _ = tx.send(OutboundMessage {
                value: message.clone(),
                compressible: false,
            });
        }
    }
}

fn apply_text_replace(current: &str, patch: &ReplacePatch) -> Result<String> {
    if patch.start > patch.end {
        return Err(anyhow!("patch start is after end"));
    }
    let start = utf16_index_to_byte_index(current, patch.start)
        .ok_or_else(|| anyhow!("patch start is not on a character boundary"))?;
    let end = utf16_index_to_byte_index(current, patch.end)
        .ok_or_else(|| anyhow!("patch end is not on a character boundary"))?;
    if start > end {
        return Err(anyhow!("patch byte start is after end"));
    }

    let mut next = String::with_capacity(current.len() + patch.text.len());
    next.push_str(&current[..start]);
    next.push_str(&patch.text);
    next.push_str(&current[end..]);
    Ok(next)
}

fn utf16_index_to_byte_index(text: &str, target: usize) -> Option<usize> {
    let mut units = 0;
    for (byte_index, ch) in text.char_indices() {
        if units == target {
            return Some(byte_index);
        }
        units += ch.len_utf16();
        if units > target {
            return None;
        }
    }
    if units == target {
        Some(text.len())
    } else {
        None
    }
}

fn room_password_hash(room_id: &str, room_password: Option<&str>) -> Result<String> {
    let password = room_password
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .ok_or_else(|| anyhow!("room password is required"))?;
    Ok(hash_room_password(room_id, password))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_replace_uses_utf16_indices() {
        let patch = ReplacePatch {
            kind: "text".to_owned(),
            start: 1,
            end: 2,
            text: "好".to_owned(),
        };
        assert_eq!(apply_text_replace("a你b", &patch).unwrap(), "a好b");
    }

    #[test]
    fn text_replace_rejects_split_surrogate_pair() {
        let patch = ReplacePatch {
            kind: "text".to_owned(),
            start: 1,
            end: 2,
            text: "x".to_owned(),
        };
        assert!(apply_text_replace("😀", &patch).is_err());
    }
}

fn verify_room_password(
    room_id: &str,
    expected_hash: Option<&str>,
    room_password: Option<&str>,
) -> Result<()> {
    let expected_hash = expected_hash.ok_or_else(|| anyhow!("room password is required"))?;
    let actual_hash = room_password_hash(room_id, room_password)?;
    if actual_hash == expected_hash {
        Ok(())
    } else {
        Err(anyhow!("invalid room password"))
    }
}

fn hash_room_password(room_id: &str, password: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(b"syncinput-room-password-v1\0");
    hasher.update(room_id.as_bytes());
    hasher.update(b"\0");
    hasher.update(password.as_bytes());
    hex::encode(hasher.finalize())
}

fn peers(clients: &[ClientSession]) -> Vec<Peer> {
    clients
        .iter()
        .map(|client| Peer {
            device_id: client.device_id.clone(),
            device_name: client.device_name.clone(),
        })
        .collect()
}
