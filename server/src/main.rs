mod assets;
mod codec;
mod protocol;
mod rooms;
mod storage;
mod udp;

use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result};
use assets::{AssetInitRequest, AssetStore};
use axum::body::{Body, Bytes};
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{DefaultBodyLimit, Path, State};
use axum::http::{HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::{Json, Router};
use protocol::{
    ClientHello, ClientMessage, ServerLimits, ServerTransport, error, pong, server_hello,
    state as state_message,
};
use rooms::{ApplyResult, OutboundMessage, Rooms};
use serde_json::json;
use tokio::sync::mpsc;
use tokio::time::timeout;
use tracing::{error as log_error, info, warn};

#[derive(Debug, Clone)]
struct Config {
    bind: SocketAddr,
    udp_bind: Option<SocketAddr>,
    token: Option<String>,
    data_dir: PathBuf,
    max_message_bytes: usize,
    max_document_bytes: usize,
    max_asset_bytes: usize,
    compression_min_bytes: usize,
    zstd_level: i32,
}

impl Config {
    fn from_env() -> Result<Self> {
        let bind = env_or("SYNCINPUT_BIND", "0.0.0.0:8787")
            .parse()
            .context("parse SYNCINPUT_BIND")?;
        let udp_bind = parse_udp_bind(bind)?;
        let token = std::env::var("SYNCINPUT_TOKEN")
            .ok()
            .filter(|value| !value.trim().is_empty());
        let data_dir = PathBuf::from(env_or("SYNCINPUT_DATA_DIR", "./data"));
        Ok(Self {
            bind,
            udp_bind,
            token,
            data_dir,
            max_message_bytes: parse_env("SYNCINPUT_MAX_MESSAGE_BYTES", 2 * 1024 * 1024)?,
            max_document_bytes: parse_env("SYNCINPUT_MAX_DOCUMENT_BYTES", 1024 * 1024)?,
            max_asset_bytes: parse_env("SYNCINPUT_MAX_ASSET_BYTES", 20 * 1024 * 1024)?,
            compression_min_bytes: parse_env("SYNCINPUT_COMPRESSION_MIN_BYTES", 1024)?,
            zstd_level: parse_env("SYNCINPUT_ZSTD_LEVEL", 3)?,
        })
    }

    fn limits(&self) -> ServerLimits {
        ServerLimits {
            max_message_bytes: self.max_message_bytes,
            max_document_bytes: self.max_document_bytes,
            max_asset_bytes: self.max_asset_bytes,
            compression_min_bytes: self.compression_min_bytes,
        }
    }

    fn token_matches(&self, token: Option<&str>) -> bool {
        match &self.token {
            Some(expected) => token.is_some_and(|actual| actual == expected),
            None => true,
        }
    }
}

#[derive(Clone)]
struct AppState {
    config: Arc<Config>,
    rooms: Arc<Rooms>,
    assets: Arc<AssetStore>,
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "syncinput_server=info,tower_http=info".into()),
        )
        .init();

    let config = Arc::new(Config::from_env()?);
    tokio::fs::create_dir_all(&config.data_dir)
        .await
        .with_context(|| format!("create {}", config.data_dir.display()))?;

    if config.token.is_none() {
        warn!("SYNCINPUT_TOKEN is not set; websocket and upload endpoints are unauthenticated");
    }

    let storage = storage::Storage::new(&config.data_dir).await?;
    let rooms = Rooms::new(storage, config.max_document_bytes);
    let assets = Arc::new(AssetStore::new(&config.data_dir, config.max_asset_bytes).await?);
    let app_state = AppState {
        config: Arc::clone(&config),
        rooms,
        assets,
    };

    if let Some(udp_bind) = config.udp_bind {
        let rooms = Arc::clone(&app_state.rooms);
        let udp_config = Arc::clone(&config);
        tokio::spawn(async move {
            if let Err(err) = udp::run_udp_probe_server(udp_bind, rooms, udp_config).await {
                log_error!("UDP transport probe server stopped: {err:#}");
            }
        });
    } else {
        info!("syncinput-server UDP transport probe is disabled");
    }

    let app = Router::new()
        .route("/health", get(health))
        .route("/ws", get(ws_handler))
        .route("/v1/assets/init", post(asset_init))
        .route("/v1/assets/{asset_id}", put(asset_upload).get(asset_get))
        .layer(DefaultBodyLimit::max(config.max_asset_bytes + 1024))
        .with_state(app_state);

    let listener = tokio::net::TcpListener::bind(config.bind)
        .await
        .with_context(|| format!("bind {}", config.bind))?;
    info!("syncinput-server listening on {}", config.bind);

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await?;

    Ok(())
}

async fn health(State(app): State<AppState>) -> impl IntoResponse {
    Json(json!({
        "ok": true,
        "service": "syncinput-server",
        "version": env!("CARGO_PKG_VERSION"),
        "server_id": app.rooms.server_id(),
        "auth": app.config.token.is_some(),
        "udp": app.config.udp_bind.map(|addr| addr.to_string())
    }))
}

async fn ws_handler(ws: WebSocketUpgrade, State(app): State<AppState>) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_socket(socket, app))
}

async fn handle_socket(mut socket: WebSocket, app: AppState) {
    let hello = match read_hello(&mut socket, &app).await {
        Ok(hello) => hello,
        Err(message) => {
            let _ = send_direct(
                &mut socket,
                error("bad_hello", message),
                false,
                false,
                &app.config,
            )
            .await;
            return;
        }
    };

    if !app.config.token_matches(hello.token.as_deref()) {
        let _ = send_direct(
            &mut socket,
            error("unauthorized", "invalid token"),
            false,
            false,
            &app.config,
        )
        .await;
        return;
    }

    let supports_zstd = hello.capabilities.supports_zstd();
    let supports_patch = hello.capabilities.patch;
    let room_id = hello.room_id.clone();
    let device_id = hello.device_id.clone();
    let (tx, mut rx) = mpsc::unbounded_channel::<OutboundMessage>();

    let joined = match app
        .rooms
        .join(
            &room_id,
            &device_id,
            hello.device_name.clone(),
            hello.room_password.as_deref(),
            supports_patch,
            tx,
        )
        .await
    {
        Ok(joined) => joined,
        Err(err) => {
            warn!("websocket join failed: {}", err);
            let _ = send_direct(
                &mut socket,
                error("bad_hello", err.to_string()),
                false,
                false,
                &app.config,
            )
            .await;
            return;
        }
    };

    let hello_message = server_hello(
        app.rooms.server_id(),
        joined.client_id,
        &room_id,
        joined.rev,
        joined.peers,
        &app.config.limits(),
        app.config.udp_bind.map(|addr| ServerTransport {
            udp_enabled: true,
            udp_port: Some(addr.port()),
            transport_token: joined.transport_token.clone(),
        }),
    );
    if send_direct(
        &mut socket,
        hello_message,
        supports_zstd,
        false,
        &app.config,
    )
    .await
    .is_err()
    {
        app.rooms.leave(&room_id, joined.client_id).await;
        return;
    }

    if send_direct(
        &mut socket,
        state_message(&room_id, joined.rev, joined.payload),
        supports_zstd,
        true,
        &app.config,
    )
    .await
    .is_err()
    {
        app.rooms.leave(&room_id, joined.client_id).await;
        return;
    }

    loop {
        tokio::select! {
            inbound = socket.recv() => {
                let Some(inbound) = inbound else { break };
                match inbound {
                    Ok(Message::Close(_)) => break,
                    Ok(Message::Ping(payload)) => {
                        if socket.send(Message::Pong(payload)).await.is_err() {
                            break;
                        }
                    }
                    Ok(Message::Pong(_)) => {}
                    Ok(message) => {
                        if handle_client_message(message, &mut socket, &app, joined.client_id, &room_id, &device_id, supports_zstd).await.is_err() {
                            break;
                        }
                    }
                    Err(err) => {
                        warn!("websocket receive error: {}", err);
                        break;
                    }
                }
            }
            outbound = rx.recv() => {
                let Some(outbound) = outbound else { break };
                if send_direct(&mut socket, outbound.value, supports_zstd, outbound.compressible, &app.config).await.is_err() {
                    break;
                }
            }
        }
    }

    app.rooms.leave(&room_id, joined.client_id).await;
}

async fn read_hello(socket: &mut WebSocket, app: &AppState) -> Result<ClientHello, String> {
    let message = timeout(Duration::from_secs(10), socket.recv())
        .await
        .map_err(|_| "timed out waiting for client.hello".to_owned())?
        .ok_or_else(|| "connection closed before client.hello".to_owned())?
        .map_err(|err| err.to_string())?;

    let text = codec::decode_message(message, app.config.max_message_bytes)?;
    match serde_json::from_str::<ClientMessage>(&text).map_err(|err| err.to_string())? {
        ClientMessage::ClientHello(hello) => {
            if hello.v != protocol::PROTOCOL_VERSION {
                return Err(format!("unsupported protocol version {}", hello.v));
            }
            Ok(hello)
        }
        _ => Err("first message must be client.hello".into()),
    }
}

async fn handle_client_message(
    message: Message,
    socket: &mut WebSocket,
    app: &AppState,
    client_id: u64,
    room_id: &str,
    device_id: &str,
    supports_zstd: bool,
) -> Result<(), ()> {
    let text = match codec::decode_message(message, app.config.max_message_bytes) {
        Ok(text) => text,
        Err(err) => {
            let _ = send_direct(
                socket,
                error("bad_message", err),
                supports_zstd,
                false,
                &app.config,
            )
            .await;
            return Ok(());
        }
    };

    let client_message = match serde_json::from_str::<ClientMessage>(&text) {
        Ok(message) => message,
        Err(err) => {
            let _ = send_direct(
                socket,
                error("bad_message", err.to_string()),
                supports_zstd,
                false,
                &app.config,
            )
            .await;
            return Ok(());
        }
    };

    match client_message {
        ClientMessage::ClientHello(_) => {
            send_direct(
                socket,
                error(
                    "bad_message",
                    "client.hello is only valid as the first message",
                ),
                supports_zstd,
                false,
                &app.config,
            )
            .await
            .map_err(|_| ())?;
        }
        ClientMessage::EditFull(edit) => {
            if edit
                .room_id
                .as_deref()
                .is_some_and(|edit_room| edit_room != room_id)
                || edit
                    .device_id
                    .as_deref()
                    .is_some_and(|edit_device| edit_device != device_id)
            {
                send_direct(
                    socket,
                    error(
                        "bad_message",
                        "room_id or device_id does not match this session",
                    ),
                    supports_zstd,
                    false,
                    &app.config,
                )
                .await
                .map_err(|_| ())?;
                return Ok(());
            }

            match app
                .rooms
                .apply_full(
                    room_id,
                    client_id,
                    device_id,
                    edit.seq,
                    edit.client_ts,
                    edit.base_rev,
                    edit.payload,
                )
                .await
            {
                Ok(ApplyResult::Applied { ack, .. }) => {
                    send_direct(socket, ack, supports_zstd, false, &app.config)
                        .await
                        .map_err(|_| ())?;
                }
                Ok(ApplyResult::Conflict { message, .. }) => {
                    send_direct(socket, message, supports_zstd, true, &app.config)
                        .await
                        .map_err(|_| ())?;
                }
                Err(err) => {
                    send_direct(
                        socket,
                        error("apply_failed", err.to_string()),
                        supports_zstd,
                        false,
                        &app.config,
                    )
                    .await
                    .map_err(|_| ())?;
                }
            }
        }
        ClientMessage::EditPatch(edit) => {
            if edit
                .room_id
                .as_deref()
                .is_some_and(|edit_room| edit_room != room_id)
                || edit
                    .device_id
                    .as_deref()
                    .is_some_and(|edit_device| edit_device != device_id)
            {
                send_direct(
                    socket,
                    error(
                        "bad_message",
                        "room_id or device_id does not match this session",
                    ),
                    supports_zstd,
                    false,
                    &app.config,
                )
                .await
                .map_err(|_| ())?;
                return Ok(());
            }

            match app
                .rooms
                .apply_patch(
                    room_id,
                    client_id,
                    device_id,
                    edit.seq,
                    edit.client_ts,
                    edit.base_rev,
                    edit.patch,
                )
                .await
            {
                Ok(ApplyResult::Applied { ack, .. }) => {
                    send_direct(socket, ack, supports_zstd, false, &app.config)
                        .await
                        .map_err(|_| ())?;
                }
                Ok(ApplyResult::Conflict { message, .. }) => {
                    send_direct(socket, message, supports_zstd, true, &app.config)
                        .await
                        .map_err(|_| ())?;
                }
                Err(err) => {
                    send_direct(
                        socket,
                        error("apply_failed", err.to_string()),
                        supports_zstd,
                        false,
                        &app.config,
                    )
                    .await
                    .map_err(|_| ())?;
                }
            }
        }
        ClientMessage::PeerSignal(signal) => {
            if signal
                .room_id
                .as_deref()
                .is_some_and(|signal_room| signal_room != room_id)
                || signal
                    .device_id
                    .as_deref()
                    .is_some_and(|signal_device| signal_device != device_id)
            {
                send_direct(
                    socket,
                    error(
                        "bad_message",
                        "room_id or device_id does not match this session",
                    ),
                    supports_zstd,
                    false,
                    &app.config,
                )
                .await
                .map_err(|_| ())?;
                return Ok(());
            }

            match app
                .rooms
                .send_signal(
                    room_id,
                    client_id,
                    device_id,
                    signal.seq,
                    signal.to.as_deref(),
                    signal.payload,
                )
                .await
            {
                Ok(ack) => {
                    send_direct(socket, ack, supports_zstd, false, &app.config)
                        .await
                        .map_err(|_| ())?;
                }
                Err(err) => {
                    send_direct(
                        socket,
                        error("signal_failed", err.to_string()),
                        supports_zstd,
                        false,
                        &app.config,
                    )
                    .await
                    .map_err(|_| ())?;
                }
            }
        }
        ClientMessage::StateGet { .. } => match app.rooms.state(room_id).await {
            Ok((rev, payload)) => {
                send_direct(
                    socket,
                    state_message(room_id, rev, payload),
                    supports_zstd,
                    true,
                    &app.config,
                )
                .await
                .map_err(|_| ())?;
            }
            Err(err) => {
                send_direct(
                    socket,
                    error("state_failed", err.to_string()),
                    supports_zstd,
                    false,
                    &app.config,
                )
                .await
                .map_err(|_| ())?;
            }
        },
        ClientMessage::Ping { ts } => {
            send_direct(socket, pong(ts), supports_zstd, false, &app.config)
                .await
                .map_err(|_| ())?;
        }
    }

    Ok(())
}

async fn send_direct(
    socket: &mut WebSocket,
    value: serde_json::Value,
    supports_zstd: bool,
    compressible: bool,
    config: &Config,
) -> Result<(), axum::Error> {
    match codec::encode_value(
        &value,
        supports_zstd,
        compressible,
        config.compression_min_bytes,
        config.zstd_level,
    ) {
        Ok(message) => socket.send(message).await,
        Err(err) => {
            log_error!("encode outbound message failed: {}", err);
            socket
                .send(Message::Text(
                    error("encode_failed", "failed to encode outbound message")
                        .to_string()
                        .into(),
                ))
                .await
        }
    }
}

async fn asset_init(State(app): State<AppState>, Json(req): Json<AssetInitRequest>) -> Response {
    if !app.config.token_matches(req.token.as_deref()) {
        return json_error(StatusCode::UNAUTHORIZED, "unauthorized", "invalid token");
    }

    match app.assets.init(req).await {
        Ok(response) => (StatusCode::CREATED, Json(response)).into_response(),
        Err(err) => json_error(StatusCode::BAD_REQUEST, "bad_asset", err.to_string()),
    }
}

async fn asset_upload(
    State(app): State<AppState>,
    Path(asset_id): Path<String>,
    headers: axum::http::HeaderMap,
    body: Bytes,
) -> Response {
    let token = bearer_token(&headers);
    if !app.config.token_matches(token.as_deref()) {
        return json_error(StatusCode::UNAUTHORIZED, "unauthorized", "invalid token");
    }

    match app.assets.upload(&asset_id, body).await {
        Ok(meta) => Json(json!({
            "ok": true,
            "asset_id": meta.asset_id,
            "asset_uri": format!("asset://{}", meta.asset_id)
        }))
        .into_response(),
        Err(err) => json_error(StatusCode::BAD_REQUEST, "bad_asset", err.to_string()),
    }
}

async fn asset_get(State(app): State<AppState>, Path(asset_id): Path<String>) -> Response {
    match app.assets.load_uploaded(&asset_id).await {
        Ok((meta, bytes)) => {
            let content_type = HeaderValue::from_str(&meta.mime)
                .unwrap_or_else(|_| HeaderValue::from_static("application/octet-stream"));
            let mut response = Response::new(Body::from(bytes));
            response
                .headers_mut()
                .insert(header::CONTENT_TYPE, content_type);
            response
        }
        Err(_) => StatusCode::NOT_FOUND.into_response(),
    }
}

fn bearer_token(headers: &axum::http::HeaderMap) -> Option<String> {
    headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "))
        .map(str::to_owned)
}

fn json_error(status: StatusCode, code: &str, message: impl AsRef<str>) -> Response {
    (status, Json(error(code, message))).into_response()
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut signal) => {
                signal.recv().await;
            }
            Err(_) => std::future::pending::<()>().await,
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
}

fn env_or(name: &str, default: &str) -> String {
    std::env::var(name).unwrap_or_else(|_| default.to_owned())
}

fn parse_env<T>(name: &str, default: T) -> Result<T>
where
    T: std::str::FromStr,
    T::Err: std::error::Error + Send + Sync + 'static,
{
    match std::env::var(name) {
        Ok(value) => value.parse().with_context(|| format!("parse {name}")),
        Err(_) => Ok(default),
    }
}

fn parse_udp_bind(tcp_bind: SocketAddr) -> Result<Option<SocketAddr>> {
    let Some(value) = std::env::var("SYNCINPUT_UDP_BIND")
        .ok()
        .map(|value| value.trim().to_owned())
    else {
        return Ok(Some(tcp_bind));
    };

    if value.is_empty()
        || value.eq_ignore_ascii_case("off")
        || value.eq_ignore_ascii_case("false")
        || value.eq_ignore_ascii_case("disabled")
    {
        return Ok(None);
    }

    value.parse().map(Some).context("parse SYNCINPUT_UDP_BIND")
}

pub(crate) fn unix_ms_u64() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(u128::from(u64::MAX)) as u64)
        .unwrap_or(0)
}
