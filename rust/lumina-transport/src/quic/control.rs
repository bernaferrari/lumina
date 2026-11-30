//! The encrypted control stream: framed records, the prioritized outbound
//! writer and its demoted queue, and the split send/receive halves.

use super::*;

/// A bidirectional control channel.
///
/// Starts in **plaintext** mode (used for the handshake). After the
/// authenticated ECDHE handshake both endpoints call [`enable_crypto`] with
/// per-direction keys; from then on every record is AEAD-sealed
/// (`u32 len || nonce || ciphertext+tag`). Plaintext mode also enforces a
/// payload cap ([`MAX_CONTROL_PAYLOAD_BYTES`]) to prevent OOM via hostile
pub struct ControlStream {
    pub(super) send: Option<SendStream>,
    /// Shared outbound writer when this stream's send half is co-owned with
    /// spawned tasks (see [`ControlStream::split_sender`]).
    pub(super) outbound: Option<std::sync::Arc<ControlOutbound>>,
    pub(super) writer_owner: Option<ControlWriterOwner>,
    pub(super) recv: RecvStream,
    pub(super) seal: Option<Mutex<Encryptor>>,
    pub(super) open: Option<Mutex<Decryptor>>,
    pub(super) recv_buf: Vec<u8>,
    pub(super) companion_deflate: bool,
    pub(super) features: Option<Arc<SessionFeatures>>,
    pub(super) datagram_support: bool,
}
/// Independently owned outbound half of an authenticated control stream.
/// Keeping it separate from [`ControlRecvHalf`] prevents an idle network read
/// from holding the sender lock and blocking input or file-transfer messages.
pub struct ControlSendHalf {
    pub(super) send: SendStream,
    pub(super) seal: Option<Mutex<Encryptor>>,
    pub(super) companion_deflate: bool,
}

/// Independently owned inbound half of an authenticated control stream.
pub struct ControlRecvHalf {
    pub(super) recv: RecvStream,
    pub(super) open: Option<Mutex<Decryptor>>,
    pub(super) recv_buf: Vec<u8>,
    pub(super) companion_deflate: bool,
}

impl ControlStream {
    pub(super) fn with_features(
        send: SendStream,
        recv: RecvStream,
        features: Arc<SessionFeatures>,
        datagram_support: bool,
    ) -> Self {
        let mut stream = Self::new(send, recv);
        stream.features = Some(features);
        stream.datagram_support = datagram_support;
        stream
    }
    pub fn new(send: SendStream, recv: RecvStream) -> Self {
        Self {
            send: Some(send),
            outbound: None,
            writer_owner: None,
            recv,
            seal: None,
            open: None,
            recv_buf: Vec::new(),
            companion_deflate: false,
            features: None,
            datagram_support: false,
        }
    }

    /// Switch the stream to AEAD-protected records using per-direction keys.
    /// `send_key` encrypts outbound records; `recv_key` decrypts inbound.
    pub fn enable_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) {
        self.seal = Some(Mutex::new(Encryptor::new(send_key)));
        self.open = Some(Mutex::new(Decryptor::new(recv_key)));
    }

    pub fn crypto_enabled(&self) -> bool {
        self.seal.is_some()
    }

    /// Negotiation must finish before the stream's send ownership is split.
    pub(crate) fn enable_companion_deflate(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() {
            return Err(LuminaError::Auth(
                "compressed replies require an authenticated unsplit stream".into(),
            ));
        }
        self.companion_deflate = true;
        Ok(())
    }

    pub(crate) fn supports_video_datagrams(&self) -> bool {
        self.datagram_support && self.features.is_some()
    }

    pub(crate) fn enable_video_datagrams(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() || !self.supports_video_datagrams() {
            return Err(LuminaError::Auth(
                "video datagrams require an authenticated unsplit QUIC stream".into(),
            ));
        }
        let Some(features) = self.features.as_ref() else {
            return Err(LuminaError::Auth(
                "video datagrams require negotiated session features".into(),
            ));
        };
        features.video_datagrams.store(true, Ordering::Release);
        Ok(())
    }

    pub fn file_transfer_status_enabled(&self) -> bool {
        self.features
            .as_ref()
            .is_some_and(|features| features.file_transfer_status.load(Ordering::Acquire))
    }
    pub(crate) fn supports_file_transfer_status(&self) -> bool {
        self.features.is_some()
    }
    pub(crate) fn enable_file_transfer_status(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() {
            return Err(LuminaError::Auth(
                "file status requires an authenticated unsplit stream".into(),
            ));
        }
        self.features
            .as_ref()
            .ok_or_else(|| LuminaError::Transport("file status requires owned connection".into()))?
            .file_transfer_status
            .store(true, Ordering::Release);
        Ok(())
    }

    pub(crate) fn supports_video_receipts(&self) -> bool {
        self.features.is_some()
    }

    pub(crate) fn enable_video_receipts(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() {
            return Err(LuminaError::Auth(
                "video receipts require an authenticated unsplit stream".into(),
            ));
        }
        let features = self.features.as_ref().ok_or_else(|| {
            LuminaError::Transport("video receipts require a connection-owned stream".into())
        })?;
        features.video_receipts.store(true, Ordering::Release);
        Ok(())
    }

    /// Split off a priority send handle backed by a single writer task that
    /// owns the outbound half. `self` keeps receiving and can keep sending
    /// through the same writer, so every message — from the control loop or
    /// any spawned task — is written by ONE task in queue order. That keeps
    /// AEAD nonce counters strictly increasing on the wire (the peer's
    /// decryptor enforces it) while removing the old cross-task async mutex:
    /// senders enqueue and await a reply instead of holding a lock across
    /// socket writes, so a stalled bulk write can never lock out
    /// latency-sensitive control traffic.
    pub fn split_sender(&mut self) -> SharedControlSender {
        if let Some(outbound) = &self.outbound {
            // Already split: share the existing writer.
            return SharedControlSender(std::sync::Arc::clone(outbound));
        }
        let send_half = ControlSendHalf {
            send: self
                .send
                .take()
                .expect("split_sender on a stream with no owned sender"),
            seal: self.seal.take(),
            companion_deflate: self.companion_deflate,
        };
        let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let demoted = DemotedSendQueue {
            inner: std::sync::Arc::new(DemotedQueueInner {
                queue: Mutex::new(VecDeque::new()),
                capacity: DEMOTED_QUEUE_CAPACITY,
                notified: Notify::new(),
            }),
        };
        let active = Arc::new(AtomicBool::new(true));
        let worker = tokio::spawn(run_outbound_writer(
            send_half,
            request_rx,
            demoted.clone(),
            active.clone(),
        ));
        self.writer_owner = Some(ControlWriterOwner {
            active: active.clone(),
            worker: worker.abort_handle(),
        });
        let outbound = std::sync::Arc::new(ControlOutbound {
            requests: request_tx,
            demoted,
            active,
        });
        self.outbound = Some(std::sync::Arc::clone(&outbound));
        SharedControlSender(outbound)
    }

    /// Handle to the demoted, bounded, drop-oldest outbound lane for
    /// latency-tolerant bulk records (host audio). Splits the sender first
    /// if no writer exists yet. Enqueueing never blocks and never awaits:
    /// a slow consumer can only make frames drop, never delay a control
    /// response or a lease ack.
    pub fn split_audio_sender(&mut self) -> DemotedSendQueue {
        self.split_sender().demoted()
    }

    /// Consume the stream into exclusive send and receive halves. Exclusive
    /// halves cannot be obtained once a shared writer owns the send half.
    pub fn into_split(mut self) -> Result<(ControlSendHalf, ControlRecvHalf)> {
        Ok((
            ControlSendHalf {
                send: self.send.ok_or_else(|| {
                    LuminaError::Transport("control sender is already shared".into())
                })?,
                seal: self.seal.take(),
                companion_deflate: self.companion_deflate,
            },
            ControlRecvHalf {
                recv: self.recv,
                open: self.open,
                recv_buf: self.recv_buf,
                companion_deflate: self.companion_deflate,
            },
        ))
    }
}

/// Bounded capacity of the demoted (audio) outbound queue: at a typical
/// 20 ms frame cadence this is ~0.6 s of audio before the oldest frames
/// start dropping.
pub const DEMOTED_QUEUE_CAPACITY: usize = 32;

/// How long the outbound writer may spend inside ONE demoted (audio)
/// record's write. Audio shares the control stream's record sequence with
/// priority control traffic, so while an audio write is parked on flow
/// control nothing else — input acks, lease acks, companion responses —
/// can leave the host. The bound converts "audio can freeze control
/// forever" into "audio stalls at most this long, then the writer fails
/// and the session unwinds honestly" (see [`run_outbound_writer`]).
pub const AUDIO_WRITE_TIMEOUT: Duration = Duration::from_secs(3);
/// A lost reader must not leave input, lease replies or file sends parked
/// forever. After a partial record times out, its stream cannot be reused.
pub const CONTROL_WRITE_TIMEOUT: Duration = Duration::from_secs(3);

/// Bounded capacity of the priority control-request queue. Fill-up only
/// back-pressures control senders (the loop stops until the writer drains),
/// it never drops.
pub(super) const CONTROL_REQUEST_CAPACITY: usize = 64;

/// One prioritized outbound request: the message plus the reply channel the
/// caller awaits.
#[derive(Debug)]
pub(super) struct OutboundRequest {
    pub(super) message: ControlMessage,
    pub(super) reply: oneshot::Sender<Result<()>>,
}

/// Bounded, drop-oldest queue for latency-tolerant bulk records (host audio)
/// sharing the control stream with latency-sensitive messages.
///
/// Audio keeps arriving as `MSG_AUDIO_FRAME` records on the control stream:
/// every consumer (browser viewer via the web gateway, Android FFI pumps,
/// the WebRTC path) parses it that way and drains only the control stream,
/// so a dedicated audio stream would be a coordinated wire-protocol bump on
/// both sides. This queue is the isolation that fits inside the existing
/// wire.
#[derive(Clone)]
pub struct DemotedSendQueue {
    pub(super) inner: std::sync::Arc<DemotedQueueInner>,
}

pub(super) struct DemotedQueueInner {
    pub(super) queue: Mutex<VecDeque<ControlMessage>>,
    pub(super) capacity: usize,
    pub(super) notified: Notify,
}

impl DemotedSendQueue {
    /// Enqueue one message, dropping the oldest when full. Never blocks,
    /// never fails: bounded memory is the guarantee, frame loss is the
    /// backpressure.
    pub fn try_send(&self, message: ControlMessage) {
        let mut queue = self.inner.queue.lock();
        if queue.len() >= self.inner.capacity {
            queue.pop_front();
        }
        queue.push_back(message);
        drop(queue);
        // Single consumer (the outbound writer): one wakeup suffices.
        self.inner.notified.notify_one();
    }

    pub(super) fn pop(&self) -> Option<ControlMessage> {
        self.inner.queue.lock().pop_front()
    }

    /// Wait for the next message. The wakeup is registered BEFORE re-checking
    /// the queue so a push between the pop attempt and the await can never
    /// be missed.
    pub(super) async fn pop_async(&self) -> ControlMessage {
        loop {
            let notified = self.inner.notified.notified();
            if let Some(message) = self.pop() {
                return message;
            }
            notified.await;
        }
    }
}

/// Front-end of the single outbound writer task that owns a split control
/// stream's send half. Two lanes: priority requests (every control message)
/// and the demoted audio queue. The writer always drains priority first —
/// see [`pick_outbound`].
#[derive(Clone)]
pub struct ControlOutbound {
    pub(super) requests: mpsc::Sender<OutboundRequest>,
    pub(super) demoted: DemotedSendQueue,
    pub(super) active: Arc<AtomicBool>,
}

/// Shared senders belong to the control receiver that created their writer.
/// Other connection legs must not keep its pending records alive after retire.
pub(super) struct ControlWriterOwner {
    pub(super) active: Arc<AtomicBool>,
    pub(super) worker: tokio::task::AbortHandle,
}

impl Drop for ControlWriterOwner {
    fn drop(&mut self) {
        self.active.store(false, Ordering::Release);
        self.worker.abort();
    }
}

impl ControlOutbound {
    /// Queue `message` on the priority lane and await the writer's result.
    /// Fails when the writer task is gone (stream dead or session ending).
    pub async fn send_message(&self, message: &ControlMessage) -> Result<()> {
        if !self.active.load(Ordering::Acquire) {
            return Err(LuminaError::Transport("control owner ended".into()));
        }
        let (reply_tx, reply_rx) = oneshot::channel();
        self.requests
            .send(OutboundRequest {
                message: message.clone(),
                reply: reply_tx,
            })
            .await
            .map_err(|_| LuminaError::Transport("control writer stopped".into()))?;
        match reply_rx.await {
            Ok(result) => result,
            Err(_) => Err(LuminaError::Transport(
                "control writer dropped a pending send".into(),
            )),
        }
    }

    /// The demoted, bounded, drop-oldest lane for latency-tolerant bulk
    /// records (audio).
    pub fn demoted(&self) -> DemotedSendQueue {
        self.demoted.clone()
    }
}

/// Send-only handle to a control stream's outbound writer. Long-running
/// outbound flows (e.g. remote file downloads) hold one so they do not
/// stall other sends.
#[derive(Clone)]
pub struct SharedControlSender(pub(super) std::sync::Arc<ControlOutbound>);

impl SharedControlSender {
    pub async fn send_message(&self, message: &ControlMessage) -> Result<()> {
        self.0.send_message(message).await
    }

    /// The demoted, bounded, drop-oldest lane (audio).
    pub fn demoted(&self) -> DemotedSendQueue {
        self.0.demoted()
    }
}

/// What the outbound writer should send next.
#[cfg_attr(test, derive(Debug))]
pub(super) enum OutboundPick {
    Control(OutboundRequest),
    Demoted(ControlMessage),
    Closed,
}

/// Decision core of the outbound writer: a queued control message strictly
/// precedes any demoted frame, even one enqueued earlier. Kept as a pure
/// choice over the two queues so the priority rule is unit-testable without
/// a QUIC stream.
pub(super) async fn pick_outbound(
    requests: &mut mpsc::Receiver<OutboundRequest>,
    demoted: &DemotedSendQueue,
) -> OutboundPick {
    match requests.try_recv() {
        Ok(request) => return OutboundPick::Control(request),
        Err(mpsc::error::TryRecvError::Disconnected) => return OutboundPick::Closed,
        Err(mpsc::error::TryRecvError::Empty) => {}
    }
    if let Some(message) = demoted.pop() {
        return OutboundPick::Demoted(message);
    }
    tokio::select! {
        biased;
        request = requests.recv() => match request {
            Some(request) => OutboundPick::Control(request),
            None => OutboundPick::Closed,
        },
        message = demoted.pop_async() => OutboundPick::Demoted(message),
    }
}

/// Injectable record sink for [`outbound_writer_loop`]: writes one whole
/// control record. Implemented by the production send half and by test
/// sinks (hanging, healthy, dead) so the lane guarantees are unit-testable
/// without a QUIC stream.
pub(super) trait OutboundRecordSink: Send {
    fn write_record(&mut self, message: ControlMessage) -> impl Future<Output = Result<()>> + Send;
}

impl OutboundRecordSink for ControlSendHalf {
    async fn write_record(&mut self, message: ControlMessage) -> Result<()> {
        self.send_message(&message).await
    }
}

/// Single writer for a split control stream. Writes records in pick order,
/// which keeps the AEAD nonce sequence strictly increasing (required by the
/// peer's anti-replay decryptor). Exits on the first write error — the
/// stream is dead and every queued sender observes it via the reply or the
/// closed request channel — or when its control receiver is retired.
pub(super) async fn run_outbound_writer(
    send: ControlSendHalf,
    requests: mpsc::Receiver<OutboundRequest>,
    demoted: DemotedSendQueue,
    active: Arc<AtomicBool>,
) {
    // A cancelled partial record must be reset, not gracefully finished by
    // SendStream::drop. The receiver can then reject it without accepting
    // leftover catalog/ack records from its retired session.
    struct OwnedSink {
        send: ControlSendHalf,
        active: Arc<AtomicBool>,
    }
    impl Drop for OwnedSink {
        fn drop(&mut self) {
            if !self.active.load(Ordering::Acquire) {
                let _ = self.send.send.reset(1u32.into());
            }
        }
    }
    impl OutboundRecordSink for OwnedSink {
        async fn write_record(&mut self, message: ControlMessage) -> Result<()> {
            self.send.write_record(message).await
        }
    }
    outbound_writer_loop(
        OwnedSink {
            send,
            active: active.clone(),
        },
        requests,
        demoted,
        Some(active),
    )
    .await
}

/// The outbound writer's lane loop, over an injectable record sink:
///
/// - **Queued priority**: a queued control record strictly precedes any
///   demoted frame, even one enqueued earlier (see [`pick_outbound`]).
/// - **Bounded stall → explicit failure**: one demoted record's write is
///   capped at [`AUDIO_WRITE_TIMEOUT`]. On timeout the record may already
///   be partially written, so the shared stream is NOT resumed and no
///   further record goes out through this writer: it fails itself and
///   exits, every queued priority sender observes "control writer
///   stopped", and the session unwinds through its control loop (input
///   released) instead of freezing indefinitely behind audio.
pub(super) async fn outbound_writer_loop<S>(
    mut sink: S,
    mut requests: mpsc::Receiver<OutboundRequest>,
    demoted: DemotedSendQueue,
    active: Option<Arc<AtomicBool>>,
) where
    S: OutboundRecordSink,
{
    loop {
        if active
            .as_ref()
            .is_some_and(|active| !active.load(Ordering::Acquire))
        {
            break;
        }
        let next = pick_outbound(&mut requests, &demoted).await;
        if active
            .as_ref()
            .is_some_and(|active| !active.load(Ordering::Acquire))
        {
            break;
        }
        match next {
            OutboundPick::Control(request) => {
                let result =
                    time::timeout(CONTROL_WRITE_TIMEOUT, sink.write_record(request.message))
                        .await
                        .unwrap_or_else(|_| {
                            Err(LuminaError::Transport(
                                "control stream write stalled".into(),
                            ))
                        });
                // A dropped reply means the caller went away; the write has
                // still happened.
                let failed = result.is_err();
                let _ = request.reply.send(result);
                if failed {
                    break;
                }
            }
            OutboundPick::Demoted(message) => {
                match time::timeout(AUDIO_WRITE_TIMEOUT, sink.write_record(message)).await {
                    Ok(Ok(())) => {}
                    Ok(Err(_error)) => {
                        // Audio is lossy-tolerant: a failed demoted write
                        // ends the audio flow gracefully (the queue simply
                        // stops draining) without killing the session,
                        // whose control loop observes the same dead stream
                        // on its own next send.
                        break;
                    }
                    Err(_stalled) => {
                        tracing::warn!(
                            "audio record write stalled for over {AUDIO_WRITE_TIMEOUT:?}; \
                             failing the control writer so the session unwinds honestly"
                        );
                        break;
                    }
                }
            }
            OutboundPick::Closed => break,
        }
    }
}

impl ControlStream {
    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        if let Some(outbound) = &self.outbound {
            return outbound.send_message(message).await;
        }
        let send = self
            .send
            .as_mut()
            .ok_or_else(|| LuminaError::Transport("control stream has no sender".into()))?;
        write_control_record(send, self.seal.as_ref(), self.companion_deflate, message).await
    }

    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
        recv_control_message(
            &mut self.recv,
            &mut self.recv_buf,
            self.open.as_ref(),
            self.companion_deflate,
        )
        .await
    }
}

/// Shared receive path for [`ControlStream`] (plaintext mode) — mirrors the
/// authenticated branch in [`ControlRecvHalf::recv_message`].
pub(super) async fn recv_control_message(
    recv: &mut RecvStream,
    recv_buf: &mut Vec<u8>,
    open: Option<&Mutex<Decryptor>>,
    companion_deflate: bool,
) -> Result<ControlMessage> {
    loop {
        let (header_len, record_len) = if open.is_some() {
            if recv_buf.len() < 4 {
                (4, None)
            } else {
                let len = usize::try_from(u32::from_le_bytes([
                    recv_buf[0],
                    recv_buf[1],
                    recv_buf[2],
                    recv_buf[3],
                ]))
                .map_err(|_| LuminaError::Transport("control record length overflow".into()))?;
                let max = lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN;
                if len > max {
                    return Err(LuminaError::Transport(format!(
                        "control record exceeds {max} byte limit"
                    )));
                }
                (4, Some(len))
            }
        } else if recv_buf.len() < 9 {
            (9, None)
        } else {
            let len = usize::try_from(u32::from_le_bytes([
                recv_buf[5],
                recv_buf[6],
                recv_buf[7],
                recv_buf[8],
            ]))
            .map_err(|_| LuminaError::Transport("control payload overflow".into()))?;
            // Before authentication only small handshake and ask-to-connect
            // frames exist; refuse anything else from its header alone.
            ControlPhase::PreAuthentication.check(recv_buf[4], len)?;
            (9, Some(len))
        };
        if let Some(record_len) = record_len
            && recv_buf.len() >= header_len + record_len
        {
            let record: Vec<u8> = recv_buf.drain(..header_len + record_len).collect();
            if let Some(open) = open {
                let plaintext = open.lock().decrypt_packet(&record[header_len..])?;
                let message = crate::control_compression::decode(&plaintext, companion_deflate)?;
                ControlPhase::Authenticated.check(message.kind, message.payload.len())?;
                return Ok(message);
            }
            return ControlMessage::decode_in(&record, ControlPhase::PreAuthentication);
        }
        let max_buffer = if open.is_some() {
            4 + lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN
        } else {
            9 + lumina_core::control::MAX_PRE_AUTH_PAYLOAD_BYTES
        };
        if recv_buf.len() >= max_buffer {
            return Err(LuminaError::Transport(
                "control record is incomplete or too large".into(),
            ));
        }
        let read = recv.read_buf(recv_buf).await.map_err(control_read_error)?;
        if read == 0 {
            return Err(LuminaError::Transport("control stream closed".into()));
        }
    }
}

impl ControlSendHalf {
    /// Cancel a writer whose record future was interrupted. The stream cannot
    /// safely accept another envelope after a partially written record.
    pub fn abort_pending_record(&mut self) {
        let _ = self.send.reset(quinn::VarInt::from_u32(0));
    }

    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        write_control_record(
            &mut self.send,
            self.seal.as_ref(),
            self.companion_deflate,
            message,
        )
        .await
    }
}

/// One record writer for shared and directly owned send halves. Reset on a
/// deadline instead of appending another record to a partially written envelope.
pub(super) async fn write_control_record(
    send: &mut SendStream,
    seal: Option<&Mutex<Encryptor>>,
    companion_deflate: bool,
    message: &ControlMessage,
) -> Result<()> {
    let deadline = time::Instant::now() + CONTROL_WRITE_TIMEOUT;
    // Never write an authenticated-only kind in plaintext, or a handshake or
    // ask-to-connect kind inside the authenticated channel.
    let phase = if seal.is_some() {
        ControlPhase::Authenticated
    } else {
        ControlPhase::PreAuthentication
    };
    phase.check(message.kind, message.payload.len())?;
    let encoded = if companion_deflate
        && message.kind == lumina_core::control::MSG_COMPANION_RESPONSE
        && message.payload.len() >= crate::control_compression::MIN_COMPRESS_BYTES
    {
        let message = message.clone();
        tokio::task::spawn_blocking(move || {
            crate::control_compression::encode(&message, companion_deflate)
        })
        .await
        .map_err(|error| LuminaError::Transport(format!("control compression failed: {error}")))??
    } else {
        crate::control_compression::encode(message, companion_deflate)?
    };
    if encoded.len() > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
        return Err(LuminaError::Transport(
            "control record exceeds its byte limit".into(),
        ));
    }
    let ciphertext = seal.map(|seal| seal.lock().encrypt(&encoded)).transpose()?;
    let write = async {
        if let Some(ciphertext) = ciphertext.as_ref() {
            let length = u32::try_from(ciphertext.len())
                .map_err(|_| LuminaError::Transport("control record too large".into()))?;
            send.write_all(&length.to_le_bytes())
                .await
                .map_err(control_write_error)?;
            send.write_all(ciphertext)
                .await
                .map_err(control_write_error)
        } else {
            send.write_all(&encoded).await.map_err(control_write_error)
        }
    };
    match time::timeout_at(deadline, write).await {
        Ok(result) => result,
        Err(_) => {
            let _ = send.reset(quinn::VarInt::from_u32(0));
            Err(LuminaError::Transport(
                "control stream write stalled".into(),
            ))
        }
    }
}

impl ControlRecvHalf {
    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
        match &self.open {
            Some(open) => {
                recv_control_message(
                    &mut self.recv,
                    &mut self.recv_buf,
                    Some(open),
                    self.companion_deflate,
                )
                .await
            }
            None => recv_control_message(&mut self.recv, &mut self.recv_buf, None, false).await,
        }
    }
}
