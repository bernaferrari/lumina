use super::*;
use std::collections::HashSet;
use std::time::{Duration, Instant};

/// Immutable local authority. Routing fields can select a grant, never create one.
#[derive(Clone)]
pub(crate) struct HostGrantSnapshot {
    pub(crate) id: String,
    pub(crate) credential: Vec<u8>,
    pub(crate) deadline: Instant,
    permissions: Arc<HashSet<String>>,
    pub(super) stop: Arc<HostLifetime>,
}

impl HostGrantSnapshot {
    pub(crate) fn allows(&self, scope: &str) -> bool {
        self.permissions.contains(scope)
    }
    pub(crate) async fn cancelled(&self) {
        tokio::select! {
            _ = self.stop.cancelled() => {},
            _ = tokio::time::sleep_until(tokio::time::Instant::from_std(self.deadline)) => {},
        }
    }
}

#[derive(Default)]
pub(super) struct HostLifetime {
    pub(super) stopped: AtomicBool,
    wake: tokio::sync::Notify,
    #[cfg(test)]
    pub(super) listener_runtime: std::sync::OnceLock<std::sync::Weak<tokio::runtime::Runtime>>,
    #[cfg(test)]
    pub(super) accepted: std::sync::atomic::AtomicUsize,
    #[cfg(test)]
    pub(super) setup_closed: std::sync::atomic::AtomicUsize,
    #[cfg(test)]
    pub(super) accept_cancelled: AtomicBool,
    #[cfg(test)]
    pub(super) listener_ended: AtomicBool,
}

impl HostLifetime {
    pub(super) fn stop(&self) {
        self.stopped.store(true, Ordering::SeqCst);
        self.wake.notify_waiters();
    }
    pub(super) async fn cancelled(&self) {
        let notified = self.wake.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if self.stopped.load(Ordering::SeqCst) {
            return;
        }
        notified.await;
    }
}

#[cfg(any(test, feature = "webrtc"))]
pub(crate) fn resolve_host_grant(grant_id: &str) -> Result<HostGrantSnapshot, LuminaFfiError> {
    current_host_grant()
        .filter(|grant| grant.id == grant_id)
        .ok_or(LuminaFfiError::AuthFailed)
}

/// The running listener's identity, which also signs relay handshakes. The
/// invitation's certificate is this identity's certificate.
#[cfg(feature = "webrtc")]
pub(crate) fn host_identity() -> Option<Arc<lumina_transport::HostIdentity>> {
    let state = HOST.lock();
    state
        .running
        .load(Ordering::SeqCst)
        .then(|| state.host_identity.clone())
        .flatten()
}

pub(crate) fn host_grant_is_current(grant: &HostGrantSnapshot) -> bool {
    let state = HOST.lock();
    state.running.load(Ordering::SeqCst)
        && !grant.stop.stopped.load(Ordering::SeqCst)
        && Instant::now() < grant.deadline
        && state
            .host_grant
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(&current.stop, &grant.stop))
}

pub(super) fn current_host_grant() -> Option<HostGrantSnapshot> {
    let state = HOST.lock();
    if !state.running.load(Ordering::SeqCst) {
        return None;
    }
    state
        .host_grant
        .as_ref()
        .filter(|grant| {
            !grant.stop.stopped.load(Ordering::SeqCst) && Instant::now() < grant.deadline
        })
        .cloned()
}

fn random_hex() -> Result<String, LuminaFfiError> {
    Ok(lumina_crypto::random_session_salt()?
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect())
}

pub(super) fn revoke_grant_locked(state: &mut HostEngineState) {
    if let Some(grant) = state.host_grant.take() {
        grant.stop.stop();
    }
    if let Some(session) = state.session.take() {
        session.lifetime.stop();
        session.connection.close_authentication_failed();
    }
    *HOST_AUDIO_TX.lock() = None;
}

#[uniffi::export]
pub fn create_host_invitation(
    lifetime_seconds: u32,
    permissions: Vec<String>,
) -> Result<String, LuminaFfiError> {
    use base64::Engine as _;
    if !(1..=3600).contains(&lifetime_seconds) || permissions.is_empty() || permissions.len() > 4 {
        return Err(LuminaFfiError::InvalidInput(
            "Choose an invitation lifetime and explicit permissions.".into(),
        ));
    }
    let scopes: HashSet<String> = permissions
        .into_iter()
        .map(|scope| scope.to_ascii_lowercase())
        .collect();
    if !scopes.contains("view")
        || scopes.iter().any(|scope| {
            !matches!(
                scope.as_str(),
                "view" | "input" | "clipboard" | "file_transfer"
            )
        })
    {
        return Err(LuminaFfiError::InvalidInput(
            "Unsupported invitation permissions.".into(),
        ));
    }
    let credential = random_hex()?;
    let id = random_hex()?;
    let duration = Duration::from_secs(u64::from(lifetime_seconds));
    let expires_at = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?
        .as_millis()
        .checked_add(duration.as_millis())
        .and_then(|value| u64::try_from(value).ok())
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let mut state = HOST.lock();
    if !state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    if state.video_ready.is_none() {
        return Err(LuminaFfiError::NegotiationFailed(
            "Screen sharing isn't ready. Start a supported screen encoder.".into(),
        ));
    }
    let certificate = state
        .host_certificate
        .clone()
        .ok_or(LuminaFfiError::NotInitialized)?;
    revoke_grant_locked(&mut state);
    state.host_grant = Some(HostGrantSnapshot {
        id,
        credential: credential.as_bytes().to_vec(),
        deadline: Instant::now() + duration,
        permissions: Arc::new(scopes.clone()),
        stop: Arc::new(HostLifetime::default()),
    });
    let mut scopes: Vec<_> = scopes.into_iter().collect();
    scopes.sort();
    Ok(serde_json::json!({
        "deviceId": "owner-invitation", "credential": credential,
        "certificate": base64::engine::general_purpose::STANDARD.encode(certificate),
        "permissions": scopes, "expiresAtEpochMs": expires_at,
    })
    .to_string())
}

#[uniffi::export]
pub fn host_relay_authorization(session_token: String) -> Result<String, LuminaFfiError> {
    if session_token.is_empty() || session_token.len() > 4096 {
        return Err(LuminaFfiError::InvalidInput(
            "Invalid session token.".into(),
        ));
    }
    let grant = current_host_grant().ok_or(LuminaFfiError::AuthFailed)?;
    Ok(serde_json::json!({"luminaHostAuth": 2, "sessionToken": session_token, "grantId": grant.id}).to_string())
}

#[uniffi::export]
pub fn revoke_host_invitation() -> Result<(), LuminaFfiError> {
    revoke_grant_locked(&mut HOST.lock());
    Ok(())
}
