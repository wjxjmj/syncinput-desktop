use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use anyhow::{Result, anyhow};
use serde_json::Value;
use sha2::{Digest, Sha256};
use tokio::sync::{RwLock, mpsc::UnboundedSender};
use uuid::Uuid;

use crate::protocol::{Peer, ack, conflict, presence, remote_edit, serialized_size, validate_id};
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
}

#[derive(Debug, Clone)]
pub enum ApplyResult {
    Applied { ack: Value },
    Conflict { message: Value },
}

pub struct Rooms {
    storage: Storage,
    inner: RwLock<HashMap<String, Room>>,
    next_client_id: AtomicU64,
    server_id: String,
    max_document_bytes: usize,
}

impl Rooms {
    pub fn new(storage: Storage, max_document_bytes: usize) -> Arc<Self> {
        Arc::new(Self {
            storage,
            inner: RwLock::new(HashMap::new()),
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
                tx,
            });

            JoinSnapshot {
                client_id,
                rev: room.rev,
                payload: room.payload.clone(),
                peers: peers(&room.clients),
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
            let outbound = remote_edit(room_id, source_device_id, rev, payload.clone());
            let recipients = room
                .clients
                .iter()
                .filter(|client| client.client_id != source_client_id)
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
                ack: ack(room_id, seq, rev),
            };
            (store, recipients, outbound, result)
        };

        self.storage.save_room(&store).await?;
        for tx in recipients {
            let _ = tx.send(OutboundMessage {
                value: outbound.clone(),
                compressible: true,
            });
        }

        Ok(result)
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

fn room_password_hash(room_id: &str, room_password: Option<&str>) -> Result<String> {
    let password = room_password
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .ok_or_else(|| anyhow!("room password is required"))?;
    Ok(hash_room_password(room_id, password))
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
