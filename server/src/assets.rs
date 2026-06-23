use std::path::{Path, PathBuf};

use anyhow::{Context, Result, anyhow};
use axum::body::Bytes;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::fs;
use uuid::Uuid;

use crate::protocol::validate_id;

#[derive(Debug, Clone, Deserialize)]
pub struct AssetInitRequest {
    pub room_id: String,
    pub device_id: String,
    #[serde(default)]
    pub token: Option<String>,
    pub name: String,
    pub mime: String,
    pub size: u64,
    #[serde(default)]
    pub sha256: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct AssetInitResponse {
    pub asset_id: String,
    pub asset_uri: String,
    pub upload_url: String,
    pub max_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AssetMeta {
    pub asset_id: String,
    pub room_id: String,
    pub device_id: String,
    pub name: String,
    pub mime: String,
    pub size: u64,
    pub sha256: Option<String>,
    pub uploaded: bool,
}

#[derive(Debug, Clone)]
pub struct AssetStore {
    root: PathBuf,
    max_asset_bytes: u64,
}

impl AssetStore {
    pub async fn new(root: impl AsRef<Path>, max_asset_bytes: usize) -> Result<Self> {
        let root = root.as_ref().join("assets");
        fs::create_dir_all(&root)
            .await
            .with_context(|| format!("create {}", root.display()))?;
        Ok(Self {
            root,
            max_asset_bytes: max_asset_bytes as u64,
        })
    }

    pub async fn init(&self, req: AssetInitRequest) -> Result<AssetInitResponse> {
        validate_id("room_id", &req.room_id).map_err(anyhow::Error::msg)?;
        validate_id("device_id", &req.device_id).map_err(anyhow::Error::msg)?;
        if req.size == 0 {
            return Err(anyhow!("asset size is empty"));
        }
        if req.size > self.max_asset_bytes {
            return Err(anyhow!(
                "asset too large: {} > {}",
                req.size,
                self.max_asset_bytes
            ));
        }
        if req.name.len() > 255 {
            return Err(anyhow!("asset name is too long"));
        }
        if req.mime.len() > 128 || !req.mime.contains('/') {
            return Err(anyhow!("invalid asset mime"));
        }
        if let Some(hash) = &req.sha256 {
            if hash.len() != 64 || !hash.bytes().all(|byte| byte.is_ascii_hexdigit()) {
                return Err(anyhow!("invalid sha256"));
            }
        }

        let asset_id = Uuid::new_v4().to_string();
        let meta = AssetMeta {
            asset_id: asset_id.clone(),
            room_id: req.room_id,
            device_id: req.device_id,
            name: req.name,
            mime: req.mime,
            size: req.size,
            sha256: req.sha256.map(|hash| hash.to_ascii_lowercase()),
            uploaded: false,
        };

        self.save_meta(&meta).await?;
        Ok(AssetInitResponse {
            asset_id: asset_id.clone(),
            asset_uri: format!("asset://{asset_id}"),
            upload_url: format!("/v1/assets/{asset_id}"),
            max_bytes: self.max_asset_bytes,
        })
    }

    pub async fn upload(&self, asset_id: &str, body: Bytes) -> Result<AssetMeta> {
        validate_asset_id(asset_id)?;
        let mut meta = self.load_meta(asset_id).await?;
        if body.len() as u64 != meta.size {
            return Err(anyhow!(
                "asset size mismatch: got {}, expected {}",
                body.len(),
                meta.size
            ));
        }
        if let Some(expected) = &meta.sha256 {
            let actual = hex::encode(Sha256::digest(&body));
            if &actual != expected {
                return Err(anyhow!("asset sha256 mismatch"));
            }
        }

        let path = self.blob_path(asset_id);
        let tmp = path.with_extension("bin.tmp");
        fs::write(&tmp, body)
            .await
            .with_context(|| format!("write {}", tmp.display()))?;
        fs::rename(&tmp, &path)
            .await
            .with_context(|| format!("rename {} to {}", tmp.display(), path.display()))?;

        meta.uploaded = true;
        self.save_meta(&meta).await?;
        Ok(meta)
    }

    pub async fn load_uploaded(&self, asset_id: &str) -> Result<(AssetMeta, Vec<u8>)> {
        validate_asset_id(asset_id)?;
        let meta = self.load_meta(asset_id).await?;
        if !meta.uploaded {
            return Err(anyhow!("asset has not been uploaded"));
        }
        let path = self.blob_path(asset_id);
        let bytes = fs::read(&path)
            .await
            .with_context(|| format!("read {}", path.display()))?;
        Ok((meta, bytes))
    }

    async fn load_meta(&self, asset_id: &str) -> Result<AssetMeta> {
        let path = self.meta_path(asset_id);
        let data = fs::read(&path)
            .await
            .with_context(|| format!("read {}", path.display()))?;
        serde_json::from_slice(&data).with_context(|| format!("parse {}", path.display()))
    }

    async fn save_meta(&self, meta: &AssetMeta) -> Result<()> {
        let path = self.meta_path(&meta.asset_id);
        let tmp = path.with_extension("json.tmp");
        let data = serde_json::to_vec_pretty(meta)?;
        fs::write(&tmp, data)
            .await
            .with_context(|| format!("write {}", tmp.display()))?;
        fs::rename(&tmp, &path)
            .await
            .with_context(|| format!("rename {} to {}", tmp.display(), path.display()))?;
        Ok(())
    }

    fn meta_path(&self, asset_id: &str) -> PathBuf {
        self.root.join(format!("{asset_id}.json"))
    }

    fn blob_path(&self, asset_id: &str) -> PathBuf {
        self.root.join(format!("{asset_id}.bin"))
    }
}

fn validate_asset_id(asset_id: &str) -> Result<()> {
    if Uuid::parse_str(asset_id).is_err() {
        return Err(anyhow!("invalid asset id"));
    }
    Ok(())
}
