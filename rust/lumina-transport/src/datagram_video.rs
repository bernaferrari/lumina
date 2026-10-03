//! Bounded QUIC video delivery. Ordered reliable receipts check reader liveness,
//! but never grant per-frame credit or hold fresh media behind retransmission.
use std::sync::{
    atomic::{AtomicBool, AtomicU64, Ordering},
    Arc,
};
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};
use lumina_core::protocol::VideoPacket;
use parking_lot::Mutex;
use quinn::{Connection, RecvStream, SendStream};
use tokio::sync::watch;
use tokio::task::JoinHandle;

use crate::frame_datagrams::{self, FrameEvent, Reassembler};
use crate::quic::VideoEvent;

pub(crate) const PREFACE: &[u8; 4] = b"LVF1";
const ACK_MAGIC: &[u8; 4] = b"LVFA";
const READER_LIMIT: Duration = Duration::from_secs(5);

#[derive(Clone, Copy, Default)]
struct Receipt {
    sequence: u64,
    recovery: bool,
}

impl Receipt {
    fn encode(self) -> [u8; 13] {
        let mut record = [0; 13];
        record[..4].copy_from_slice(ACK_MAGIC);
        record[4..12].copy_from_slice(&self.sequence.to_le_bytes());
        record[12] = u8::from(self.recovery);
        record
    }
    fn decode(record: [u8; 13]) -> Result<Self> {
        if &record[..4] != ACK_MAGIC || record[12] > 1 {
            return Err(LuminaError::Transport(
                "invalid datagram video receipt".into(),
            ));
        }
        Ok(Self {
            sequence: u64::from_le_bytes(record[4..12].try_into().unwrap()),
            recovery: record[12] == 1,
        })
    }
}

struct Progress {
    sent: AtomicU64,
    received: AtomicU64,
    last: Mutex<Instant>,
    recovery: AtomicBool,
    failed: AtomicBool,
    paused: AtomicBool,
}

impl Default for Progress {
    fn default() -> Self {
        Self {
            sent: AtomicU64::new(0),
            received: AtomicU64::new(0),
            last: Mutex::new(Instant::now()),
            recovery: AtomicBool::new(false),
            failed: AtomicBool::new(false),
            paused: AtomicBool::new(false),
        }
    }
}

impl Progress {
    fn acknowledge(&self, receipt: Receipt) -> Result<()> {
        if receipt.sequence == 0 || receipt.sequence > self.sent.load(Ordering::Acquire) {
            return Err(LuminaError::Transport(
                "receipt acknowledges unsent video".into(),
            ));
        }
        let previous = self.received.fetch_max(receipt.sequence, Ordering::AcqRel);
        if receipt.sequence > previous {
            *self.last.lock() = Instant::now();
            if receipt.recovery {
                self.recovery.store(true, Ordering::Release);
            }
        }
        Ok(())
    }
    fn ready(&self) -> Result<()> {
        if self.paused.swap(false, Ordering::AcqRel) {
            *self.last.lock() = Instant::now();
        }
        if self.failed.load(Ordering::Acquire) {
            return Err(LuminaError::Transport(
                "datagram video receipts closed".into(),
            ));
        }
        if self.sent.load(Ordering::Acquire) > self.received.load(Ordering::Acquire)
            && self.last.lock().elapsed() >= READER_LIMIT
        {
            return Err(LuminaError::Transport(
                "viewer stopped reading video".into(),
            ));
        }
        Ok(())
    }
}

/// Abort the receipt worker with the owning video stream; reconnects never
/// leave a reader consuming another stream's acknowledgements.
struct ReceiptWorker(JoinHandle<()>);
impl Drop for ReceiptWorker {
    fn drop(&mut self) {
        self.0.abort();
    }
}

pub(crate) struct Sender {
    connection: Connection,
    progress: Arc<Progress>,
    _worker: ReceiptWorker,
}

impl Sender {
    pub fn new(connection: Connection, mut receipts: RecvStream) -> Self {
        let progress = Arc::new(Progress::default());
        let observed = progress.clone();
        let worker = tokio::spawn(async move {
            loop {
                let mut record = [0; 13];
                let result = match receipts.read_exact(&mut record).await {
                    Ok(()) => Receipt::decode(record).and_then(|ack| observed.acknowledge(ack)),
                    Err(error) => Err(LuminaError::Transport(error.to_string())),
                };
                if result.is_err() {
                    observed.failed.store(true, Ordering::Release);
                    break;
                }
            }
        });
        Self {
            connection,
            progress,
            _worker: ReceiptWorker(worker),
        }
    }
    pub fn ready(&self) -> Result<()> {
        self.progress.ready()
    }
    pub fn pause(&self) {
        self.progress.paused.store(true, Ordering::Release);
    }
    pub fn take_recovery_request(&self) -> bool {
        self.progress.recovery.swap(false, Ordering::AcqRel)
    }
    /// False means the frame missed its send budget. The host must recover at
    /// a keyframe, because some fragments may already have reached the viewer.
    pub async fn send(&mut self, packet: &VideoPacket) -> Result<bool> {
        self.ready()?;
        let sequence = self
            .progress
            .sent
            .load(Ordering::Acquire)
            .checked_add(1)
            .filter(|sequence| *sequence != u64::MAX)
            .ok_or_else(|| LuminaError::Transport("video sequence exhausted".into()))?;
        let maximum = self
            .connection
            .max_datagram_size()
            .ok_or_else(|| LuminaError::Transport("video datagrams unavailable".into()))?;
        let deadline =
            tokio::time::Instant::now() + frame_datagrams::deadline_budget(packet.keyframe);
        let fragments = frame_datagrams::fragment(&packet.encode(), sequence, maximum)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if self.progress.sent.load(Ordering::Acquire)
            == self.progress.received.load(Ordering::Acquire)
        {
            *self.progress.last.lock() = Instant::now();
        }
        self.progress.sent.store(sequence, Ordering::Release);
        for fragment in fragments {
            if tokio::time::Instant::now() >= deadline {
                return Ok(false);
            }
            match tokio::time::timeout_at(
                deadline,
                self.connection.send_datagram_wait(fragment.into()),
            )
            .await
            {
                Ok(Ok(())) => {}
                Ok(Err(error)) => return Err(LuminaError::Transport(error.to_string())),
                Err(_) => return Ok(false),
            }
        }
        Ok(true)
    }
}

pub(crate) struct Receiver {
    connection: Connection,
    frames: Reassembler,
    needs_keyframe: bool,
    receipts: watch::Sender<Receipt>,
    failed: Arc<AtomicBool>,
    _worker: ReceiptWorker,
}

impl Receiver {
    pub fn new(connection: Connection, mut send: SendStream) -> Self {
        let (receipts, mut latest) = watch::channel(Receipt::default());
        let failed = Arc::new(AtomicBool::new(false));
        let writer_failed = failed.clone();
        let worker = tokio::spawn(async move {
            while latest.changed().await.is_ok() {
                let record = latest.borrow_and_update().encode();
                if send.write_all(&record).await.is_err() {
                    writer_failed.store(true, Ordering::Release);
                    break;
                }
            }
        });
        Self {
            connection,
            frames: Reassembler::default(),
            needs_keyframe: true,
            receipts,
            failed,
            _worker: ReceiptWorker(worker),
        }
    }
    pub async fn receive(&mut self) -> Result<VideoEvent> {
        loop {
            if self.failed.load(Ordering::Acquire) {
                return Err(LuminaError::Transport(
                    "datagram video receipts closed".into(),
                ));
            }
            if let Some(event) = self.frames.poll(Instant::now()) {
                let packet = match event {
                    FrameEvent::Frame(frame) => Some(VideoPacket::decode(&frame)?),
                    FrameEvent::Missing => {
                        self.needs_keyframe = true;
                        None
                    }
                };
                let accept = packet.as_ref().is_some_and(|packet| {
                    crate::latest::accept_encoded_frame(&mut self.needs_keyframe, packet.keyframe)
                });
                self.receipts.send_replace(Receipt {
                    sequence: self.frames.processed_sequence(),
                    recovery: self.needs_keyframe,
                });
                match packet {
                    Some(packet) if accept => return Ok(VideoEvent::Packet(packet)),
                    None => return Ok(VideoEvent::Discontinuity),
                    _ => continue,
                }
            }
            let datagram = if let Some(deadline) = self.frames.deadline() {
                match tokio::time::timeout_at(deadline.into(), self.connection.read_datagram())
                    .await
                {
                    Ok(result) => result,
                    Err(_) => continue,
                }
            } else {
                self.connection.read_datagram().await
            }
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
            self.frames
                .push(&datagram, Instant::now())
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
        }
    }
}

pub(crate) enum Delivery {
    Sender(Sender),
    Receiver(Receiver),
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn connections() -> (quinn::Endpoint, quinn::Endpoint, Connection, Connection) {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let identity = crate::tls::generate_self_signed().unwrap();
        let host = quinn::Endpoint::server(
            crate::tls::server_config(&identity).unwrap(),
            "127.0.0.1:0".parse().unwrap(),
        )
        .unwrap();
        let mut viewer = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
        viewer.set_default_client_config(
            crate::tls::client_config_from_cert(&identity.cert()).unwrap(),
        );
        let (server, client) = tokio::join!(
            async { host.accept().await.unwrap().await.unwrap() },
            viewer
                .connect(host.local_addr().unwrap(), "lumina.local")
                .unwrap()
        );
        (host, viewer, server, client.unwrap())
    }

    fn packet(timestamp: u64, keyframe: bool) -> VideoPacket {
        VideoPacket {
            timestamp_us: timestamp,
            width: 32,
            height: 32,
            keyframe,
            encrypted: false,
            payload: vec![timestamp as u8; 8192],
        }
    }

    #[tokio::test]
    async fn real_quic_loss_repair_and_missing_reference_recover_without_receipt_credit() {
        let (_host, _viewer, host, viewer) = connections().await;
        let (mut send, recv) = host.open_bi().await.unwrap();
        send.write_all(PREFACE).await.unwrap();
        let (viewer_send, mut viewer_recv) = viewer.accept_bi().await.unwrap();
        let mut header = [0; 4];
        viewer_recv.read_exact(&mut header).await.unwrap();
        let mut receiver = Receiver::new(viewer, viewer_send);
        let sender = Sender::new(host.clone(), recv);
        // Inject loss at the exact datagram send seam: omit two originals per
        // block. The real QUIC receiver must reconstruct the encrypted-frame
        // envelope before returning it, without retransmission.
        sender.progress.sent.store(1, Ordering::Release);
        let expected = packet(1, true);
        for fragment in
            frame_datagrams::fragment(&expected.encode(), 1, host.max_datagram_size().unwrap())
                .unwrap()
        {
            if fragment[22] < 2 {
                continue;
            }
            host.send_datagram_wait(fragment.into()).await.unwrap();
        }
        let VideoEvent::Packet(repaired) =
            tokio::time::timeout(Duration::from_secs(1), receiver.receive())
                .await
                .unwrap()
                .unwrap()
        else {
            panic!("repair did not complete");
        };
        assert_eq!(repaired.encode(), expected.encode());
        // Lose frame two completely and enqueue dependent frame three.
        // Receiver expiry emits a discontinuity, never that dependent frame.
        sender.progress.sent.store(3, Ordering::Release);
        for fragment in frame_datagrams::fragment(
            &packet(3, false).encode(),
            3,
            host.max_datagram_size().unwrap(),
        )
        .unwrap()
        {
            host.send_datagram_wait(fragment.into()).await.unwrap();
        }
        assert!(matches!(
            tokio::time::timeout(Duration::from_secs(1), receiver.receive())
                .await
                .unwrap()
                .unwrap(),
            VideoEvent::Discontinuity
        ));
        // Frame three has aged while its missing reference was pending. It too
        // expires, rather than leaking an obsolete dependent frame to decode.
        assert!(matches!(
            receiver.receive().await.unwrap(),
            VideoEvent::Discontinuity
        ));
        // Cancel an idle receive. Reassembly and receipts survive cancellation.
        assert!(
            tokio::time::timeout(Duration::from_millis(20), receiver.receive())
                .await
                .is_err()
        );
        tokio::time::timeout(Duration::from_secs(1), async {
            while !sender.take_recovery_request() {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        let mut sender = sender;
        // No per-frame wait for ACK credit: the keyframe may send immediately.
        assert!(sender.send(&packet(4, true)).await.unwrap());
        let VideoEvent::Packet(recovered) =
            tokio::time::timeout(Duration::from_secs(1), receiver.receive())
                .await
                .unwrap()
                .unwrap()
        else {
            panic!("keyframe recovery did not complete");
        };
        assert_eq!(recovered.timestamp_us, 4);
        assert!(recovered.keyframe);
        sender.ready().unwrap();
    }

    #[test]
    fn stalled_reader_and_duplicate_receipts_have_a_deadline_but_pause_can_resume() {
        let progress = Progress::default();
        progress.sent.store(4, Ordering::Release);
        progress
            .acknowledge(Receipt {
                sequence: 1,
                recovery: false,
            })
            .unwrap();
        *progress.last.lock() = Instant::now() - READER_LIMIT;
        for _ in 0..100 {
            progress
                .acknowledge(Receipt {
                    sequence: 1,
                    recovery: true,
                })
                .unwrap();
        }
        assert!(progress.ready().is_err());
        assert!(!progress.recovery.load(Ordering::Acquire));
        assert!(progress
            .acknowledge(Receipt {
                sequence: 5,
                recovery: false
            })
            .is_err());
        progress.paused.store(true, Ordering::Release);
        progress.ready().unwrap();
        progress
            .acknowledge(Receipt {
                sequence: 4,
                recovery: false,
            })
            .unwrap();
        *progress.last.lock() = Instant::now() - READER_LIMIT;
        progress.ready().unwrap(); // fully consumed static desktop
    }
}
