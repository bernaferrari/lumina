use std::net::SocketAddr;
use std::time::Duration;

use std::sync::Arc;

use clap::Parser;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;
use tokio_tungstenite::accept_async;
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

#[derive(Parser, Debug)]
#[command(name = "lumina-vnc-gateway", about = "Bridge browser WebSockets to VNC TCP servers")]
struct Args {
    #[arg(long, default_value = "0.0.0.0:8091")]
    bind: SocketAddr,
}

#[derive(Debug, Deserialize)]
struct VncConnectRequest {
    host: String,
    port: u16,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    let listener = TcpListener::bind(args.bind).await?;
    info!("VNC gateway listening on ws://{}", args.bind);

    loop {
        let (stream, peer) = listener.accept().await?;
        tokio::spawn(async move {
            if let Err(error) = handle_client(stream, peer).await {
                warn!("VNC client {peer} ended: {error}");
            }
        });
    }
}

async fn handle_client(stream: TcpStream, peer: SocketAddr) -> anyhow::Result<()> {
    let ws = accept_async(stream).await?;
    let (sink, mut source) = ws.split();
    let sink = Arc::new(Mutex::new(sink));

    let first = source
        .next()
        .await
        .ok_or_else(|| anyhow::anyhow!("client closed before connect"))??;
    let request: VncConnectRequest = match first {
        Message::Text(text) => serde_json::from_str(&text)?,
        Message::Binary(bytes) => serde_json::from_slice(&bytes)?,
        _ => anyhow::bail!("expected JSON connect request"),
    };

    let target = format!("{}:{}", request.host, request.port);
    let mut vnc = tokio::time::timeout(Duration::from_secs(15), TcpStream::connect(&target))
        .await
        .map_err(|_| anyhow::anyhow!("VNC connect timed out"))??;

    sink.lock()
        .await
        .send(Message::Text(
            serde_json::json!({ "type": "vnc_ready", "target": target })
                .to_string()
                .into(),
        ))
        .await?;

    info!("proxying {peer} -> {target}");

    let (mut vnc_read, mut vnc_write) = vnc.split();

    let browser_to_vnc = async {
        while let Some(message) = source.next().await {
            match message? {
                Message::Binary(data) => vnc_write.write_all(data.as_ref()).await?,
                Message::Text(text) => vnc_write.write_all(text.as_bytes()).await?,
                Message::Close(_) => break,
                Message::Ping(data) => {
                    sink.lock().await.send(Message::Pong(data)).await?;
                }
                Message::Pong(_) | Message::Frame(_) => {}
            }
        }
        anyhow::Ok(())
    };

    let vnc_to_browser = async {
        let mut buffer = vec![0u8; 64 * 1024];
        loop {
            let read = vnc_read.read(&mut buffer).await?;
            if read == 0 {
                break;
            }
            sink.lock()
                .await
                .send(Message::Binary(buffer[..read].to_vec().into()))
                .await?;
        }
        anyhow::Ok(())
    };

    tokio::select! {
        result = browser_to_vnc => result?,
        result = vnc_to_browser => result?,
    }

    Ok(())
}