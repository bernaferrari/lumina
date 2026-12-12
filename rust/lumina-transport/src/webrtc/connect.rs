//! WebRTC connection negotiation and host-side ICE restart maintenance.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use tokio::sync::{Mutex, mpsc, watch};
use webrtc::data_channel::DataChannel;
use webrtc::peer_connection::{PeerConnection, RTCPeerConnectionState, RTCSessionDescription};

use super::config::{
    WebRtcConfig, dtls_channel_binding, fingerprints, parse_ice_servers, require_https_signaling,
    signal_token, transport_err,
};
use super::peer::{
    ChannelTasks, ConnectionEvents, PeerLifetime, build_peer_connection, spawn_channel_pump,
    spawn_incoming_channels, spawn_rtt_sampler, wait_until_channels_open, wait_until_connected,
};
use super::signaling::{
    RelayRoom, SignalEnvelope, collect_remote_ice, poll_signal, post_signal, refresh_host_ice,
    wait_for_sdp,
};
use super::{CONTROL_LABEL, VIDEO_LABEL, WebRtcConnection};

pub(super) async fn connect(config: WebRtcConfig, role: &str) -> Result<WebRtcConnection> {
    require_https_signaling(&config)?;
    let client = Client::builder()
        .timeout(Duration::from_secs(15))
        .connect_timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let (video_tx, video_rx) = mpsc::channel(8);
    let (control_in_tx, control_rx) = mpsc::channel(32);
    let control_out = Arc::new(Mutex::new(None::<Arc<dyn DataChannel>>));
    let host_video_out = Arc::new(Mutex::new(None::<Arc<dyn DataChannel>>));
    let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Unspecified);
    let (incoming_tx, incoming_rx) = mpsc::channel::<Arc<dyn DataChannel>>(8);
    let tasks = Arc::new(ChannelTasks::default());

    let events = Arc::new(ConnectionEvents {
        client: client.clone(),
        config: config.clone(),
        incoming_tx: (role == "host").then_some(incoming_tx),
        state_tx,
        tasks: tasks.clone(),
        host: role == "host",
        restart_in_use: AtomicBool::new(false),
    });
    let peer = build_peer_connection(
        &parse_ice_servers(config.stun_url.as_deref()),
        events.clone(),
    )
    .await?;
    // The same owner survives successful connect and cancels failed/aborted
    // negotiation, including channel pumps created before mutual authentication.
    let mut lifetime = PeerLifetime::new(Arc::clone(&peer), tasks);
    lifetime.room = config.session_token.as_ref().map(|token| RelayRoom {
        client: client.clone(),
        base: config.signaling_url.trim_end_matches('/').to_owned(),
        id: config.session_id.clone(),
        token: token.clone(),
    });
    if role == "host" {
        lifetime.tasks.track(spawn_incoming_channels(
            incoming_rx,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&host_video_out),
            Arc::clone(&control_out),
            Arc::clone(&lifetime.tasks),
        ));
    }

    // The offerer must create the channels before create_offer: without a
    // channel the SDP has no SCTP media or ICE credentials. The answerer
    // binds these same two channels rather than creating duplicate labels.
    if role == "viewer" {
        let video = peer
            .create_data_channel(VIDEO_LABEL, None)
            .await
            .map_err(transport_err)?;
        let control = peer
            .create_data_channel(CONTROL_LABEL, None)
            .await
            .map_err(transport_err)?;
        {
            let mut guard = control_out.lock().await;
            *guard = Some(Arc::clone(&control));
        }
        lifetime.tasks.track(spawn_channel_pump(
            video,
            VIDEO_LABEL,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&lifetime.tasks),
        ));
        lifetime.tasks.track(spawn_channel_pump(
            control,
            CONTROL_LABEL,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&lifetime.tasks),
        ));
    }

    let mut original_offer_fingerprint = None;
    let handshake_binding = if role == "viewer" {
        let offer = peer.create_offer(None).await.map_err(transport_err)?;
        peer.set_local_description(offer.clone())
            .await
            .map_err(transport_err)?;
        post_signal(
            &client,
            &config,
            SignalEnvelope {
                generation: 0,
                restart_supported: false,
                session_id: config.session_id.clone(),
                role: "offer".into(),
                token: signal_token(&config),
                sdp: Some(offer.sdp.clone()),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;

        let answer =
            wait_for_sdp(&client, &config, "answer", RTCSessionDescription::answer).await?;
        let binding = dtls_channel_binding(&offer.sdp, &answer.sdp)?;
        peer.set_remote_description(answer)
            .await
            .map_err(transport_err)?;
        binding
    } else {
        let offer = wait_for_sdp(&client, &config, "offer", RTCSessionDescription::offer).await?;
        original_offer_fingerprint = Some(fingerprints(&offer.sdp)?);
        peer.set_remote_description(offer.clone())
            .await
            .map_err(transport_err)?;
        let answer = peer.create_answer(None).await.map_err(transport_err)?;
        peer.set_local_description(answer.clone())
            .await
            .map_err(transport_err)?;
        post_signal(
            &client,
            &config,
            SignalEnvelope {
                generation: 0,
                restart_supported: true,
                session_id: config.session_id.clone(),
                role: "answer".into(),
                token: signal_token(&config),
                sdp: Some(answer.sdp.clone()),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;
        dtls_channel_binding(&offer.sdp, &answer.sdp)?
    };

    collect_remote_ice(&client, &config, &peer, &state_rx).await?;
    wait_until_connected(&state_rx).await?;
    wait_until_channels_open(&control_out, (role == "host").then_some(&host_video_out)).await?;

    if let Some(fingerprint) = original_offer_fingerprint {
        lifetime.tasks.track(tokio::spawn(maintain_host_ice(
            peer.clone(),
            events,
            state_rx.clone(),
            fingerprint,
            handshake_binding,
        )));
    } else if let Some(room) = lifetime.room.clone() {
        lifetime
            .tasks
            .track(tokio::spawn(room.keep_alive(state_rx.clone())));
    }
    let rtt_ms = Arc::new(AtomicU64::new(0));
    let rtt_sampler = spawn_rtt_sampler(Arc::clone(&peer), state_rx.clone(), Arc::clone(&rtt_ms));

    Ok(WebRtcConnection {
        _peer: peer,
        _lifetime: lifetime,
        _rtt_sampler: rtt_sampler,
        video_rx: parking_lot::Mutex::new(Some(video_rx)),
        video_tx: host_video_out,
        control_rx: Mutex::new(control_rx),
        control_tx: control_out,
        file_transfer_status: AtomicBool::new(false),
        clipboard_parts: AtomicBool::new(false),
        clipboard_rx: parking_lot::Mutex::default(),
        clipboard_tx: Mutex::new(()),
        control_crypto: parking_lot::Mutex::new(None),
        rtt_ms,
        handshake_binding,
    })
}

/// Maintain the authenticated connection only. An ICE restart cannot change
/// either DTLS identity or replace the original control channels.
async fn maintain_host_ice(
    peer: Arc<dyn PeerConnection>,
    events: Arc<ConnectionEvents>,
    mut state: watch::Receiver<RTCPeerConnectionState>,
    original_fingerprint: String,
    binding: [u8; 32],
) {
    let mut generation: u32 = 0;
    let mut pending_answer: Option<SignalEnvelope> = None;
    let mut disconnected_since = None;
    loop {
        let phase = *state.borrow_and_update();
        if phase == RTCPeerConnectionState::Closed {
            return;
        }
        let pause = if phase == RTCPeerConnectionState::Connected {
            disconnected_since = None;
            Duration::from_secs(4)
        } else {
            if disconnected_since
                .get_or_insert_with(tokio::time::Instant::now)
                .elapsed()
                > Duration::from_secs(26)
            {
                let _ = peer.close().await;
                return;
            }
            Duration::from_millis(550)
        };
        tokio::select! {
            result = state.changed() => if result.is_err() { return } else { continue },
            _ = tokio::time::sleep(pause) => {}
        }
        if let Some(answer) = pending_answer.as_ref()
            && post_signal(&events.client, &events.config, answer.clone())
                .await
                .is_ok()
        {
            pending_answer = None;
            continue;
        }
        let Ok(Some(body)) = poll_signal(&events.client, &events.config, "offer").await else {
            continue;
        };
        let Ok(offer) = serde_json::from_value::<SignalEnvelope>(body) else {
            continue;
        };
        if generation.checked_add(1) != Some(offer.generation) {
            continue;
        }
        let Some(sdp) = offer.sdp else { continue };
        if fingerprints(&sdp).ok().as_ref() != Some(&original_fingerprint) {
            let _ = peer.close().await;
            return;
        }

        let result = tokio::time::timeout(Duration::from_secs(9), async {
            // A transient fetch failure can reuse the known configuration. A
            // rejected replacement must never silently reuse retired ICE URLs.
            if let Err(error @ LuminaError::NegotiationFailed(_)) =
                refresh_host_ice(&peer, &events).await
            {
                return Err(error);
            }
            events.restart_in_use.store(true, Ordering::Release);
            peer.set_remote_description(
                RTCSessionDescription::offer(sdp.clone()).map_err(transport_err)?,
            )
            .await
            .map_err(transport_err)?;
            let answer = peer.create_answer(None).await.map_err(transport_err)?;
            if dtls_channel_binding(&sdp, &answer.sdp)? != binding {
                return Err(LuminaError::Auth(
                    "ICE restart changed DTLS identity".into(),
                ));
            }
            peer.set_local_description(answer)
                .await
                .map_err(transport_err)?;
            let gather_until = tokio::time::Instant::now() + Duration::from_secs(4);
            loop {
                if let Some(local) = peer.local_description().await
                    && local.sdp.contains("a=candidate:")
                    && (local.sdp.contains("a=end-of-candidates")
                        || tokio::time::Instant::now() >= gather_until)
                {
                    break Ok::<_, LuminaError>(local.sdp);
                }
                tokio::time::sleep(Duration::from_millis(70)).await;
            }
        })
        .await;
        let answer = match result {
            Ok(Ok(answer)) => answer,
            Ok(Err(error)) => {
                tracing::warn!(%error, "native host ICE restart could not apply the new description");
                let _ = peer.close().await;
                return;
            }
            Err(_) => {
                tracing::warn!(
                    "native host ICE restart did not gather any candidates within its deadline"
                );
                let _ = peer.close().await;
                return;
            }
        };
        generation = offer.generation;
        pending_answer = Some(SignalEnvelope {
            generation,
            restart_supported: true,
            session_id: events.config.session_id.clone(),
            token: signal_token(&events.config),
            role: "answer".into(),
            sdp: Some(answer),
            candidate: None,
            sdp_mid: None,
            sdp_mline_index: None,
        });
    }
}
