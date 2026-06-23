use std::{sync::Arc, time::Duration};

use anyhow::{Context, Result};
use bytes::{Bytes, BytesMut};
use kcp_sys::{
    endpoint::KcpEndpoint,
    packet_def::{KcpPacket, KcpPacketHeader},
    stream,
};
use tokio::{
    net::UdpSocket,
    sync::{mpsc, oneshot},
};

pub struct KcpLink {
    _endpoint: KcpEndpoint,
    stop_sender: Option<oneshot::Sender<()>>,
}

impl KcpLink {
    pub async fn accept(
        udp_socket: Arc<UdpSocket>,
        timeout: Duration,
        init_packet: Option<BytesMut>,
    ) -> Result<(Self, stream::KcpStream)> {
        let mut endpoint = KcpEndpoint::new();
        endpoint.run().await;

        let input = endpoint.input_sender();
        let output = endpoint
            .output_receiver()
            .context("failed to get KCP output receiver")?;
        let (stop_sender, stop_receiver) = oneshot::channel();

        if let Some(packet) = init_packet {
            if packet.len() >= std::mem::size_of::<KcpPacketHeader>() {
                input.send(packet.into()).await?;
            }
        }

        Self::spawn_udp_io(udp_socket, input, output, stop_receiver);
        let conn_id = tokio::time::timeout(timeout, endpoint.accept()).await??;
        let stream = stream::KcpStream::new(&endpoint, conn_id)
            .context("failed to create accepted KCP stream")?;

        Ok((
            Self {
                _endpoint: endpoint,
                stop_sender: Some(stop_sender),
            },
            stream,
        ))
    }

    pub async fn connect(
        udp_socket: Arc<UdpSocket>,
        timeout: Duration,
    ) -> Result<(Self, stream::KcpStream)> {
        let mut endpoint = KcpEndpoint::new();
        endpoint.run().await;

        let input = endpoint.input_sender();
        let output = endpoint
            .output_receiver()
            .context("failed to get KCP output receiver")?;
        let (stop_sender, stop_receiver) = oneshot::channel();

        Self::spawn_udp_io(udp_socket, input, output, stop_receiver);
        let conn_id = endpoint.connect(timeout, 0, 0, Bytes::new()).await?;
        let stream = stream::KcpStream::new(&endpoint, conn_id)
            .context("failed to create connected KCP stream")?;

        Ok((
            Self {
                _endpoint: endpoint,
                stop_sender: Some(stop_sender),
            },
            stream,
        ))
    }

    fn spawn_udp_io(
        udp_socket: Arc<UdpSocket>,
        input: mpsc::Sender<KcpPacket>,
        mut output: mpsc::Receiver<KcpPacket>,
        mut stop_receiver: oneshot::Receiver<()>,
    ) {
        tokio::spawn(async move {
            let mut buf = vec![0; 1500];
            loop {
                tokio::select! {
                    _ = &mut stop_receiver => break,
                    Some(packet) = output.recv() => {
                        if udp_socket.send(&packet.inner()).await.is_err() {
                            break;
                        }
                    }
                    received = udp_socket.recv_from(&mut buf) => {
                        let Ok((size, _)) = received else {
                            break;
                        };
                        if size < std::mem::size_of::<KcpPacketHeader>() {
                            continue;
                        }
                        let _ = input.send(BytesMut::from(&buf[..size]).into()).await;
                    }
                    else => break,
                }
            }
        });
    }
}

impl Drop for KcpLink {
    fn drop(&mut self) {
        if let Some(sender) = self.stop_sender.take() {
            let _ = sender.send(());
        }
    }
}
