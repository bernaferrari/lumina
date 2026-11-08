use super::*;

fn peer_close(code: u32) -> quinn::ConnectionError {
    quinn::ConnectionError::ApplicationClosed(quinn::ApplicationClose {
        error_code: code.into(),
        // Deliberately identical text: only the typed code decides the policy.
        reason: b"pairing required".to_vec().into(),
    })
}

#[test]
fn explicit_pairing_close_is_authentication_failure_on_every_control_path() {
    assert!(matches!(
        connection_error(peer_close(AUTHENTICATION_CLOSE_CODE)),
        LuminaError::Auth(_)
    ));
    assert!(matches!(
        control_read_error(
            quinn::ReadError::ConnectionLost(peer_close(AUTHENTICATION_CLOSE_CODE)).into()
        ),
        LuminaError::Auth(_)
    ));
    assert!(matches!(
        control_write_error(quinn::WriteError::ConnectionLost(peer_close(
            AUTHENTICATION_CLOSE_CODE
        ))),
        LuminaError::Auth(_)
    ));
}

#[test]
fn authenticated_video_requirement_is_capability_guidance_on_every_control_path() {
    let is_video_required = |error| {
        assert!(matches!(error, LuminaError::NegotiationFailed(detail)
            if detail == VIDEO_REQUIRED_MESSAGE));
    };
    is_video_required(connection_error(peer_close(VIDEO_REQUIRED_CLOSE_CODE)));
    is_video_required(control_read_error(
        quinn::ReadError::ConnectionLost(peer_close(VIDEO_REQUIRED_CLOSE_CODE)).into(),
    ));
    is_video_required(control_write_error(quinn::WriteError::ConnectionLost(
        peer_close(VIDEO_REQUIRED_CLOSE_CODE),
    )));
}

#[test]
fn ordinary_application_close_codes_remain_transient_despite_auth_like_text() {
    for code in [0, 1, 42] {
        assert!(matches!(
            connection_error(peer_close(code)),
            LuminaError::Transport(_)
        ));
        assert!(matches!(
            control_read_error(quinn::ReadError::ConnectionLost(peer_close(code)).into()),
            LuminaError::Transport(_)
        ));
        assert!(matches!(
            control_write_error(quinn::WriteError::ConnectionLost(peer_close(code))),
            LuminaError::Transport(_)
        ));
    }
}

#[test]
fn network_timeout_and_stream_reset_remain_transient() {
    assert!(matches!(
        connection_error(quinn::ConnectionError::TimedOut),
        LuminaError::Transport(_)
    ));
    assert!(matches!(
        control_read_error(
            quinn::ReadError::ConnectionLost(quinn::ConnectionError::TimedOut).into()
        ),
        LuminaError::Transport(_)
    ));
    assert!(matches!(
        control_read_error(quinn::ReadError::Reset(AUTHENTICATION_CLOSE_CODE.into()).into()),
        LuminaError::Transport(_)
    ));
    assert!(matches!(
        control_write_error(quinn::WriteError::Stopped(AUTHENTICATION_CLOSE_CODE.into())),
        LuminaError::Transport(_)
    ));
}

#[test]
fn tls_alerts_are_terminal_but_ordinary_transport_errors_are_retryable() {
    for alert in [42, 48, 80] {
        let code = quinn::TransportErrorCode::crypto(alert);
        let local = quinn::ConnectionError::TransportError(code.into());
        let remote = quinn::ConnectionError::ConnectionClosed(quinn::ConnectionClose {
            error_code: code,
            frame_type: None,
            reason: Vec::new().into(),
        });
        for error in [local, remote] {
            assert!(matches!(
                connection_error(error.clone()),
                LuminaError::Auth(_)
            ));
            assert!(matches!(
                control_read_error(quinn::ReadError::ConnectionLost(error.clone()).into()),
                LuminaError::Auth(_)
            ));
            assert!(matches!(
                control_write_error(quinn::WriteError::ConnectionLost(error)),
                LuminaError::Auth(_)
            ));
        }
    }
    let error = quinn::ConnectionError::TransportError(
        quinn::TransportErrorCode::PROTOCOL_VIOLATION.into(),
    );
    assert!(matches!(connection_error(error), LuminaError::Transport(_)));
}
