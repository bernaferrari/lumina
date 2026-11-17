//! A running Sunshine stream: RTSP setup, the receive sockets, input and
//! control, and the polled video and audio queues.

use super::*;

pub struct Session {
    pub(crate) client: PairedClient,
    pub(crate) control: starfire_core::control::ControlChannel,
    pub(crate) video: UdpSocket,
    pub(crate) audio: UdpSocket,
    pub(crate) ping_payload: Vec<u8>,
    pub(crate) ping_seq: u32,
    pub(crate) last_ping: Instant,
    pub(crate) last_control_ping: Instant,
    pub(crate) depacketizer: reassembly::Reassembler,
    pub(crate) audio_queue: AudioQueue,
    pub(crate) audio_fec: audio_fec::AudioFec,
    pub(crate) video_queue: VideoQueue,
    pub(crate) media_clock: timing::SessionMediaClock,
    pub(crate) config: SessionConfig,
    pub(crate) last_frame: Instant,
    pub(crate) owned_launch: bool,
    pub(crate) last_idr: Instant,
    pub(crate) last_loss_report: Instant,
    pub(crate) loss_count: i32,
    pub(crate) video_datagrams_received: u64,
    pub(crate) video_authentication_failures: u64,
    pub(crate) video_assembled_frames: u64,
    pub(crate) input_cipher: input_crypto::InputCipher,
    pub(crate) control_cipher: Option<media_crypto::ControlCipher>,
    pub(crate) video_cipher: Option<media_crypto::VideoDecryptor>,
    pub(crate) audio_cipher: Option<media_crypto::AudioDecryptor>,
    pub(crate) input_rel_remainder: (f32, f32),
    pub(crate) input_scroll_remainder: (f32, f32),
}

/// A caller-owned input event. Text uses Sunshine's UTF-8 input extension;
/// key events remain available for navigation and explicit key chords.
#[derive(Debug, Clone, PartialEq)]
pub enum InputEvent {
    MoveAbsolute { x: f32, y: f32 },
    MoveRelative { dx: f32, dy: f32 },
    Button { button: u8, pressed: bool },
    Scroll { dx: f32, dy: f32 },
    Key { key_code: u32, pressed: bool },
    Text(String),
}

impl Session {
    /// Start only after codec policy has selected an advertised codec. This
    /// method never cancels an existing host session before launching.
    pub fn start(host: &str, identity: &Identity, config: SessionConfig) -> Result<Self, Error> {
        let endpoint = SunshineEndpoint::parse(host)?;
        Self::start_endpoint(&endpoint, identity, config)
    }

    pub fn start_endpoint(
        endpoint: &SunshineEndpoint,
        identity: &Identity,
        config: SessionConfig,
    ) -> Result<Self, Error> {
        validate_stream_config(&config)?;
        let mut setup = paired_session_setup(endpoint, identity)?;
        let (launched, owns_launched_app) = launch_desktop(&mut setup, &config)?;
        let rtsp_port = rtsp::port_from_url_with_default(&launched.rtsp_url, endpoint.rtsp_port())?;
        let transport = open_stream_transport(endpoint, rtsp_port, &config)?;
        let client = setup.disarm();
        let mut out = Self::from_parts(client, transport, config, owns_launched_app, &launched);
        out.maintain_connection()?;
        if out.request_idr().is_ok() {
            out.last_idr = Instant::now();
        }
        Ok(out)
    }

    /// Release the viewer transport and leave the host application available for resume.
    pub fn detach(mut self) {
        self.owned_launch = false;
    }

    /// The running session over its established transport, with fresh
    /// liveness clocks and the ciphers RTSP selected.
    fn from_parts(
        client: PairedClient,
        transport: StreamTransport,
        config: SessionConfig,
        owned_launch: bool,
        launched: &starfire_core::launch::Session,
    ) -> Self {
        let StreamTransport {
            control,
            video,
            audio,
            ping_payload,
            encryption_enabled,
        } = transport;
        Self {
            client,
            control,
            video,
            audio,
            ping_payload,
            ping_seq: 0,
            last_ping: Instant::now() - Duration::from_secs(1),
            last_control_ping: Instant::now() - Duration::from_secs(1),
            depacketizer: reassembly::Reassembler::new(config.codec),
            audio_queue: AudioQueue::default(),
            audio_fec: audio_fec::AudioFec::default(),
            video_queue: VideoQueue::default(),
            media_clock: timing::SessionMediaClock::new(config.fps),
            config,
            last_frame: Instant::now(),
            owned_launch,
            last_idr: Instant::now() - Duration::from_secs(1),
            last_loss_report: Instant::now(),
            loss_count: 0,
            video_datagrams_received: 0,
            video_authentication_failures: 0,
            video_assembled_frames: 0,
            input_cipher: input_crypto::InputCipher::new(&launched.rikey, launched.rikey_id),
            control_cipher: (encryption_enabled & ENC_CONTROL_V2 != 0)
                .then(|| media_crypto::ControlCipher::new(&launched.rikey)),
            video_cipher: (encryption_enabled & ENC_VIDEO != 0)
                .then(|| media_crypto::VideoDecryptor::new(&launched.rikey)),
            audio_cipher: (encryption_enabled & ENC_AUDIO != 0)
                .then(|| media_crypto::AudioDecryptor::new(&launched.rikey, launched.rikey_id)),
            input_rel_remainder: (0.0, 0.0),
            input_scroll_remainder: (0.0, 0.0),
        }
    }

    pub(crate) fn ping(&mut self) {
        let mut packet = [0u8; 20];
        if self.ping_payload.len() == 16 {
            packet[..16].copy_from_slice(&self.ping_payload);
            packet[16..].copy_from_slice(&self.ping_seq.to_be_bytes());
            self.ping_seq = self.ping_seq.wrapping_add(1);
            let _ = self.video.send(&packet);
            let _ = self.audio.send(&packet);
            self.last_ping = Instant::now();
        } else {
            // The ANNOUNCE advertises ML feature flags 0, so Sunshine's
            // compatible legacy hole-punch is the literal four-byte PING.
            let _ = self.video.send(b"PING");
            let _ = self.audio.send(b"PING");
            self.last_ping = Instant::now();
        }
    }

    pub fn poll_frame(&mut self) -> Result<Option<EncodedFrame>, Error> {
        self.poll_frame_timed()
    }

    /// Service transport liveness without waiting for media or decoding it.
    /// FFI calls this from its input owner while presentation is idle or busy.
    pub fn maintain_connection(&mut self) -> Result<(), Error> {
        self.poll_control()?;
        // The native command owner pumps ingress independently of decoding.
        // Queued access units retain their ingestion timestamp; a slow decoder
        // now reaches the bounded queue instead of hiding backlog in UDP.
        self.ingest_video()?;
        self.drain_audio()?;
        self.service_video_recovery()?;
        if self.last_ping.elapsed() >= Duration::from_millis(200) {
            self.ping();
        }
        if self.last_control_ping.elapsed() >= Duration::from_millis(500) {
            self.send_control_packet(&periodic_control_ping())?;
            self.last_control_ping = Instant::now();
        }
        Ok(())
    }

    /// Poll one bounded, timing-annotated encoded access unit. The queue is
    /// count- and age-bounded; under pressure it invalidates the encoded chain
    /// and requests a fresh keyframe when dependency continuity is uncertain.
    pub fn poll_frame_timed(&mut self) -> Result<Option<EncodedFrame>, Error> {
        self.maintain_connection()?;
        if let Some(frame) = self.video_queue.pop(self.media_clock.now_us()) {
            return Ok(Some(frame));
        }
        if self.last_frame.elapsed() > STALL_TIMEOUT {
            return Err(Error::Stalled(STALL_TIMEOUT));
        }
        std::thread::sleep(Duration::from_millis(2));
        Ok(None)
    }

    pub(crate) fn service_video_recovery(&mut self) -> Result<(), Error> {
        if self.last_loss_report.elapsed() >= Duration::from_secs(1) {
            let _ = self.send_loss_stats(self.loss_count, 1000, 0);
            self.loss_count = 0;
            self.last_loss_report = Instant::now();
        }
        if self.depacketizer.take_loss() {
            self.loss_count = self.loss_count.saturating_add(1);
        }
        if self.video_queue.keyframe_request_pending()
            && self.last_idr.elapsed() >= Duration::from_millis(250)
        {
            if self.request_idr().is_ok() {
                self.video_queue.clear_keyframe_request();
            }
            self.last_idr = Instant::now();
        }
        if self.depacketizer.needs_keyframe()
            && self.last_idr.elapsed() >= Duration::from_millis(500)
        {
            let _ = self.request_idr();
            self.last_idr = Instant::now();
        }
        Ok(())
    }

    pub(crate) fn ingest_video(&mut self) -> Result<(), Error> {
        // Drain even while completed frames await decode. Queue overflow
        // invalidates dependent pictures and requests a new random-access frame.
        let mut buf = [0u8; MAX_DATAGRAM + 1];
        for _ in 0..MAX_PACKETS_PER_POLL {
            let n = match self.video.recv(&mut buf) {
                Ok(n) => n,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e.into()),
            };
            self.video_datagrams_received = self.video_datagrams_received.saturating_add(1);
            if n > MAX_DATAGRAM {
                return Err(Error::DatagramTooLarge);
            }
            let decrypted = match self.video_cipher.as_mut() {
                Some(cipher) => match cipher.open(&buf[..n]) {
                    Ok(packet) => packet,
                    Err(_) => {
                        self.video_authentication_failures =
                            self.video_authentication_failures.saturating_add(1);
                        continue;
                    }
                },
                None => buf[..n].to_vec(),
            };
            if let Some(AccessUnit {
                codec,
                frame_index,
                is_keyframe,
                host_latency_tenths_ms,
                data,
                meta: _,
            }) = self.depacketizer.push(&decrypted)
            {
                self.video_assembled_frames = self.video_assembled_frames.saturating_add(1);
                let local_timestamp_us = self.media_clock.now_us();
                let Some(timing) = self.media_clock.observe_video(
                    frame_index,
                    host_latency_tenths_ms,
                    local_timestamp_us,
                ) else {
                    continue;
                };
                self.last_frame = Instant::now();
                self.video_queue.push(EncodedFrame {
                    payload: data,
                    width: self.config.width,
                    height: self.config.height,
                    keyframe: is_keyframe,
                    timestamp: frame_index as u64,
                    frame_index,
                    host_latency_tenths_ms,
                    local_timestamp_us: timing.local_timestamp_us,
                    frame_timestamp_us: timing.frame_timestamp_us,
                    capture_timestamp_us: timing.capture_timestamp_us,
                    sync_decision: timing.decision,
                    codec,
                });
                if !self.video_queue.frames.is_empty() {
                    break;
                }
            }
        }
        Ok(())
    }

    /// Return one validated, encoded audio event without blocking. Audio is
    /// drained independently from video and retained in a 32-packet queue;
    /// callers that do not consume audio still cannot make memory grow.
    pub fn poll_audio(&mut self) -> Result<Option<AudioPacket>, Error> {
        Ok(self.poll_audio_timed()?.map(|timed| timed.packet))
    }

    /// Poll one audio packet after the bounded startup/jitter gate. The timing
    /// annotation is the only safe cross-stream seam available from the
    /// Sunshine wire metadata; it explicitly remains arrival-anchored.
    pub fn poll_audio_timed(&mut self) -> Result<Option<TimedAudioPacket>, Error> {
        self.drain_audio()?;
        let now_us = self.media_clock.now_us();
        Ok(self.audio_queue.pop_ready(now_us).map(|mut timed| {
            timed.sync_decision = self.media_clock.decision_for_audio(
                timed
                    .presentation_timestamp_us
                    .saturating_sub(timing::AUDIO_STARTUP_LATENCY_US as i64),
            );
            timed
        }))
    }

    /// Return counters for the bounded audio ingest path. These counters do
    /// not imply that Opus was decoded or that audio reached a speaker.
    pub fn audio_stats(&self) -> AudioStats {
        self.audio_queue.stats()
    }

    pub fn video_stats(&self) -> VideoStats {
        self.video_queue.stats()
    }

    pub fn video_transport_stats(&self) -> VideoTransportStats {
        VideoTransportStats {
            datagrams_received: self.video_datagrams_received,
            authentication_failures: self.video_authentication_failures,
            reassembly_loss_events: self.depacketizer.loss_events(),
            assembled_frames: self.video_assembled_frames,
        }
    }

    pub(crate) fn drain_audio(&mut self) -> Result<(), Error> {
        for _ in 0..MAX_AUDIO_PACKETS_PER_POLL {
            let mut datagram = [0u8; MAX_DATAGRAM + 1];
            let n = match self.audio.recv(&mut datagram) {
                Ok(n) => n,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e.into()),
            };
            self.audio_queue.record_datagram();
            if n > MAX_DATAGRAM {
                self.audio_queue.record_malformed();
                continue;
            }
            match AudioPacket::parse(&datagram[..n]) {
                Ok(packet) => {
                    if packet.kind == AudioPacketKind::Fec {
                        self.audio_queue.stats.valid_packets += 1;
                        self.audio_queue.stats.fec_packets += 1;
                    }
                    let now_us = self.media_clock.now_us();
                    for (mut packet, recovered) in self.audio_fec.offer(packet, now_us) {
                        if let Some(cipher) = self.audio_cipher.as_ref() {
                            match cipher.open(packet.sequence, &packet.payload) {
                                Ok(payload) => packet.payload = payload,
                                Err(_) => {
                                    self.audio_queue.record_malformed();
                                    continue;
                                }
                            }
                        }
                        if recovered {
                            self.audio_queue.stats.recovered_packets += 1;
                        }
                        let timing = self.media_clock.observe_audio(packet.timestamp, now_us);
                        self.audio_queue.push(TimedAudioPacket {
                            packet,
                            local_timestamp_us: timing.local_timestamp_us,
                            media_timestamp_us: timing.media_timestamp_us,
                            presentation_timestamp_us: timing.presentation_timestamp_us,
                            sync_decision: timing.decision,
                        });
                    }
                }
                Err(_) => self.audio_queue.record_malformed(),
            }
        }
        Ok(())
    }

    /// Ask Sunshine to emit a fresh keyframe after a decoder or packet-loss
    /// reset. Control v2 wraps this message in the RI-key AES-GCM envelope.
    pub fn request_idr(&mut self) -> Result<(), Error> {
        self.send_control_packet(&[0x02, 0x03, 0x00, 0x00])
    }

    /// Encode and send one ordered native input event on Sunshine's reliable
    /// control channel. Coordinates are normalized to this stream's viewport.
    pub fn send_input(&mut self, event: InputEvent) -> Result<(), Error> {
        use starfire_core::input::{
            MouseButton, key, mouse_button, mouse_move_abs, mouse_move_rel, scroll_horizontal,
            scroll_vertical,
        };
        if let InputEvent::Text(text) = event {
            if text.is_empty() || text.len() > 16 * 1024 {
                return Err(Error::Protocol("text input exceeds 16 KiB".into()));
            }
            // Sunshine's Linux backend interprets each Unicode packet as one
            // code point (inputtino_keyboard.cpp unicode/to_hex), not a string.
            // Sending chunks concatenates hex code points into an invalid one.
            for character in text.chars() {
                let mut bytes = [0; 4];
                self.send_input_packet(&encode_text_input(character.encode_utf8(&mut bytes))?)?;
            }
            return Ok(());
        }
        let packet = match event {
            InputEvent::MoveAbsolute { x, y } => {
                if !x.is_finite() || !y.is_finite() {
                    return Err(Error::Protocol("invalid absolute input coordinate".into()));
                }
                let x =
                    (x.clamp(0.0, 1.0) * self.config.width.saturating_sub(1) as f32).round() as i16;
                let y = (y.clamp(0.0, 1.0) * self.config.height.saturating_sub(1) as f32).round()
                    as i16;
                mouse_move_abs(
                    x,
                    y,
                    self.config.width.min(i16::MAX as u32) as i16,
                    self.config.height.min(i16::MAX as u32) as i16,
                )
            }
            InputEvent::MoveRelative { dx, dy } => {
                if !dx.is_finite() || !dy.is_finite() {
                    return Err(Error::Protocol("invalid relative input delta".into()));
                }
                let send_dx = accumulate_delta(&mut self.input_rel_remainder.0, dx);
                let send_dy = accumulate_delta(&mut self.input_rel_remainder.1, dy);
                if send_dx == 0 && send_dy == 0 {
                    return Ok(());
                }
                mouse_move_rel(send_dx, send_dy)
            }
            InputEvent::Button { button, pressed } => {
                let button = match button {
                    0 => MouseButton::Left,
                    1 => MouseButton::Right,
                    2 => MouseButton::Middle,
                    _ => return Err(Error::Protocol("unsupported mouse button".into())),
                };
                mouse_button(button, pressed)
            }
            InputEvent::Scroll { dx, dy } => {
                if !dx.is_finite() || !dy.is_finite() {
                    return Err(Error::Protocol("invalid scroll delta".into()));
                }
                let send_h = accumulate_delta(&mut self.input_scroll_remainder.0, dx * 120.0);
                let send_v = accumulate_delta(&mut self.input_scroll_remainder.1, dy * 120.0);
                if send_h != 0 {
                    self.send_input_packet(&scroll_horizontal(send_h))?;
                }
                if send_v == 0 {
                    return Ok(());
                }
                scroll_vertical(send_v)
            }
            InputEvent::Key { key_code, pressed } => {
                if key_code > u16::MAX as u32 {
                    return Err(Error::Protocol("invalid virtual key code".into()));
                }
                key(key_code as u16, 0, pressed)
            }
            InputEvent::Text(_) => unreachable!(),
        };
        self.send_input_packet(&packet)
    }

    pub(crate) fn send_input_packet(&mut self, packet: &[u8]) -> Result<(), Error> {
        let packet = if self.control_cipher.is_some() {
            // Control v2 authenticates a standard four-byte control header
            // followed by the NV input packet. Legacy input encryption would
            // double-encrypt it; a bare type + NV packet would shift the body.
            media_crypto::control_input_packet(packet)?
        } else {
            // Legacy input uses a shared chained IV. Keep all packets on one
            // ordered channel; separate channels can reorder packets and
            // break decryption.
            self.input_cipher.seal(packet)?
        };
        self.send_control_packet(&packet)
    }

    /// Report aggregate loss to the host bitrate estimator.
    pub fn send_loss_stats(
        &mut self,
        count: i32,
        elapsed_ms: i32,
        last_good_frame: i32,
    ) -> Result<(), Error> {
        let mut msg = Vec::with_capacity(20);
        msg.extend_from_slice(&0x0201u16.to_le_bytes());
        msg.extend_from_slice(&16u16.to_le_bytes());
        msg.extend_from_slice(&count.to_le_bytes());
        msg.extend_from_slice(&elapsed_ms.to_le_bytes());
        msg.extend_from_slice(&0i32.to_le_bytes());
        msg.extend_from_slice(&last_good_frame.to_le_bytes());
        self.send_control_packet(&msg)
    }

    pub(crate) fn send_control_packet(&mut self, plaintext: &[u8]) -> Result<(), Error> {
        let packet = match self.control_cipher.as_mut() {
            Some(cipher) => cipher.seal(plaintext)?,
            None => plaintext.to_vec(),
        };
        self.control.send(0, &packet)?;
        Ok(())
    }

    pub(crate) fn poll_control(&mut self) -> Result<(), Error> {
        let Some(event) = self.control.poll()? else {
            return Ok(());
        };
        match event {
            starfire_core::control::ControlEvent::Disconnected => {
                Err(Error::Protocol("Sunshine control peer disconnected".into()))
            }
            starfire_core::control::ControlEvent::Connected => Ok(()),
            starfire_core::control::ControlEvent::Message { data, .. } => {
                if let Some(cipher) = self.control_cipher.as_mut() {
                    // A bad or stale host packet must not tear down an
                    // otherwise healthy session. Authentication and replay
                    // failures are isolated to this message.
                    if cipher.open(&data).is_err() {
                        return Ok(());
                    }
                }
                Ok(())
            }
        }
    }
}

pub(crate) fn periodic_control_ping() -> [u8; 12] {
    // Control type 0x0200, eight-byte payload, embedded length four and
    // a zero timestamp. The same header is authenticated in control v2.
    [0x00, 0x02, 0x08, 0x00, 0x04, 0x00, 0, 0, 0, 0, 0, 0]
}

fn validate_stream_config(config: &SessionConfig) -> Result<(), Error> {
    if config.width == 0
        || config.height == 0
        || config.width > 7680
        || config.height > 4320
        || config.fps == 0
        || config.fps > 240
        || config.bitrate_kbps == 0
        || config.bitrate_kbps > 200_000
    {
        return Err(Error::Protocol(
            "invalid bounded stream configuration".into(),
        ));
    }
    Ok(())
}

/// An mTLS client for the paired host, pinned to its PIN-validated server
/// certificate, wrapped in the setup guard that undoes an owned launch.
fn paired_session_setup(
    endpoint: &SunshineEndpoint,
    identity: &Identity,
) -> Result<SessionSetup, Error> {
    let cert = identity.server_cert_der.clone().ok_or_else(|| {
        Error::Identity("identity has no PIN-validated server certificate".into())
    })?;
    if cert.len() > MAX_SERVER_CERT_DER {
        return Err(Error::Identity(
            "identity server certificate exceeds the 64 KiB limit".into(),
        ));
    }
    let https =
        starfire_core::https::HttpsClient::new(&identity.cert_pem, &identity.key_pem, Some(cert))?;
    Ok(SessionSetup::new(PairedClient::new(
        https,
        endpoint.host(),
        endpoint.https_port(),
        &identity.unique_id,
    )))
}

/// Launches (or resumes) the host's Desktop app with the requested codec.
/// Returns the launched session and whether this client owns the launch.
fn launch_desktop(
    setup: &mut SessionSetup,
    config: &SessionConfig,
) -> Result<(starfire_core::launch::Session, bool), Error> {
    let launch = LaunchConfig {
        width: config.width,
        height: config.height,
        fps: config.fps,
        ..Default::default()
    };
    let info = setup.client().server_info()?;
    let codec_ok = codec_advertised(info.server_codec_mode_support.unwrap_or(0), config.codec);
    if !codec_ok {
        return Err(Error::CodecUnavailable {
            requested: config.codec,
        });
    }
    let app_id = setup
        .client()
        .applist()?
        .into_iter()
        .find(|app| app.title.eq_ignore_ascii_case("Desktop"))
        .map(|app| app.id)
        .ok_or_else(|| Error::Protocol("Desktop app is not advertised".into()))?;
    let current_game = info.current_game.unwrap_or(0);
    let resumed = if current_game != 0 {
        // Sunshine's /resume is authenticated but does not identify the
        // prior stream owner. Restrict it to the advertised Desktop app;
        // it is non-destructive and Sunshine decides whether capacity is
        // available. Never call /cancel here.
        if !can_resume_desktop(current_game, &app_id) {
            return Err(Error::HostBusy);
        }
        Some(
            setup
                .client()
                .resume(&launch)
                .map_err(|_| Error::HostBusy)?,
        )
    } else {
        None
    };
    let owns_launched_app = resumed.is_none();
    let launched = match resumed {
        Some(session) => session,
        None => setup.client().launch(&app_id, &launch)?,
    };
    if owns_launched_app {
        setup.mark_launched();
    }
    Ok((launched, owns_launched_app))
}

/// The receive sockets and control channel RTSP set up for one stream.
struct StreamTransport {
    control: starfire_core::control::ControlChannel,
    video: UdpSocket,
    audio: UdpSocket,
    ping_payload: Vec<u8>,
    encryption_enabled: u32,
}

/// Runs RTSP setup for the launched stream, then connects its control
/// channel and media sockets to the ports the host assigned.
fn open_stream_transport(
    endpoint: &SunshineEndpoint,
    rtsp_port: u16,
    config: &SessionConfig,
) -> Result<StreamTransport, Error> {
    let announced = AnnounceConfig {
        width: config.width,
        height: config.height,
        fps: config.fps,
        bitrate_kbps: config.bitrate_kbps,
        ..Default::default()
    };
    // Bind before RTSP SETUP so the advertised client ports belong to
    // this session. Fixed 50000/50001 ports made two viewers contend for
    // the same receive sockets and could fail an unrelated session.
    let ReceiveSockets { video, audio } = allocate_receive_sockets(endpoint)?;
    let client_ports = rtsp::ClientPorts {
        video: video.local_addr()?.port(),
        audio: audio.local_addr()?.port(),
    };
    let setup_result = rtsp::handshake(
        &endpoint.rtsp_url(rtsp_port),
        &announced,
        config.codec,
        client_ports,
    )?;
    let encryption_enabled = rtsp::selected_encryption(&setup_result.sdp)?;
    let addr = resolve_host(endpoint, setup_result.ports.control_port)?;
    let control = starfire_core::control::ControlChannel::connect(
        addr,
        setup_result.control_connect_data,
        1,
        0,
        Duration::from_secs(6),
    )?;
    connect_socket(&video, endpoint, setup_result.ports.video_port, "video")?;
    connect_socket(&audio, endpoint, setup_result.ports.audio_port, "audio")?;
    Ok(StreamTransport {
        control,
        video,
        audio,
        ping_payload: setup_result.ping_payload,
        encryption_enabled,
    })
}
pub(crate) fn resolve_host_candidates(
    endpoint: &SunshineEndpoint,
    port: u16,
) -> Result<Vec<SocketAddr>, Error> {
    let addresses = endpoint
        .address(port)
        .to_socket_addrs()
        .map_err(|error| Error::EndpointResolution(error.to_string()))?
        .collect::<Vec<_>>();
    order_host_candidates(endpoint.host(), addresses)
}

pub(crate) fn order_host_candidates(
    host: &str,
    mut addresses: Vec<SocketAddr>,
) -> Result<Vec<SocketAddr>, Error> {
    if addresses.is_empty() {
        return Err(Error::EndpointResolution(
            "no address was returned by DNS".into(),
        ));
    }

    // The ENet control implementation used by this crate owns an IPv4 UDP
    // socket. Prefer an IPv4 result for DNS names when one is available, but
    // retain explicit IPv6 endpoints and IPv6-only DNS names. Media sockets
    // use the same selected family, so control and RTP stay on one address
    // family for a session.
    if host.parse::<IpAddr>().is_err() {
        addresses.sort_by_key(|address| !address.is_ipv4());
    }
    Ok(addresses)
}

pub(crate) fn resolve_host(endpoint: &SunshineEndpoint, port: u16) -> Result<SocketAddr, Error> {
    resolve_host_candidates(endpoint, port)?
        .into_iter()
        .next()
        .ok_or_else(|| Error::EndpointResolution("no address was returned by DNS".into()))
}

pub(crate) fn bind_receive_socket(
    endpoint: &SunshineEndpoint,
    stream: &'static str,
) -> Result<UdpSocket, Error> {
    let remote = resolve_host(endpoint, endpoint.rtsp_port())?;
    let bind_address = if remote.is_ipv4() {
        SocketAddr::from(([0, 0, 0, 0], 0))
    } else {
        SocketAddr::from(([0u16; 8], 0))
    };
    UdpSocket::bind(bind_address).map_err(|error| Error::ReceiveSocketUnavailable {
        stream,
        reason: error.to_string(),
    })
}

pub(crate) struct ReceiveSockets {
    pub(crate) video: UdpSocket,
    pub(crate) audio: UdpSocket,
}

pub(crate) fn allocate_receive_sockets(
    endpoint: &SunshineEndpoint,
) -> Result<ReceiveSockets, Error> {
    // If audio allocation fails, the already-created video socket is dropped
    // before the error leaves this function. No partially allocated receive
    // endpoint can escape into a later session.
    let video = bind_receive_socket(endpoint, "video")?;
    // A decoded frame can occupy the receive loop for several milliseconds.
    // The default UDP buffer on macOS is too small for Sunshine's bursts of
    // 60 fps video shards, causing permanent reference-frame loss.
    let _ = socket2::SockRef::from(&video).set_recv_buffer_size(VIDEO_RECEIVE_BUFFER_BYTES);
    let audio = bind_receive_socket(endpoint, "audio")?;
    Ok(ReceiveSockets { video, audio })
}

pub(crate) fn connect_socket(
    socket: &UdpSocket,
    endpoint: &SunshineEndpoint,
    port: u16,
    stream: &'static str,
) -> Result<(), Error> {
    let local = socket
        .local_addr()
        .map_err(|error| Error::ReceiveSocketUnavailable {
            stream,
            reason: error.to_string(),
        })?;
    let mut last_error = None;
    for address in resolve_host_candidates(endpoint, port)? {
        if address.is_ipv4() != local.is_ipv4() {
            continue;
        }
        match socket.connect(address) {
            Ok(()) => {
                socket
                    .set_nonblocking(true)
                    .map_err(|error| Error::ReceiveSocketUnavailable {
                        stream,
                        reason: error.to_string(),
                    })?;
                return Ok(());
            }
            Err(error) => last_error = Some(error),
        }
    }
    Err(Error::ReceiveSocketUnavailable {
        stream,
        reason: last_error
            .map(|error| error.to_string())
            .unwrap_or_else(|| format!("no {stream} address matched the local socket family")),
    })
}

pub(crate) fn clamp_i16(value: f32) -> i16 {
    value.round().clamp(i16::MIN as f32, i16::MAX as f32) as i16
}

pub(crate) fn accumulate_delta(remainder: &mut f32, delta: f32) -> i16 {
    *remainder += delta;
    let encoded = clamp_i16(*remainder);
    *remainder -= encoded as f32;
    encoded
}

impl Drop for Session {
    fn drop(&mut self) {
        if self.owned_launch {
            let _ = self.client.cancel();
        }
    }
}
