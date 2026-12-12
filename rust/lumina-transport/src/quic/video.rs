//! The host-to-viewer video stream: stream or datagram media, keyframe
//! recovery and bounded, traced packet writes.

use super::*;

pub enum VideoEvent {
    Packet(VideoPacket),
    Discontinuity,
}

// A connection has one datagram video lifetime. Reopening on the same
// connection would let buffered fragments from the old sequence enter the new
// reader. Failed initialization releases the reservation; successful ownership
// stays consumed until a fresh authenticated connection is created.
pub(super) struct DatagramOwner {
    pub(super) features: Arc<SessionFeatures>,
    pub(super) committed: bool,
}
impl Drop for DatagramOwner {
    fn drop(&mut self) {
        if !self.committed {
            self.features
                .datagram_video_owned
                .store(false, Ordering::Release);
        }
    }
}

pub(super) enum VideoMedia {
    Reliable {
        send: SendStream,
        recv: RecvStream,
        feedback: crate::video_receipts::Feedback,
    },
    Datagrams {
        delivery: crate::datagram_video::Delivery,
        _owner: DatagramOwner,
    },
}

/// Longest one reliable video packet write may wait on peer flow control.
/// A viewer that stops reading would otherwise park the host's video pump
/// (and with it the session and its viewer slot) for as long as the QUIC
/// connection stays alive. Generous enough for a large keyframe on a slow
/// link; on expiry the video stream is reset and the send fails.
pub const VIDEO_WRITE_TIMEOUT: Duration = Duration::from_secs(10);

pub struct VideoStream {
    pub(super) media: VideoMedia,
    pub(super) connection: Connection,
    pub(super) frame_rate: u32,
    pub(super) write_timeout: Duration,
    pub(super) trace_owner: u64,
    pub(super) diagnostics: Option<Arc<crate::quic_diagnostics::ConnectionProbe>>,
}

impl VideoStream {
    pub(super) async fn new(
        mut send: SendStream,
        mut recv: RecvStream,
        connection: &QuicConnection,
        sender: bool,
    ) -> Result<Self> {
        let stream_id = u64::from(send.id());
        let media = if connection.features.video_datagrams.load(Ordering::Acquire) {
            if connection
                .features
                .datagram_video_owned
                .swap(true, Ordering::AcqRel)
            {
                return Err(LuminaError::Transport(
                    "video datagrams already have an owner".into(),
                ));
            }
            let mut owner = DatagramOwner {
                features: connection.features.clone(),
                committed: false,
            };
            // Reed-Solomon builds process-wide lookup tables on first use. Do
            // that CPU work off the QUIC reactor before the first frame's send
            // or repair deadline starts, and only for negotiated datagram media.
            tokio::task::spawn_blocking(move || {
                drop(reed_solomon_simd::engine::DefaultEngine::new());
                if !sender {
                    reed_solomon_simd::engine::tables::get_log_walsh();
                }
            })
            .await
            .map_err(|error| LuminaError::Transport(format!("video FEC setup failed: {error}")))?;
            let delivery = if sender {
                send.write_all(crate::datagram_video::PREFACE)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                crate::datagram_video::Delivery::Sender(crate::datagram_video::Sender::new(
                    connection.connection.clone(),
                    recv,
                ))
            } else {
                let mut preface = [0; 4];
                recv.read_exact(&mut preface)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                if &preface != crate::datagram_video::PREFACE {
                    return Err(LuminaError::Transport(
                        "invalid datagram video preface".into(),
                    ));
                }
                crate::datagram_video::Delivery::Receiver(crate::datagram_video::Receiver::new(
                    connection.connection.clone(),
                    send,
                ))
            };
            owner.committed = true;
            tracing::info!("native video negotiated bounded FEC datagrams");
            VideoMedia::Datagrams {
                delivery,
                _owner: owner,
            }
        } else {
            VideoMedia::Reliable {
                send,
                recv,
                feedback: if connection.features.video_receipts.load(Ordering::Acquire) {
                    crate::video_receipts::Feedback::Unbound
                } else {
                    crate::video_receipts::Feedback::Disabled
                },
            }
        };
        let trace_owner = lumina_core::stage_trace::owner_id();
        if let Some(probe) = &connection.diagnostics {
            probe.stream(trace_owner, stream_id, sender);
        }
        Ok(Self {
            media,
            connection: connection.connection.clone(),
            frame_rate: 60,
            write_timeout: VIDEO_WRITE_TIMEOUT,
            trace_owner,
            diagnostics: connection.diagnostics.clone(),
        })
    }

    /// Local diagnostic ordinal; never transmitted or used for authorization.
    pub fn trace_owner(&self) -> u64 {
        self.trace_owner
    }

    pub fn take_keyframe_request(&self) -> bool {
        matches!(&self.media, VideoMedia::Datagrams { delivery: crate::datagram_video::Delivery::Sender(sender), .. } if sender.take_recovery_request())
    }

    /// An owned wait lets the host react while capture is static. Reliable
    /// media has no lossy recovery timer and leaves this branch pending.
    pub fn keyframe_recovery_wakeup(
        &self,
    ) -> impl std::future::Future<Output = ()> + Send + 'static + use<> {
        let wakeup = match &self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => Some(sender.recovery_wakeup()),
            _ => None,
        };
        async move {
            match wakeup {
                Some(wakeup) => wakeup.await,
                None => std::future::pending().await,
            }
        }
    }

    pub fn retry_keyframe_recovery(&self) {
        if let VideoMedia::Datagrams {
            delivery: crate::datagram_video::Delivery::Sender(sender),
            ..
        } = &self.media
        {
            sender.retry_keyframe_recovery();
        }
    }

    /// Override [`VIDEO_WRITE_TIMEOUT`] for this stream.
    pub fn set_write_timeout(&mut self, timeout: Duration) {
        self.write_timeout = timeout;
    }

    pub fn set_frame_rate(&mut self, fps: u32) {
        self.frame_rate = fps.clamp(1, 240);
        if let Some(probe) = &self.diagnostics {
            probe.set_fps(self.frame_rate);
        }
    }

    /// A requested media pause is not a stalled viewer. Start a fresh liveness
    /// budget on resume while retaining sequence and partial receipt state.
    pub fn pause(&mut self) {
        match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => sender.pause(),
            VideoMedia::Reliable {
                feedback: crate::video_receipts::Feedback::Sending(window),
                ..
            } => window.pause(),
            _ => {}
        }
    }

    /// Cancellation retains receipt progress. Datagram media only checks
    /// liveness; ordered media bounds its outstanding delivery window.
    pub async fn ready_for_packet(&mut self) -> Result<()> {
        match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => sender.ready(),
            VideoMedia::Datagrams { .. } => {
                Err(LuminaError::Transport("video stream is a receiver".into()))
            }
            VideoMedia::Reliable { recv, feedback, .. } => {
                if matches!(feedback, crate::video_receipts::Feedback::Disabled) {
                    return Ok(());
                }
                let allowance =
                    crate::video_receipts::allowance(self.connection.rtt(), self.frame_rate);
                let span = Span::start(Stage::CreditWait, self.trace_owner, 0);
                let window = feedback.sender()?;
                let span = span.detail(window.trace_counters(allowance));
                let counters = window.trace_counters(allowance);
                if counters[0].saturating_sub(counters[1]) >= allowance
                    && let Some(probe) = &self.diagnostics
                {
                    probe.snapshot(&self.connection);
                }
                let result = window
                    .ready(recv, allowance, self.trace_owner, self.diagnostics.as_ref())
                    .await;
                if span.exceeds(Duration::from_millis(40)) {
                    trace_connection_snapshot(&self.connection, self.trace_owner);
                }
                span.finish(
                    if result.is_ok() {
                        Outcome::Success
                    } else {
                        Outcome::Error
                    },
                    window.trace_counters(allowance),
                );
                if result.is_err() {
                    self.fail_feedback();
                }
                result
            }
        }
    }

    pub(super) fn fail_feedback(&mut self) {
        if let VideoMedia::Reliable {
            send,
            recv,
            feedback,
        } = &mut self.media
        {
            *feedback = crate::video_receipts::Feedback::Failed;
            let _ = send.reset(1u32.into());
            let _ = recv.stop(1u32.into());
        }
    }

    /// False means a datagram frame expired; recover before sending dependent frames.
    pub async fn send_packet(&mut self, packet: &VideoPacket) -> Result<bool> {
        self.ready_for_packet().await?;
        match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => sender.send(packet).await,
            VideoMedia::Datagrams { .. } => {
                Err(LuminaError::Transport("video stream is a receiver".into()))
            }
            VideoMedia::Reliable { send, feedback, .. } => {
                let span = Span::start(Stage::VideoWrite, self.trace_owner, packet.timestamp_us);
                let result =
                    match time::timeout(self.write_timeout, send.write_all(&packet.encode())).await
                    {
                        Ok(result) => result.map_err(|error| error.to_string()),
                        Err(_) => {
                            // A partially written packet cannot be resumed: reset
                            // the stream so the viewer observes a terminal error
                            // instead of a truncated record.
                            let _ = send.reset(1u32.into());
                            Err(format!(
                                "video write stalled for over {:?}: the viewer stopped reading",
                                self.write_timeout
                            ))
                        }
                    };
                if span.exceeds(Duration::from_millis(40)) {
                    trace_connection_snapshot(&self.connection, self.trace_owner);
                }
                span.finish(
                    if result.is_ok() {
                        Outcome::Success
                    } else {
                        Outcome::Error
                    },
                    [
                        packet.payload.len() as u64,
                        u64::from(packet.keyframe),
                        0,
                        0,
                    ],
                );
                result.map_err(LuminaError::Transport)?;
                if !matches!(feedback, crate::video_receipts::Feedback::Disabled) {
                    feedback.sender()?.sent()?;
                }
                Ok(true)
            }
        }
    }

    /// Consumers that do not expose a decoder queue still recover at a
    /// keyframe internally. FFI pumps use recv_event to invalidate queued work.
    pub async fn recv_packet(&mut self) -> Result<VideoPacket> {
        loop {
            if let VideoEvent::Packet(packet) = self.recv_event().await? {
                return Ok(packet);
            }
        }
    }

    pub async fn recv_event(&mut self) -> Result<VideoEvent> {
        let (send, recv, feedback) = match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Receiver(receiver),
                ..
            } => return receiver.receive().await,
            VideoMedia::Datagrams { .. } => {
                return Err(LuminaError::Transport("video stream is a sender".into()));
            }
            VideoMedia::Reliable {
                send,
                recv,
                feedback,
            } => (send, recv, feedback),
        };
        if !matches!(feedback, crate::video_receipts::Feedback::Disabled) {
            feedback.receiver()?;
        }
        let header_span = Span::start(Stage::VideoHeaderRead, self.trace_owner, 0);
        let mut header = [0u8; 25];
        let result = recv.read_exact(&mut header).await;
        header_span
            .source_pts(if result.is_ok() {
                u64::from_le_bytes([
                    header[5], header[6], header[7], header[8], header[9], header[10], header[11],
                    header[12],
                ])
            } else {
                0
            })
            .finish(
                if result.is_ok() {
                    Outcome::Success
                } else {
                    Outcome::Error
                },
                [
                    if result.is_ok() {
                        u64::from_le_bytes([
                            header[5], header[6], header[7], header[8], header[9], header[10],
                            header[11], header[12],
                        ])
                    } else {
                        0
                    },
                    25,
                    0,
                    0,
                ],
            );
        result.map_err(|error| LuminaError::Transport(error.to_string()))?;
        let payload_len =
            u32::from_le_bytes([header[21], header[22], header[23], header[24]]) as usize;
        if payload_len > lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(format!(
                "video payload exceeds {} byte limit",
                lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES
            )));
        }
        let mut frame = Vec::with_capacity(25 + payload_len);
        frame.extend_from_slice(&header);
        frame.resize(25 + payload_len, 0);
        let body_span = Span::start(
            Stage::VideoBodyRead,
            self.trace_owner,
            u64::from_le_bytes([
                header[5], header[6], header[7], header[8], header[9], header[10], header[11],
                header[12],
            ]),
        );
        let result = recv.read_exact(&mut frame[25..]).await;
        body_span.finish(
            if result.is_ok() {
                Outcome::Success
            } else {
                Outcome::Error
            },
            [
                u64::from_le_bytes([
                    header[5], header[6], header[7], header[8], header[9], header[10], header[11],
                    header[12],
                ]),
                payload_len as u64,
                0,
                0,
            ],
        );
        result.map_err(|error| LuminaError::Transport(error.to_string()))?;
        let packet = VideoPacket::decode(&frame)?;
        if !matches!(feedback, crate::video_receipts::Feedback::Disabled) {
            let sequence = feedback.receiver()?;
            *sequence = sequence
                .checked_add(1)
                .ok_or_else(|| LuminaError::Transport("video receipt sequence exhausted".into()))?;
            if self.diagnostics.is_some() && crate::quic_diagnostics::enabled() {
                let offset = sequence.saturating_sub(1).saturating_mul(12);
                Span::start(Stage::ReceiptRange, self.trace_owner, packet.timestamp_us).finish(
                    Outcome::Success,
                    [
                        *sequence,
                        u64::from(send.id()),
                        offset,
                        offset.saturating_add(12),
                    ],
                );
            }
            let receipt_span =
                Span::start(Stage::ReceiptWrite, self.trace_owner, packet.timestamp_us);
            let result = send
                .write_all(&crate::video_receipts::record(*sequence))
                .await;
            receipt_span.finish(
                if result.is_ok() {
                    Outcome::Success
                } else {
                    Outcome::Error
                },
                [*sequence, 12, 0, 0],
            );
            if let Err(error) = result {
                self.fail_feedback();
                return Err(LuminaError::Transport(error.to_string()));
            }
        }
        Ok(VideoEvent::Packet(packet))
    }
}

pub(super) fn trace_connection_snapshot(connection: &Connection, owner: u64) {
    let stats = connection.stats();
    Span::start(Stage::ConnectionStats, owner, 0).finish(
        Outcome::Success,
        [
            stats.path.rtt.as_micros() as u64,
            stats.path.cwnd,
            stats.path.lost_packets,
            stats.path.congestion_events,
        ],
    );
    Span::start(Stage::FlowCredit, owner, 0).finish(
        Outcome::Success,
        [
            stats.frame_tx.data_blocked,
            stats.frame_tx.stream_data_blocked,
            stats.frame_rx.data_blocked,
            stats.frame_rx.stream_data_blocked,
        ],
    );
}
