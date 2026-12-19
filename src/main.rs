#![windows_subsystem = "windows"]

use fs2::FileExt;
use std::collections::HashMap;
use std::fmt::Write as _;
use std::net::{Ipv4Addr, SocketAddr, ToSocketAddrs, UdpSocket as StdUdpSocket};
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use arboard::Clipboard;
use axum::Router;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Json, Query, State};
use axum::http::{StatusCode, header};
use axum::response::{Html, IntoResponse};
use axum::routing::{get, post};
use qrcode::QrCode;
use qrcode::render::svg;
use serde::{Deserialize, Serialize};
use serde_json::json;
use syncinput_transport::control::{
    ControlMessage, DEFAULT_MAX_CONTROL_BYTES, NatProbeRequest, PeerPunch, TRANSPORT_VERSION,
    UdpPeerEndpoint, decode_control, encode_control,
};
use tao::dpi::LogicalSize;
use tao::event::Event;
use tao::event::WindowEvent;
use tao::event_loop::{ControlFlow, EventLoop};
use tao::platform::windows::WindowExtWindows;
use tao::window::WindowBuilder;
use tokio::sync::mpsc::{UnboundedSender, unbounded_channel};
use tokio::sync::{Mutex, RwLock, watch};
use tower::ServiceExt;
use tray_icon::menu::{ContextMenu, Menu, MenuEvent, MenuId, MenuItem};
use tray_icon::{Icon as TrayIcon, MouseButton, TrayIconBuilder, TrayIconEvent};

#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
struct Config {
    theme: String,
    font_size: u32,
    font_family: String,
    auto_copy: bool,
    copy_delay: u32,
    width: u32,
    height: u32,
    auto_start: bool,
    close_to_tray: bool,
    accent: String,
    flash_duration: i32,
    remote_enabled: bool,
    remote_server: String,
    remote_token: String,
    sync_id: String,
    sync_password: String,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            theme: "light".into(),
            font_size: 18,
            font_family: "SimSun".into(),
            auto_copy: true,
            copy_delay: 2,
            width: 400,
            height: 520,
            auto_start: true,
            close_to_tray: true,
            accent: "#FA7F51".into(),
            flash_duration: 5,
            remote_enabled: false,
            remote_server: String::new(),
            remote_token: String::new(),
            sync_id: generate_sync_id(),
            sync_password: generate_sync_password(),
        }
    }
}

impl Config {
    fn normalize(&mut self) -> bool {
        let mut changed = false;
        let sync_id = self.sync_id.trim().to_string();
        if is_valid_sync_id(&sync_id) {
            if sync_id != self.sync_id {
                self.sync_id = sync_id;
                changed = true;
            }
        } else {
            self.sync_id = generate_sync_id();
            changed = true;
        }

        let sync_password = self.sync_password.trim().to_string();
        if sync_password.is_empty() {
            self.sync_password = generate_sync_password();
            changed = true;
        } else if sync_password != self.sync_password {
            self.sync_password = sync_password;
            changed = true;
        }

        let remote_server = self.remote_server.trim().to_string();
        if remote_server != self.remote_server {
            self.remote_server = remote_server;
            changed = true;
        }

        let remote_token = self.remote_token.trim().to_string();
        if remote_token != self.remote_token {
            self.remote_token = remote_token;
            changed = true;
        }

        changed
    }
}

fn config_path() -> PathBuf {
    let base = std::env::var("APPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("."));
    let dir = base.join("syncinput");
    let _ = std::fs::create_dir_all(&dir);
    dir.join("config.json")
}

fn load_config() -> Config {
    let path = config_path();
    if let Ok(data) = std::fs::read_to_string(&path) {
        if let Ok(mut cfg) = serde_json::from_str::<Config>(&data) {
            if cfg.normalize() {
                save_config(&cfg);
            }
            return cfg;
        }
    }
    let mut cfg = Config::default();
    cfg.normalize();
    save_config(&cfg);
    cfg
}

fn save_config(cfg: &Config) {
    if let Ok(data) = serde_json::to_string_pretty(cfg) {
        let _ = std::fs::write(config_path(), data);
    }
}

fn generate_sync_id() -> String {
    let seed = credential_seed();
    let value = (seed % 900_000_000) + 100_000_000;
    format!("{value:09}")
}

fn generate_sync_password() -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    let mut seed = credential_seed();
    let mut out = String::with_capacity(8);
    for _ in 0..8 {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        let idx = (seed as usize) % ALPHABET.len();
        out.push(ALPHABET[idx] as char);
    }
    out
}

fn credential_seed() -> u64 {
    let time = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_nanos() as u64)
        .unwrap_or(0);
    time ^ ((std::process::id() as u64) << 32)
}

fn unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

fn is_valid_sync_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn percent_encode(value: &str) -> String {
    let mut encoded = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            encoded.push(byte as char);
        } else {
            let _ = write!(&mut encoded, "%{byte:02X}");
        }
    }
    encoded
}

fn remote_qr_url(cfg: &Config, remote_server: &str) -> String {
    let mut url = format!(
        "syncinput://connect?server={}&id={}&password={}",
        percent_encode(remote_server),
        percent_encode(&cfg.sync_id),
        percent_encode(&cfg.sync_password)
    );
    if !cfg.remote_token.trim().is_empty() {
        url.push_str("&token=");
        url.push_str(&percent_encode(cfg.remote_token.trim()));
    }
    url
}

const START_IN_TRAY: &str = "--tray";

fn startup_lnk_path() -> PathBuf {
    let base = std::env::var("APPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("."));
    base.join(r"Microsoft\Windows\Start Menu\Programs\Startup\SyncInput.lnk")
}

fn set_auto_start(enable: bool) {
    let path = startup_lnk_path();
    if enable {
        if let Ok(exe) = std::env::current_exe() {
            if let Ok(mut lnk) = mslnk::ShellLink::new(exe) {
                lnk.set_arguments(Some(START_IN_TRAY.into()));
                let _ = lnk.create_lnk(&path);
            }
        }
    } else {
        let _ = std::fs::remove_file(&path);
    }
}

struct Client {
    id: u64,
    tx: UnboundedSender<String>,
}

struct AppState {
    shutdown: watch::Receiver<()>,
    content: RwLock<String>,
    clients: RwLock<Vec<Client>>,
    next_id: AtomicU64,
}

impl AppState {
    async fn broadcast_all(&self, msg: String) {
        let clients = self.clients.read().await;
        for c in clients.iter() {
            let _ = c.tx.send(msg.clone());
        }
    }

    async fn notify_clients_count(&self) {
        let count = self.clients.read().await.len();
        let msg = json!({"type": "clients", "count": count}).to_string();
        self.broadcast_all(msg).await;
    }

    async fn add_client(&self, tx: UnboundedSender<String>) -> u64 {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        self.clients.write().await.push(Client { id, tx });
        self.notify_clients_count().await;
        id
    }

    async fn remove_client(&self, id: u64) {
        self.clients.write().await.retain(|c| c.id != id);
        self.notify_clients_count().await;
    }
}

static UDP_TRANSPORT_MANAGER: OnceLock<Arc<UdpTransportManager>> = OnceLock::new();

fn udp_transport_manager() -> Arc<UdpTransportManager> {
    UDP_TRANSPORT_MANAGER
        .get_or_init(|| Arc::new(UdpTransportManager::default()))
        .clone()
}

async fn moon_handler() -> impl IntoResponse {
    let bytes =
        include_bytes!("../iconfinder-weather-weather-forecast-moon-night-sky-3859141_121229.png");
    ([(header::CONTENT_TYPE, "image/png")], bytes.as_slice())
}

async fn sun_handler() -> impl IntoResponse {
    let bytes =
        include_bytes!("../iconfinder-weather-weather-forecast-hot-sun-day-3859136_121222.png");
    ([(header::CONTENT_TYPE, "image/png")], bytes.as_slice())
}

async fn qr_handler(
    State(lan_port): State<Option<u16>>,
    Query(params): Query<HashMap<String, String>>,
) -> impl IntoResponse {
    let url = if let Some(data) = params
        .get("data")
        .map(|value| value.trim())
        .filter(|value| !value.is_empty())
    {
        data.to_owned()
    } else if let Some(port) = lan_port {
        format!("http://{}:{port}", local_ip())
    } else {
        let cfg = load_config();
        remote_qr_url(&cfg, cfg.remote_server.trim())
    };
    if url.len() > 2048 {
        return (StatusCode::BAD_REQUEST, "QR data is too long").into_response();
    }
    match QrCode::new(url.as_bytes()) {
        Ok(code) => {
            let svg = code.render::<svg::Color>().build();
            ([(header::CONTENT_TYPE, "image/svg+xml")], svg).into_response()
        }
        Err(_) => (StatusCode::BAD_REQUEST, "Invalid QR data").into_response(),
    }
}

async fn index(State(lan_port): State<Option<u16>>) -> impl IntoResponse {
    let mut config = load_config();
    let address = if let Some(port) = lan_port {
        // Browsers joining the LAN must not receive the desktop's remote credentials.
        config.remote_enabled = false;
        config.remote_server.clear();
        config.remote_token.clear();
        config.sync_id.clear();
        config.sync_password.clear();
        format!("{}:{port}", local_ip())
    } else {
        String::new()
    };
    let html = include_str!("../templates/index.html")
        .replace("__SYNCINPUT_IP__", &address)
        .replace("__SYNCINPUT_VERSION__", env!("CARGO_PKG_VERSION"))
        .replace(
            "__SYNCINPUT_CONFIG__",
            &serde_json::to_string(&config).unwrap(),
        );
    Html(html)
}

#[derive(Debug, Deserialize)]
struct UdpProbeRequest {
    server: String,
    udp_port: u16,
    room_id: String,
    device_id: String,
    client_id: u64,
    transport_token: String,
    #[serde(default)]
    access_token: Option<String>,
}

#[derive(Debug, Serialize)]
struct UdpProbeResponse {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    observed_addr: Option<String>,
    #[serde(default)]
    peers: Vec<UdpPeerEndpoint>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Debug, Deserialize)]
struct UdpPeerRequest {
    peer: UdpPeerEndpoint,
}

#[derive(Debug, Serialize)]
struct UdpPeerResponse {
    ok: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sent: Option<usize>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Default)]
struct UdpTransportManager {
    session: Mutex<Option<Arc<UdpTransportSession>>>,
    generation: AtomicU64,
}

struct UdpTransportSession {
    generation: u64,
    socket: Arc<tokio::net::UdpSocket>,
    room_id: String,
    device_id: String,
    client_id: u64,
}

async fn udp_probe_handler(Json(req): Json<UdpProbeRequest>) -> impl IntoResponse {
    match udp_transport_manager().probe(req).await {
        Ok(response) => (StatusCode::OK, Json(response)),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(UdpProbeResponse {
                ok: false,
                observed_addr: None,
                peers: Vec::new(),
                error: Some(err),
            }),
        ),
    }
}

async fn udp_peer_handler(Json(req): Json<UdpPeerRequest>) -> impl IntoResponse {
    match udp_transport_manager().punch_peer(req.peer).await {
        Ok(sent) => (
            StatusCode::OK,
            Json(UdpPeerResponse {
                ok: true,
                sent: Some(sent),
                error: None,
            }),
        ),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(UdpPeerResponse {
                ok: false,
                sent: None,
                error: Some(err),
            }),
        ),
    }
}

impl UdpTransportManager {
    async fn probe(self: Arc<Self>, req: UdpProbeRequest) -> Result<UdpProbeResponse, String> {
        let target = resolve_udp_target(&req.server, req.udp_port)?;
        let bind_addr = if target.is_ipv6() {
            "[::]:0"
        } else {
            "0.0.0.0:0"
        };
        let socket = Arc::new(
            tokio::net::UdpSocket::bind(bind_addr)
                .await
                .map_err(|err| err.to_string())?,
        );

        let room_id = req.room_id;
        let device_id = req.device_id;
        let client_id = req.client_id;
        let message = ControlMessage::NatProbe(NatProbeRequest {
            v: TRANSPORT_VERSION,
            room_id: room_id.clone(),
            device_id: device_id.clone(),
            client_id,
            transport_token: req.transport_token,
            access_token: req
                .access_token
                .map(|token| token.trim().to_owned())
                .filter(|token| !token.is_empty()),
        });
        let frame = encode_control(&message)?;
        socket
            .send_to(&frame, target)
            .await
            .map_err(|err| err.to_string())?;

        let mut buf = vec![0_u8; DEFAULT_MAX_CONTROL_BYTES];
        let (size, _source) =
            tokio::time::timeout(Duration::from_secs(4), socket.recv_from(&mut buf))
                .await
                .map_err(|_| "UDP probe timed out".to_owned())?
                .map_err(|err| err.to_string())?;

        match decode_control(&buf[..size], DEFAULT_MAX_CONTROL_BYTES)? {
            ControlMessage::NatProbeOk(ok) => {
                let generation = self.generation.fetch_add(1, Ordering::Relaxed) + 1;
                let session = Arc::new(UdpTransportSession {
                    generation,
                    socket,
                    room_id,
                    device_id,
                    client_id,
                });
                self.install_session(session).await;
                Ok(UdpProbeResponse {
                    ok: true,
                    observed_addr: Some(ok.observed_addr),
                    peers: ok.peers,
                    error: None,
                })
            }
            ControlMessage::NatProbeError(err) => Err(format!("{}: {}", err.code, err.message)),
            other => Err(format!("unexpected UDP probe response: {other:?}")),
        }
    }

    async fn punch_peer(&self, peer: UdpPeerEndpoint) -> Result<usize, String> {
        let target = peer
            .public_addr
            .parse::<SocketAddr>()
            .map_err(|err| format!("bad peer UDP address: {err}"))?;
        let session = self
            .session
            .lock()
            .await
            .clone()
            .ok_or_else(|| "UDP probe session is not ready".to_owned())?;
        let nonce = format!("{}-{}", session.client_id, unix_ms());
        let message = ControlMessage::PeerPunch(PeerPunch {
            v: TRANSPORT_VERSION,
            room_id: session.room_id.clone(),
            device_id: session.device_id.clone(),
            client_id: session.client_id,
            nonce,
        });
        let frame = encode_control(&message)?;
        let mut sent = 0;
        for _ in 0..8 {
            session
                .socket
                .send_to(&frame, target)
                .await
                .map_err(|err| err.to_string())?;
            sent += 1;
            tokio::time::sleep(Duration::from_millis(35)).await;
        }
        Ok(sent)
    }

    async fn install_session(self: &Arc<Self>, session: Arc<UdpTransportSession>) {
        *self.session.lock().await = Some(session.clone());
        Self::spawn_listener(self.clone(), session);
    }

    fn spawn_listener(manager: Arc<Self>, session: Arc<UdpTransportSession>) {
        tokio::spawn(async move {
            let mut buf = vec![0_u8; DEFAULT_MAX_CONTROL_BYTES];
            loop {
                if manager.generation.load(Ordering::Relaxed) != session.generation {
                    break;
                }
                let received = tokio::time::timeout(
                    Duration::from_secs(30),
                    session.socket.recv_from(&mut buf),
                )
                .await;
                let Ok(Ok((size, source))) = received else {
                    continue;
                };
                let Ok(message) = decode_control(&buf[..size], DEFAULT_MAX_CONTROL_BYTES) else {
                    continue;
                };
                match message {
                    ControlMessage::PeerPunch(punch) => {
                        if punch.room_id != session.room_id {
                            continue;
                        }
                        let reply = ControlMessage::PeerPunchOk(PeerPunch {
                            v: TRANSPORT_VERSION,
                            room_id: session.room_id.clone(),
                            device_id: session.device_id.clone(),
                            client_id: session.client_id,
                            nonce: punch.nonce,
                        });
                        if let Ok(frame) = encode_control(&reply) {
                            let _ = session.socket.send_to(&frame, source).await;
                        }
                    }
                    ControlMessage::PeerPunchOk(punch) => {
                        if punch.room_id == session.room_id {
                            eprintln!(
                                "UDP peer punch ok from {} nonce={}",
                                punch.device_id, punch.nonce
                            );
                        }
                    }
                    _ => {}
                }
            }
        });
    }
}

fn resolve_udp_target(server: &str, udp_port: u16) -> Result<SocketAddr, String> {
    if udp_port == 0 {
        return Err("UDP port is missing".to_owned());
    }
    let mut value = server.trim();
    if value.is_empty() {
        return Err("remote server is empty".to_owned());
    }
    if let Some((_, rest)) = value.split_once("://") {
        value = rest;
    }
    value = value.split(['/', '?', '#']).next().unwrap_or(value).trim();
    if let Some((_, host)) = value.rsplit_once('@') {
        value = host;
    }

    let host = if let Some(rest) = value.strip_prefix('[') {
        rest.split_once(']')
            .map(|(host, _)| host)
            .ok_or_else(|| "bad IPv6 host".to_owned())?
            .to_owned()
    } else if let Some((host, _port)) = value.rsplit_once(':') {
        if host.contains(':') {
            value.to_owned()
        } else {
            host.to_owned()
        }
    } else {
        value.to_owned()
    };

    (host.as_str(), udp_port)
        .to_socket_addrs()
        .map_err(|err| err.to_string())?
        .next()
        .ok_or_else(|| "remote UDP host did not resolve".to_owned())
}

async fn ws_handler(ws: WebSocketUpgrade, State(state): State<Arc<AppState>>) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_socket(socket, state))
}

async fn handle_socket(mut socket: WebSocket, state: Arc<AppState>) {
    let mut shutdown = state.shutdown.clone();
    let content = state.content.read().await.clone();
    let init = json!({"type": "content", "data": content}).to_string();
    let _ = socket.send(Message::Text(init.into())).await;

    let (tx, mut rx) = unbounded_channel::<String>();
    let my_id = state.add_client(tx).await;

    loop {
        tokio::select! {
            _ = shutdown.changed() => break,
            msg = socket.recv() => {
                match msg {
                    Some(Ok(Message::Text(text))) => {
                        if let Ok(parsed) = serde_json::from_str::<serde_json::Value>(&text) {
                            let msg_type = parsed["type"].as_str().unwrap_or("content");
                            if msg_type == "mode" {
                                // broadcast mode change to all OTHER clients
                                let clients = state.clients.read().await;
                                for c in clients.iter().filter(|c| c.id != my_id) {
                                    let _ = c.tx.send(text.to_string());
                                }
                            } else if let Some(data) = parsed["data"].as_str() {
                                *state.content.write().await = data.to_string();
                                let msg = json!({"type": msg_type, "data": data}).to_string();
                                let clients = state.clients.read().await;
                                for c in clients.iter().filter(|c| c.id != my_id) {
                                    let _ = c.tx.send(msg.clone());
                                }
                            }
                        }
                    }
                    Some(Ok(_)) => {}
                    _ => break,
                }
            }
            msg = rx.recv() => {
                match msg {
                    Some(text) => {
                        if socket.send(Message::Text(text.into())).await.is_err() {
                            break;
                        }
                    }
                    None => break,
                }
            }
        }
    }

    state.remove_client(my_id).await;
}

fn page_routes(lan_port: Option<u16>) -> Router {
    Router::new()
        .route("/", get(index))
        .route("/qr", get(qr_handler))
        .route("/moon.png", get(moon_handler))
        .route("/sun.png", get(sun_handler))
        .with_state(lan_port)
}

struct LanServer {
    port: u16,
    _shutdown: watch::Sender<()>,
}

async fn start_server() -> std::io::Result<LanServer> {
    // Windows can reserve whole port ranges. Prefer stable URLs before asking
    // the OS for a free port, and keep the successful listener open throughout.
    let addresses = [5200, 15200, 0].map(|port| SocketAddr::from((Ipv4Addr::UNSPECIFIED, port)));
    let listener = tokio::net::TcpListener::bind(&addresses[..]).await?;
    let port = listener.local_addr()?.port();
    let (stop, mut shutdown) = watch::channel(());
    let ws_state = Arc::new(AppState {
        shutdown: shutdown.clone(),
        content: RwLock::new(String::new()),
        clients: RwLock::new(Vec::new()),
        next_id: AtomicU64::new(0),
    });

    let app = page_routes(Some(port)).merge(
        Router::new()
            .route("/ws", get(ws_handler))
            .with_state(ws_state),
    );

    tokio::spawn(async move {
        axum::serve(listener, app)
            .with_graceful_shutdown(async move {
                let _ = shutdown.changed().await;
            })
            .await
            .unwrap();
    });
    Ok(LanServer {
        port,
        _shutdown: stop,
    })
}

async fn set_lan(
    State(server): State<Arc<Mutex<Option<LanServer>>>>,
    Json(enabled): Json<bool>,
) -> impl IntoResponse {
    let mut server = server.lock().await;
    if !enabled {
        *server = None;
        return Json(json!(null)).into_response();
    }
    let lan = match server.as_ref() {
        Some(lan) => lan,
        None => match start_server().await {
            Ok(lan) => server.insert(lan),
            Err(err) => return (StatusCode::SERVICE_UNAVAILABLE, err.to_string()).into_response(),
        },
    };
    Json(json!({"port": lan.port, "address": format!("{}:{}", local_ip(), lan.port)}))
        .into_response()
}

// WebView requests are dispatched in memory. Only an explicit LAN request
// from the desktop can create a TCP listener.
fn desktop_routes() -> Router {
    page_routes(None)
        .merge(
            Router::new()
                .route("/lan", post(set_lan))
                .with_state(Arc::new(Mutex::new(None))),
        )
        .route("/transport/udp-probe", post(udp_probe_handler))
        .route("/transport/udp-peer", post(udp_peer_handler))
}

fn local_ip() -> String {
    StdUdpSocket::bind("0.0.0.0:0")
        .and_then(|s| {
            s.connect("8.8.8.8:80")?;
            s.local_addr().map(|a| a.ip().to_string())
        })
        .unwrap_or_else(|_| "0.0.0.0".into())
}

fn main() {
    let start_in_tray = std::env::args_os().skip(1).any(|arg| arg == START_IN_TRAY);
    // single-instance guard
    let lock_dir = std::env::var("APPDATA")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|_| std::path::PathBuf::from("."))
        .join("syncinput");
    let _ = std::fs::create_dir_all(&lock_dir);
    let lock_file = std::fs::File::create(lock_dir.join(".lock"))
        .and_then(|f| f.try_lock_exclusive().map(|()| f));
    if lock_file.is_err() {
        std::process::exit(0);
    }

    let runtime = tokio::runtime::Runtime::new().unwrap();
    let desktop = desktop_routes();
    let cfg = load_config();

    let (icon_rgba, icon_w, icon_h) = {
        let bytes = include_bytes!("../arrow_arrows_direction_rotate_sync_icon_193421.png");
        let img = image::load_from_memory(bytes)
            .expect("failed to load icon")
            .to_rgba8();
        let (w, h) = img.dimensions();
        (img.into_raw(), w, h)
    };

    let window_icon = tao::window::Icon::from_rgba(icon_rgba.clone(), icon_w, icon_h).ok();
    let tray_icon = TrayIcon::from_rgba(icon_rgba.clone(), icon_w, icon_h).unwrap();

    let normal_rgba = Arc::new(icon_rgba);

    let tray = Arc::new(
        TrayIconBuilder::new()
            .with_tooltip("SyncInput")
            .with_icon(tray_icon)
            .build()
            .unwrap(),
    );

    let tray_evt_rx = TrayIconEvent::receiver();
    let muda_menu_rx = MenuEvent::receiver();

    let flash_active = Arc::new(AtomicBool::new(false));
    let flash_deadline = Arc::new(std::sync::Mutex::new(None::<Instant>));
    let last_copied = Arc::new(std::sync::Mutex::new(String::new()));

    let close_to_tray = Arc::new(AtomicBool::new(cfg.close_to_tray));
    let ctt = close_to_tray.clone();

    let event_loop = EventLoop::new();
    let window = Arc::new(
        WindowBuilder::new()
            .with_visible(!start_in_tray)
            .with_focused(!start_in_tray)
            .with_decorations(false)
            .with_always_on_top(true)
            .with_window_icon(window_icon)
            .with_min_inner_size(LogicalSize::new(140.0, 128.0))
            .with_inner_size(LogicalSize::new(cfg.width as f64, cfg.height as f64))
            .build(&event_loop)
            .unwrap(),
    );

    let pinned = Arc::new(AtomicBool::new(true));
    let p = pinned.clone();
    let w = window.clone();
    let fa = flash_active.clone();
    let fd2 = flash_deadline.clone();
    let lc = last_copied.clone();
    let _webview = wry::WebViewBuilder::new()
        .with_focused(!start_in_tray)
        .with_asynchronous_custom_protocol("app".into(), move |_, request, responder| {
            let router = desktop.clone();
            runtime.spawn(async move {
                let response = router
                    .oneshot(request.map(axum::body::Body::from))
                    .await
                    .unwrap();
                let (parts, body) = response.into_parts();
                let bytes = axum::body::to_bytes(body, usize::MAX).await.unwrap();
                responder.respond(axum::http::Response::from_parts(parts, bytes.to_vec()));
            });
        })
        .with_url("app://localhost/")
        .with_devtools(true)
        .with_ipc_handler(move |req| match req.body().as_str() {
            "pin" => {
                let was = p.fetch_xor(true, Ordering::Relaxed);
                w.set_always_on_top(!was);
            }
            "min" => w.set_minimized(true),
            "max" => {
                let m = w.is_maximized();
                w.set_maximized(!m);
            }
            "close" => {
                if ctt.load(Ordering::Relaxed) {
                    w.set_visible(false);
                } else {
                    std::process::exit(0);
                }
            }
            s if s.starts_with("open:") => {
                let url = s.strip_prefix("open:").unwrap_or("");
                let _ = std::process::Command::new("cmd")
                    .args(["/c", "start", "", url])
                    .creation_flags(0x08000000)
                    .spawn();
            }
            s if s.starts_with("copy:") => {
                let text = s.strip_prefix("copy:").unwrap_or("");
                if let Ok(mut cb) = Clipboard::new() {
                    let _ = cb.set_text(text);
                }
                *lc.lock().unwrap() = text.to_string();
                let cfg = load_config();
                if !w.is_visible() && cfg.flash_duration != 0 {
                    *flash_deadline.lock().unwrap() = if cfg.flash_duration > 0 {
                        Some(Instant::now() + Duration::from_secs(cfg.flash_duration as u64))
                    } else {
                        None
                    };
                    fa.store(true, Ordering::Relaxed);
                }
            }
            s if s.starts_with("resize,") => {
                if let Some(dims) = s.strip_prefix("resize,") {
                    if let Some((ww, hh)) = dims.split_once('x') {
                        if let (Ok(ww), Ok(hh)) = (ww.parse::<u32>(), hh.parse::<u32>()) {
                            let _ = w.set_inner_size(LogicalSize::new(ww as f64, hh as f64));
                        }
                    }
                }
            }
            s if s.starts_with("cfg:") => {
                if let Some(kv) = s.strip_prefix("cfg:") {
                    if let Some((k, v)) = kv.split_once(':') {
                        let mut cfg = load_config();
                        match k {
                            "theme" => cfg.theme = v.to_string(),
                            "fontSize" => {
                                if let Ok(n) = v.parse::<u32>() {
                                    cfg.font_size = n;
                                }
                            }
                            "fontFamily" => cfg.font_family = v.to_string(),
                            "autoCopy" => cfg.auto_copy = v == "true",
                            "copyDelay" => {
                                if let Ok(n) = v.parse::<u32>() {
                                    cfg.copy_delay = n;
                                }
                            }
                            "autoStart" => {
                                cfg.auto_start = v == "true";
                                set_auto_start(cfg.auto_start);
                            }
                            "closeToTray" => {
                                cfg.close_to_tray = v == "true";
                                ctt.store(cfg.close_to_tray, Ordering::Relaxed);
                            }
                            "accent" => cfg.accent = v.to_string(),
                            "flashDuration" => {
                                if let Ok(n) = v.parse::<i32>() {
                                    cfg.flash_duration = n;
                                }
                            }
                            "remoteEnabled" => cfg.remote_enabled = v == "true",
                            "remoteServer" => cfg.remote_server = v.trim().to_string(),
                            "remoteToken" => cfg.remote_token = v.trim().to_string(),
                            "syncId" => {
                                let candidate = v.trim();
                                if is_valid_sync_id(candidate) {
                                    cfg.sync_id = candidate.to_string();
                                }
                            }
                            "syncPassword" => {
                                let candidate = v.trim();
                                if !candidate.is_empty() {
                                    cfg.sync_password = candidate.to_string();
                                }
                            }
                            _ => {}
                        }
                        cfg.normalize();
                        save_config(&cfg);
                    }
                }
            }
            _ => {}
        })
        .build(window.as_ref())
        .unwrap();

    let last_resize_save = std::cell::RefCell::new(Instant::now());
    let last_flash = std::cell::RefCell::new(Instant::now());
    let last_clip_check = std::cell::RefCell::new(Instant::now());
    let w2 = window.clone();
    let tr = tray.clone();
    let nr = normal_rgba.clone();
    let lc = last_copied.clone();
    let fa2 = flash_active.clone();
    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::WaitUntil(Instant::now() + Duration::from_millis(50));

        // flash tray icon by showing/hiding (like WeChat)
        if fa2.load(Ordering::Relaxed) {
            let now = Instant::now();

            // check deadline
            if let Some(deadline) = *fd2.lock().unwrap() {
                if now >= deadline {
                    fa2.store(false, Ordering::Relaxed);
                    let _ = tr.set_icon(Some(
                        TrayIcon::from_rgba((*nr).clone(), icon_w, icon_h).unwrap(),
                    ));
                }
            }

            // check clipboard: stop flash if content changed (user copied something else)
            if fa2.load(Ordering::Relaxed)
                && now.duration_since(*last_clip_check.borrow()) > Duration::from_millis(800)
            {
                *last_clip_check.borrow_mut() = now;
                if let Ok(mut cb) = Clipboard::new() {
                    if let Ok(current) = cb.get_text() {
                        if current != *lc.lock().unwrap() {
                            flash_active.store(false, Ordering::Relaxed);
                            let _ = tr.set_icon(Some(
                                TrayIcon::from_rgba((*nr).clone(), icon_w, icon_h).unwrap(),
                            ));
                        }
                    }
                }
            }

            if now.duration_since(*last_flash.borrow()) > Duration::from_millis(400) {
                *last_flash.borrow_mut() = now;
                static mut SHOW: bool = false;
                if unsafe { SHOW } {
                    let _ = tr.set_icon(Some(
                        TrayIcon::from_rgba((*nr).clone(), icon_w, icon_h).unwrap(),
                    ));
                } else {
                    let _ = tr.set_icon(None);
                }
                unsafe {
                    SHOW = !SHOW;
                }
            }
        }

        // tray clicks
        if let Ok(evt) = tray_evt_rx.try_recv() {
            match evt {
                TrayIconEvent::Click {
                    button: MouseButton::Left,
                    ..
                } => {
                    w2.set_visible(true);
                    w2.set_focus();
                    flash_active.store(false, Ordering::Relaxed);
                    let _ = tr.set_icon(Some(
                        TrayIcon::from_rgba((*nr).clone(), icon_w, icon_h).unwrap(),
                    ));
                }
                TrayIconEvent::Click {
                    button: MouseButton::Right,
                    ..
                } => {
                    let menu = Menu::new();
                    let _ = menu.append_items(&[
                        &MenuItem::with_id(MenuId::new("restore"), "显示窗口", true, None),
                        &MenuItem::with_id(MenuId::new("quit"), "退出", true, None),
                    ]);
                    unsafe {
                        let _ = menu.show_context_menu_for_hwnd(w2.hwnd(), None);
                    }
                }
                _ => {}
            }
        }

        // handle muda menu events from the right-click popup
        if let Ok(ev) = muda_menu_rx.try_recv() {
            match ev.id.0.as_str() {
                "restore" => {
                    w2.set_visible(true);
                    w2.set_focus();
                    flash_active.store(false, Ordering::Relaxed);
                    let _ = tr.set_icon(Some(
                        TrayIcon::from_rgba((*nr).clone(), icon_w, icon_h).unwrap(),
                    ));
                }
                "quit" => std::process::exit(0),
                _ => {}
            }
        }

        match event {
            Event::WindowEvent {
                event: WindowEvent::CloseRequested,
                ..
            } => {
                if close_to_tray.load(Ordering::Relaxed) {
                    w2.set_visible(false);
                } else {
                    *control_flow = ControlFlow::Exit;
                }
            }
            Event::WindowEvent {
                event: WindowEvent::Focused(true),
                ..
            } => {
                // stop flashing when window is focused
                flash_active.store(false, Ordering::Relaxed);
                let _ = tr.set_icon(Some(
                    TrayIcon::from_rgba((*nr).clone(), icon_w, icon_h).unwrap(),
                ));
            }
            Event::WindowEvent {
                event: WindowEvent::Resized(size),
                ..
            } => {
                let now = Instant::now();
                if now.duration_since(*last_resize_save.borrow()) > Duration::from_millis(500) {
                    *last_resize_save.borrow_mut() = now;
                    let mut cfg = load_config();
                    cfg.width = size.width as u32;
                    cfg.height = size.height as u32;
                    save_config(&cfg);
                }
            }
            _ => {}
        }
    });
}
