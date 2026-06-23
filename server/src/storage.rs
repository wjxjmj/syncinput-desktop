use std::path::{Path, PathBuf};

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::fs;

use crate::protocol::{default_payload, validate_id};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StoredRoom {
    pub room_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub password_hash: Option<String>,
    pub rev: u64,
    pub payload: Value,
    pub updated_at_unix_ms: u128,
}

#[derive(Debug, Clone)]
pub struct Storage {
    rooms_dir: PathBuf,
}

impl Storage {
    pub async fn new(root: impl AsRef<Path>) -> Result<Self> {
        let rooms_dir = root.as_ref().join("rooms");
        fs::create_dir_all(&rooms_dir)
            .await
            .with_context(|| format!("create {}", rooms_dir.display()))?;
        Ok(Self { rooms_dir })
    }

    pub async fn load_room(&self, room_id: &str) -> Result<Option<StoredRoom>> {
        validate_id("room_id", room_id).map_err(anyhow::Error::msg)?;
        let path = self.room_path(room_id);
        let data = match fs::read(&path).await {
            Ok(data) => data,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(err) => return Err(err).with_context(|| format!("read {}", path.display())),
        };
        let stored =
            serde_json::from_slice(&data).with_context(|| format!("parse {}", path.display()))?;
        Ok(Some(stored))
    }

    pub async fn save_room(&self, room: &StoredRoom) -> Result<()> {
        validate_id("room_id", &room.room_id).map_err(anyhow::Error::msg)?;
        let path = self.room_path(&room.room_id);
        let tmp = path.with_extension("json.tmp");
        let data = serde_json::to_vec_pretty(room)?;
        fs::write(&tmp, data)
            .await
            .with_context(|| format!("write {}", tmp.display()))?;
        fs::rename(&tmp, &path)
            .await
            .with_context(|| format!("rename {} to {}", tmp.display(), path.display()))?;
        Ok(())
    }

    fn room_path(&self, room_id: &str) -> PathBuf {
        self.rooms_dir.join(format!("{room_id}.json"))
    }
}

impl StoredRoom {
    pub fn empty(room_id: impl Into<String>) -> Self {
        Self {
            room_id: room_id.into(),
            password_hash: None,
            rev: 0,
            payload: default_payload(),
            updated_at_unix_ms: now_unix_ms(),
        }
    }
}

pub fn now_unix_ms() -> u128 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_millis())
        .unwrap_or(0)
}
