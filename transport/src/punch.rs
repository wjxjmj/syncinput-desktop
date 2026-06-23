use std::{sync::Arc, time::Duration};

use anyhow::{Result, bail};
use bytes::BytesMut;
use tokio::{net::UdpSocket, time::Instant};

pub async fn punch_udp(socket: Arc<UdpSocket>, listen: bool) -> Result<Option<BytesMut>> {
    let mut retry_interval = Duration::from_millis(20);
    const MAX_INTERVAL: Duration = Duration::from_millis(200);
    const MAX_TIME: Duration = Duration::from_secs(20);
    let mut packets_sent = 0_u32;
    let mut last_send = Instant::now();
    let started = Instant::now();
    let mut data = [0_u8; 1500];

    let _ = socket.send(&[]).await;
    packets_sent += 1;

    loop {
        tokio::select! {
            _ = tokio::time::sleep(retry_interval) => {
                if started.elapsed() > MAX_TIME {
                    bail!("UDP punch timed out after {packets_sent} packets");
                }
                if last_send.elapsed() >= retry_interval {
                    let _ = socket.send(&[]).await;
                    packets_sent += 1;
                    retry_interval = std::cmp::min(
                        Duration::from_millis((retry_interval.as_millis() as f64 * 1.5) as u64),
                        MAX_INTERVAL,
                    );
                    last_send = Instant::now();
                }
            }
            received = socket.recv(&mut data) => match received {
                Err(err) => bail!("UDP punch failed after {packets_sent} packets: {err}"),
                Ok(size) => {
                    if listen && size == 0 {
                        continue;
                    }
                    return Ok(if listen {
                        Some(BytesMut::from(&data[..size]))
                    } else {
                        None
                    });
                }
            }
        }
    }
}
