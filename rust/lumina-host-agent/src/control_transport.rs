//! The transport-specific edge of the shared control dispatcher.
//!
//! Direct QUIC, MoQ control-only and relay WebRTC sessions all run ONE
//! dispatcher (`control::run_control_loop`); everything that differs between
//! them is behind [`ControlTransport`]: how a message is received, how the
//! ordered reply writer and the lossy audio lane are built, how file
//! transfers send, and how the session is closed when a limit expires.
use std::collections::VecDeque;
use std::future::Future;
use std::sync::Arc;

use lumina_core::control::{ControlMessage, MSG_DIR_LIST};
#[cfg(test)]
use lumina_core::error::LuminaError;
use lumina_core::error::Result;
use lumina_transport::file_transfers::FileTransferSender;
use lumina_transport::quic::{
    ControlStream, DEMOTED_QUEUE_CAPACITY, DemotedSendQueue, QuicConnection, SharedControlSender,
};
use lumina_transport::webrtc::WebRtcConnection;
use parking_lot::Mutex;
use tokio::sync::Notify;

use crate::session_limits::SessionCloser;

/// A direct write that bypasses the reply queue, for messages that must be
/// on the wire before the next step (the power-action confirmation precedes
/// a reboot that would otherwise kill the process first).
pub(crate) trait SendNow: Send {
    fn send_now<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> impl Future<Output = Result<()>> + Send + 'a;
}

impl SendNow for ControlStream {
    fn send_now<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> impl Future<Output = Result<()>> + Send + 'a {
        self.send_message(message)
    }
}

pub(crate) trait ControlTransport: SendNow + 'static {
    /// Whether typed file-transfer status was negotiated for this session.
    fn file_transfer_status_enabled(&self) -> bool;
    /// File transfers' sender; `None` only for transports that cannot carry
    /// them (test fixtures).
    fn file_sender(&mut self) -> Option<FileTransferSender>;
    /// The ordered writer every reply and host-originated message goes to.
    fn reply_sink(&mut self) -> ControlSink;
    /// Bounded, drop-oldest lane for latency-tolerant bulk records (audio).
    fn audio_lane(&mut self) -> AudioLane;
    /// Next well-formed message; an error ends the session.
    fn recv_message(&mut self) -> impl Future<Output = Result<ControlMessage>> + Send + '_;
    /// Ends this session (and only this session) without blocking.
    fn closer(&self) -> SessionCloser;
    /// The QUIC connection a VPN tunnel would ride on, where one exists.
    #[cfg_attr(not(feature = "vpn"), allow(dead_code))]
    fn vpn_connection(&self) -> Option<QuicConnection> {
        None
    }
}

/// Cloneable handle to a transport's ordered control writer.
#[derive(Clone)]
pub(crate) enum ControlSink {
    Quic(SharedControlSender),
    WebRtc(Arc<WebRtcConnection>),
    #[cfg(test)]
    Memory(tokio::sync::mpsc::UnboundedSender<ControlMessage>),
    #[cfg(test)]
    MemoryBounded(tokio::sync::mpsc::Sender<ControlMessage>),
}

impl From<SharedControlSender> for ControlSink {
    fn from(sender: SharedControlSender) -> Self {
        Self::Quic(sender)
    }
}

impl ControlSink {
    /// JSON payload allowance after the control header and authenticated record
    /// overhead. Preflight optional bulk updates without spending a nonce or
    /// treating an unsupported local size as a broken connection.
    pub(crate) fn accepts_message(&self, message: &ControlMessage) -> bool {
        let limit = match self {
            Self::WebRtc(_) => lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE - 28 - 5,
            #[cfg(test)]
            Self::MemoryBounded(_) => lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE - 28 - 5,
            _ => lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES,
        };
        message.payload.len() <= limit
    }

    pub(crate) async fn send_message(&self, message: &ControlMessage) -> Result<()> {
        match self {
            Self::Quic(sender) => sender.send_message(message).await,
            Self::WebRtc(connection) => {
                if message.kind == MSG_DIR_LIST
                    && message.payload.len()
                        > lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE - 28 - 9
                {
                    for part in lumina_core::file_browser::directory_parts(&message.payload) {
                        connection.send_control(&part.encode()).await?;
                    }
                    Ok(())
                } else {
                    connection.send_control(&message.encode()).await
                }
            }
            #[cfg(test)]
            Self::Memory(sender) => sender
                .send(message.clone())
                .map_err(|_| LuminaError::Transport("memory control peer closed".into())),
            #[cfg(test)]
            Self::MemoryBounded(sender) => sender
                .send(message.clone())
                .await
                .map_err(|_| LuminaError::Transport("memory control peer closed".into())),
        }
    }
}

/// The audio lane: frames are enqueued, never awaited, so a stalled consumer
/// can only lose audio — never delay control replies.
pub(crate) enum AudioLane {
    Quic(DemotedSendQueue),
    /// Drop-oldest queue drained by a writer task owned by this lane.
    Queued {
        queue: Arc<DropOldestQueue>,
        _writer: crate::session_media::SessionTask,
    },
}

impl AudioLane {
    /// A lane writing through `sink` (transports without a native demoted lane).
    pub(crate) fn writer(sink: ControlSink) -> Self {
        let queue = Arc::new(DropOldestQueue::new(DEMOTED_QUEUE_CAPACITY));
        let drained = queue.clone();
        let writer = tokio::spawn(async move {
            loop {
                let message = drained.pop().await;
                if sink.send_message(&message).await.is_err() {
                    // The control channel is gone; the receive side ends the session.
                    return;
                }
            }
        });
        Self::Queued {
            queue,
            _writer: crate::session_media::SessionTask(writer),
        }
    }

    pub(crate) fn try_send(&self, message: ControlMessage) {
        match self {
            Self::Quic(queue) => queue.try_send(message),
            Self::Queued { queue, .. } => queue.push(message),
        }
    }
}

/// Bounded single-consumer queue that discards the oldest entry when full.
pub(crate) struct DropOldestQueue {
    entries: Mutex<VecDeque<ControlMessage>>,
    capacity: usize,
    notified: Notify,
}

impl DropOldestQueue {
    fn new(capacity: usize) -> Self {
        Self {
            entries: Mutex::new(VecDeque::with_capacity(capacity)),
            capacity: capacity.max(1),
            notified: Notify::new(),
        }
    }

    fn push(&self, message: ControlMessage) {
        let mut entries = self.entries.lock();
        if entries.len() >= self.capacity {
            entries.pop_front();
        }
        entries.push_back(message);
        drop(entries);
        self.notified.notify_one();
    }

    async fn pop(&self) -> ControlMessage {
        loop {
            let notified = self.notified.notified();
            if let Some(message) = self.entries.lock().pop_front() {
                return message;
            }
            notified.await;
        }
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.entries.lock().len()
    }
}

/// Direct QUIC and MoQ control-only sessions.
pub(crate) struct QuicControl {
    stream: ControlStream,
    connection: QuicConnection,
}

impl QuicControl {
    pub(crate) fn new(stream: ControlStream, connection: QuicConnection) -> Self {
        Self { stream, connection }
    }
}

impl SendNow for QuicControl {
    fn send_now<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> impl Future<Output = Result<()>> + Send + 'a {
        self.stream.send_message(message)
    }
}

impl ControlTransport for QuicControl {
    fn file_transfer_status_enabled(&self) -> bool {
        self.stream.file_transfer_status_enabled()
    }

    fn file_sender(&mut self) -> Option<FileTransferSender> {
        Some(FileTransferSender::Quic(self.stream.split_sender()))
    }

    fn reply_sink(&mut self) -> ControlSink {
        ControlSink::Quic(self.stream.split_sender())
    }

    fn audio_lane(&mut self) -> AudioLane {
        AudioLane::Quic(self.stream.split_audio_sender())
    }

    fn recv_message(&mut self) -> impl Future<Output = Result<ControlMessage>> + Send + '_ {
        self.stream.recv_message()
    }

    fn closer(&self) -> SessionCloser {
        let connection = self.connection.clone();
        Arc::new(move || connection.close(0, b"session_timeout"))
    }

    fn vpn_connection(&self) -> Option<QuicConnection> {
        Some(self.connection.clone())
    }
}

/// Relay viewers on the authenticated WebRTC data channel.
pub(crate) struct WebRtcControl {
    connection: Arc<WebRtcConnection>,
}

impl WebRtcControl {
    pub(crate) fn new(connection: Arc<WebRtcConnection>) -> Self {
        Self { connection }
    }
}

impl SendNow for WebRtcControl {
    async fn send_now(&mut self, message: &ControlMessage) -> Result<()> {
        self.connection.send_control(&message.encode()).await
    }
}

impl ControlTransport for WebRtcControl {
    fn file_transfer_status_enabled(&self) -> bool {
        self.connection.file_transfer_status_enabled()
    }

    fn file_sender(&mut self) -> Option<FileTransferSender> {
        Some(FileTransferSender::WebRtc(self.connection.clone()))
    }

    fn reply_sink(&mut self) -> ControlSink {
        ControlSink::WebRtc(self.connection.clone())
    }

    fn audio_lane(&mut self) -> AudioLane {
        AudioLane::writer(ControlSink::WebRtc(self.connection.clone()))
    }

    async fn recv_message(&mut self) -> Result<ControlMessage> {
        loop {
            let payload = self.connection.recv_control().await?;
            match ControlMessage::decode(&payload) {
                Ok(message) => return Ok(message),
                // One malformed record is not a session failure.
                Err(error) => tracing::warn!("invalid WebRTC control payload: {error}"),
            }
        }
    }

    fn closer(&self) -> SessionCloser {
        let connection = self.connection.clone();
        // Retiring cancels both channel pumps synchronously, so the pending
        // receive fails and the dispatcher unwinds; the relay owner then
        // performs the full close handshake.
        Arc::new(move || connection.retire())
    }
}

/// In-process transport for dispatcher tests: the viewer side holds the
/// other ends of the channels.
#[cfg(test)]
pub(crate) mod memory {
    use super::*;
    use tokio::sync::{mpsc, watch};

    pub(crate) struct MemoryControl {
        inbound: mpsc::UnboundedReceiver<ControlMessage>,
        outbound: mpsc::UnboundedSender<ControlMessage>,
        closed: watch::Sender<bool>,
        closed_rx: watch::Receiver<bool>,
    }

    pub(crate) struct MemoryPeer {
        pub(crate) to_host: mpsc::UnboundedSender<ControlMessage>,
        pub(crate) from_host: mpsc::UnboundedReceiver<ControlMessage>,
        pub(crate) closed: watch::Receiver<bool>,
    }

    pub(crate) fn pair() -> (MemoryControl, MemoryPeer) {
        let (to_host, inbound) = mpsc::unbounded_channel();
        let (outbound, from_host) = mpsc::unbounded_channel();
        let (closed, closed_rx) = watch::channel(false);
        let peer_closed = closed.subscribe();
        (
            MemoryControl {
                inbound,
                outbound,
                closed,
                closed_rx,
            },
            MemoryPeer {
                to_host,
                from_host,
                closed: peer_closed,
            },
        )
    }

    impl SendNow for MemoryControl {
        fn send_now<'a>(
            &'a mut self,
            message: &'a ControlMessage,
        ) -> impl Future<Output = Result<()>> + Send + 'a {
            let result = self
                .outbound
                .send(message.clone())
                .map_err(|_| LuminaError::Transport("memory control peer closed".into()));
            async move { result }
        }
    }

    impl ControlTransport for MemoryControl {
        fn file_transfer_status_enabled(&self) -> bool {
            false
        }

        fn file_sender(&mut self) -> Option<FileTransferSender> {
            None
        }

        fn reply_sink(&mut self) -> ControlSink {
            ControlSink::Memory(self.outbound.clone())
        }

        fn audio_lane(&mut self) -> AudioLane {
            AudioLane::writer(ControlSink::Memory(self.outbound.clone()))
        }

        async fn recv_message(&mut self) -> Result<ControlMessage> {
            if *self.closed_rx.borrow() {
                return Err(LuminaError::Transport("memory session closed".into()));
            }
            tokio::select! {
                message = self.inbound.recv() => message
                    .ok_or_else(|| LuminaError::Transport("memory peer hung up".into())),
                _ = self.closed_rx.changed() => {
                    Err(LuminaError::Transport("memory session closed".into()))
                }
            }
        }

        fn closer(&self) -> SessionCloser {
            let closed = self.closed.clone();
            Arc::new(move || {
                closed.send_replace(true);
            })
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn queued_audio_lane_drops_oldest_and_never_blocks_the_producer() {
        let queue = DropOldestQueue::new(2);
        for index in 0..5u8 {
            queue.push(ControlMessage::chat(format!("frame {index}"), true));
        }
        assert_eq!(queue.len(), 2, "bounded");
        assert_eq!(queue.pop().await.parse_chat().unwrap().text, "frame 3");
        assert_eq!(queue.pop().await.parse_chat().unwrap().text, "frame 4");
    }

    #[tokio::test]
    async fn queued_audio_lane_writer_stops_with_its_owner() {
        let (sink, mut peer) = tokio::sync::mpsc::unbounded_channel();
        let lane = AudioLane::writer(ControlSink::Memory(sink));
        lane.try_send(ControlMessage::chat("audio", true));
        let delivered = tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(delivered.parse_chat().unwrap().text, "audio");
        drop(lane);
        assert!(
            tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv())
                .await
                .unwrap()
                .is_none(),
            "dropping the lane aborts its writer and releases the sink"
        );
    }
}
