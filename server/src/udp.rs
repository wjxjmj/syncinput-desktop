use std::net::SocketAddr;
use std::sync::Arc;

use anyhow::{Context, Result, anyhow};
use syncinput_transport::control::{
    ControlMessage, DEFAULT_MAX_CONTROL_BYTES, NatProbeError, NatProbeOk, NatProbeRequest,
    TRANSPORT_VERSION, decode_control, encode_control,
};
use tokio::net::UdpSocket;
use tracing::{debug, info, warn};

use crate::rooms::Rooms;
use crate::{Config, unix_ms_u64};

pub async fn run_udp_probe_server(
    bind: SocketAddr,
    rooms: Arc<Rooms>,
    config: Arc<Config>,
) -> Result<()> {
    let socket = UdpSocket::bind(bind)
        .await
        .with_context(|| format!("bind UDP {bind}"))?;
    info!("syncinput-server UDP transport probe listening on {}", bind);

    let mut buf = vec![0_u8; DEFAULT_MAX_CONTROL_BYTES];
    loop {
        let (size, source_addr) = socket.recv_from(&mut buf).await?;
        let response = match decode_control(&buf[..size], DEFAULT_MAX_CONTROL_BYTES) {
            Ok(ControlMessage::NatProbe(request)) => {
                handle_nat_probe(request, source_addr, &rooms, &config).await
            }
            Ok(message) => {
                debug!("ignoring unsupported UDP control message from {source_addr}: {message:?}");
                continue;
            }
            Err(err) => Err(anyhow!(err)),
        };

        let message = match response {
            Ok(message) => message,
            Err(err) => ControlMessage::NatProbeError(NatProbeError {
                v: TRANSPORT_VERSION,
                code: "bad_probe".to_owned(),
                message: err.to_string(),
                server_ts: unix_ms_u64(),
            }),
        };

        match encode_control(&message) {
            Ok(data) => {
                if let Err(err) = socket.send_to(&data, source_addr).await {
                    warn!("send UDP probe response to {source_addr} failed: {err}");
                }
            }
            Err(err) => warn!("encode UDP probe response failed: {err}"),
        }
    }
}

async fn handle_nat_probe(
    request: NatProbeRequest,
    source_addr: SocketAddr,
    rooms: &Rooms,
    config: &Config,
) -> Result<ControlMessage> {
    if !config.token_matches(request.access_token.as_deref()) {
        return Err(anyhow!("invalid access token"));
    }

    let now = unix_ms_u64();
    let peers = rooms
        .register_udp_endpoint(
            &request.room_id,
            &request.device_id,
            request.client_id,
            &request.transport_token,
            source_addr.to_string(),
            now,
        )
        .await?;

    Ok(ControlMessage::NatProbeOk(NatProbeOk {
        v: TRANSPORT_VERSION,
        server_id: rooms.server_id().to_owned(),
        room_id: request.room_id,
        device_id: request.device_id,
        client_id: request.client_id,
        observed_addr: source_addr.to_string(),
        peers,
        server_ts: now,
    }))
}
