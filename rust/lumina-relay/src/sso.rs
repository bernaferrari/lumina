//! SSO / OpenID Connect Relying Party support.
//!
//! When the `RELAY_OIDC_*` env vars are set, the relay becomes an OIDC Relying
//! Party: enterprise users authenticate against their Identity Provider (Okta,
//! Azure AD, Google Workspace, Keycloak, …) and device ownership / connection
//! rights are tied to the verified identity. When the vars are unset, SSO is
//! fully disabled and the relay behaves exactly as before — no new network
//! calls, no new dependencies exercised at runtime.
//!
//! The flow is the standard OIDC Authorization Code flow:
//!
//! 1. `GET /v1/auth/sso/authorize` → the relay mints an opaque `state` + a
//!    random `nonce`, remembers them, and 302-redirects the browser to the IdP
//!    authorization endpoint.
//! 2. The IdP authenticates the user and redirects back to
//!    `GET /v1/auth/sso/callback?code=…&state=…`.
//! 3. The relay validates `state` (CSSF/CSRF binding), exchanges `code` for an
//!    access + ID token, verifies the ID-token signature against the IdP JWKS
//!    and its `nonce`/`iss`/`aud`/`exp` claims, then mints a short-lived opaque
//!    **relay token** that the browser uses for subsequent calls.
//! 4. `POST /v1/auth/sso/verify` accepts a client-supplied ID token (e.g. from a
//!    JS OIDC library that ran the flow itself), verifies it the same way, and
//!    mints a relay token. The client first fetches a single-use nonce from
//!    `POST /v1/auth/sso/nonce`, sends it to the IdP in its authorization
//!    request, and hands it back with the ID token; the token's `nonce` claim
//!    must match an unexpired, unused relay nonce. Device registration reuses
//!    the signature/`iss`/`aud`/`exp` verification to bind a device to an
//!    authenticated subject.
//!
//! The `openidconnect` crate drives discovery, the authorize-URL build, the code
//! exchange, and the cryptographic ID-token verification. Discovery (IdP
//! metadata + JWKS) is cached for [`DISCOVERY_TTL`] and rebuilt into a fresh
//! short-lived client per operation, so the crate's endpoint-set typestate never
//! has to be named in a stored field.

use std::str::FromStr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use base64::Engine;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use openidconnect::core::{CoreAuthenticationFlow, CoreClient, CoreIdToken, CoreProviderMetadata};
use openidconnect::{
    AuthorizationCode, ClientId, ClientSecret, CsrfToken, IssuerUrl, Nonce, OAuth2TokenResponse,
    RedirectUrl, Scope, TokenResponse,
};

/// How long a discovered provider document + JWKS is reused before refresh.
/// Real IdPs rotate signing keys; this bounds the staleness window.
const DISCOVERY_TTL: Duration = Duration::from_secs(15 * 60);
/// Relay tokens (opaque session credentials minted on successful SSO) live this
/// long before the viewer must re-authenticate.
const RELAY_TOKEN_TTL: Duration = Duration::from_secs(12 * 60 * 60);
/// `state`/`nonce` pairs from `/authorize` must be redeemed within this window.
const PENDING_TTL: Duration = Duration::from_secs(10 * 60);
/// Outstanding `/authorize` states kept at once; the oldest is dropped when a
/// new one would exceed it (the endpoint is unauthenticated).
pub const MAX_PENDING_AUTHORIZATIONS: usize = 4096;
/// Live relay tokens kept at once; the oldest is dropped beyond it.
pub const MAX_RELAY_TOKENS: usize = 16_384;
/// Outstanding `/verify` nonces kept at once; the oldest is dropped beyond
/// it. Each nonce is single use and expires after [`NONCE_TTL`].
pub const MAX_PENDING_NONCES: usize = 4096;
/// A `/verify` nonce must be redeemed within this window.
pub const NONCE_TTL: Duration = PENDING_TTL;

/// OIDC client configuration, loaded from env. `None` ⇒ SSO disabled.
#[derive(Clone, Debug)]
pub struct OidcConfig {
    pub issuer_url: String,
    pub client_id: String,
    pub client_secret: String,
    pub redirect_url: String,
}

impl OidcConfig {
    /// Read `RELAY_OIDC_ISSUER` / `RELAY_OIDC_CLIENT_ID` /
    /// `RELAY_OIDC_CLIENT_SECRET` / `RELAY_OIDC_REDIRECT_URL`. Returns `None`
    /// (SSO disabled) unless **all four** are present and non-empty, keeping
    /// the relay backward compatible when SSO is unconfigured.
    pub fn from_env() -> Option<Self> {
        Some(Self {
            issuer_url: env_nonempty("RELAY_OIDC_ISSUER")?,
            client_id: env_nonempty("RELAY_OIDC_CLIENT_ID")?,
            client_secret: env_nonempty("RELAY_OIDC_CLIENT_SECRET")?,
            redirect_url: env_nonempty("RELAY_OIDC_REDIRECT_URL")?,
        })
    }
}

fn env_nonempty(key: &str) -> Option<String> {
    std::env::var(key)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

/// Verified identity claims extracted from an OIDC ID token. `groups` is the
/// union of the IdP `groups` claim (Keycloak/Okta) and the Azure AD `roles`
/// claim, so group-based ACL works across providers.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct OidcClaims {
    pub subject: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub email: Option<String>,
    #[serde(default)]
    pub groups: Vec<String>,
}

/// Token bundle returned by the IdP token endpoint (for the callback flow).
#[derive(Clone, Debug, Serialize)]
pub struct OidcToken {
    pub access_token: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id_token: Option<String>,
    pub token_type: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expires_in: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub refresh_token: Option<String>,
}

/// Comma-separated `RELAY_SSO_REQUIRED_GROUPS` allowlist. When non-empty, only
/// viewers holding at least one of these groups may connect to an
/// enterprise-managed (SSO-linked) host.
pub fn required_groups_from_env() -> Vec<String> {
    std::env::var("RELAY_SSO_REQUIRED_GROUPS")
        .ok()
        .map(|s| {
            s.split(',')
                .map(|g| g.trim().to_string())
                .filter(|g| !g.is_empty())
                .collect()
        })
        .unwrap_or_default()
}

struct CachedDiscovery {
    metadata: CoreProviderMetadata,
    fetched_at: Instant,
}

/// A `state` + `nonce` pair minted at `/authorize`, redeemed at `/callback`.
struct PendingAuth {
    nonce: String,
    created: Instant,
}

/// An SSO-authenticated relay session: the relay token maps to the verified
/// identity (used for all subsequent API calls) plus its birth time for TTL.
struct RelayTokenEntry {
    claims: OidcClaims,
    created: Instant,
}

#[derive(Default)]
struct SsoSessions {
    /// `state` (from `/authorize`) → pending nonce + creation time.
    pending: std::collections::HashMap<String, PendingAuth>,
    /// relay token (opaque) → verified identity + creation time.
    tokens: std::collections::HashMap<String, RelayTokenEntry>,
    /// `/verify` nonce → issue time. Removed on first redemption.
    nonces: std::collections::HashMap<String, Instant>,
}

/// OIDC's transport seam keeps the relay on the current reqwest release.
/// The provider's client always disables redirects and bounds request time.
const MAX_OIDC_HTTP_BODY_BYTES: usize = 2 * 1024 * 1024;

#[derive(Clone)]
struct OidcHttpClient(reqwest::Client);

impl<'a> openidconnect::AsyncHttpClient<'a> for OidcHttpClient {
    type Error = openidconnect::HttpClientError<reqwest::Error>;
    type Future = std::pin::Pin<
        Box<
            dyn std::future::Future<Output = Result<openidconnect::HttpResponse, Self::Error>>
                + Send
                + 'a,
        >,
    >;

    fn call(&'a self, request: openidconnect::HttpRequest) -> Self::Future {
        Box::pin(async move {
            let response = self
                .0
                .execute(request.try_into().map_err(Box::new)?)
                .await
                .map_err(Box::new)?;
            let mut builder = openidconnect::http::Response::builder()
                .status(response.status())
                .version(response.version());
            for (name, value) in response.headers() {
                builder = builder.header(name, value);
            }
            if response
                .content_length()
                .is_some_and(|len| len > MAX_OIDC_HTTP_BODY_BYTES as u64)
            {
                return Err(openidconnect::HttpClientError::Other(
                    "OIDC HTTP response exceeded size limit".into(),
                ));
            }
            let mut response = response;
            let mut body = Vec::new();
            while let Some(chunk) = response.chunk().await.map_err(Box::new)? {
                if body.len().saturating_add(chunk.len()) > MAX_OIDC_HTTP_BODY_BYTES {
                    return Err(openidconnect::HttpClientError::Other(
                        "OIDC HTTP response exceeded size limit".into(),
                    ));
                }
                body.extend_from_slice(&chunk);
            }
            builder
                .body(body)
                .map_err(openidconnect::HttpClientError::Http)
        })
    }
}

/// Lazily-discovering OIDC Relying Party.
///
/// All mutable state (discovery cache, pending authorizations, minted relay
/// tokens) lives behind interior-locking `Arc<RwLock<…>>` so a single shared
/// [`OidcProvider`] can be cloned cheaply onto [`AppState`].
#[derive(Clone)]
pub struct OidcProvider {
    config: OidcConfig,
    http: OidcHttpClient,
    cache: Arc<RwLock<Option<CachedDiscovery>>>,
    sessions: Arc<RwLock<SsoSessions>>,
}

impl OidcProvider {
    pub fn new(config: OidcConfig) -> Result<Self, reqwest::Error> {
        // Redirects are disabled: every URL we hit (discovery doc, token
        // endpoint) comes from trusted operator configuration, so following
        // redirects would only widen the SSRF surface if an IdP URL is ever
        // misconfigured or hijacked.
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(15))
            .build()?;
        Ok(Self {
            config,
            http: OidcHttpClient(http),
            cache: Arc::new(RwLock::new(None)),
            sessions: Arc::new(RwLock::new(SsoSessions::default())),
        })
    }

    pub fn config(&self) -> &OidcConfig {
        &self.config
    }

    /// Cached discovery document, rediscovering on first use or after the TTL.
    async fn metadata(&self) -> Result<CoreProviderMetadata, String> {
        {
            let guard = self.cache.read();
            if let Some(c) = guard.as_ref()
                && c.fetched_at.elapsed() < DISCOVERY_TTL
            {
                return Ok(c.metadata.clone());
            }
        }
        let issuer = IssuerUrl::new(self.config.issuer_url.clone())
            .map_err(|e| format!("invalid OIDC issuer URL: {e}"))?;
        let metadata = CoreProviderMetadata::discover_async(issuer, &self.http)
            .await
            .map_err(|e| format!("OIDC discovery failed: {e}"))?;
        *self.cache.write() = Some(CachedDiscovery {
            metadata: metadata.clone(),
            fetched_at: Instant::now(),
        });
        Ok(metadata)
    }

    /// Build the IdP authorization URL (OIDC authorization-code flow) and
    /// register a fresh `state`/`nonce` so the upcoming callback can be bound
    /// back to this request. Returns the URL the browser should be sent to.
    pub async fn authorize_url(&self) -> Result<String, String> {
        let metadata = self.metadata().await?;
        let auth_uri = metadata.authorization_endpoint().clone();
        // `from_provider_metadata` returns a client whose endpoint markers are
        // all `EndpointNotSet`; `set_auth_uri` flips `HasAuthUrl` so
        // `authorize_url` is available. Built inline so the resulting typestate
        // never has to be named.
        let client = CoreClient::from_provider_metadata(
            metadata,
            ClientId::new(self.config.client_id.clone()),
            Some(ClientSecret::new(self.config.client_secret.clone())),
        )
        .set_auth_uri(auth_uri)
        .set_redirect_uri(
            RedirectUrl::new(self.config.redirect_url.clone())
                .map_err(|e| format!("invalid OIDC redirect URL: {e}"))?,
        );
        let (auth_url, state, nonce) = client
            .authorize_url(
                CoreAuthenticationFlow::AuthorizationCode,
                CsrfToken::new_random,
                Nonce::new_random,
            )
            .add_scope(Scope::new("email".to_string()))
            .add_scope(Scope::new("profile".to_string()))
            .add_scope(Scope::new("groups".to_string()))
            .url();
        // Require the same nonce that the provider received in the URL.
        self.sweep();
        insert_bounded(
            &mut self.sessions.write().pending,
            state.secret().to_string(),
            PendingAuth {
                nonce: nonce.secret().to_string(),
                created: Instant::now(),
            },
            MAX_PENDING_AUTHORIZATIONS,
            |pending| pending.created,
        );
        Ok(auth_url.to_string())
    }

    /// Redeem an IdP callback: validate `state`, exchange `code`, verify the ID
    /// token (signature + iss/aud/exp + nonce), and mint a relay token bound to
    /// the verified identity. Returns the raw IdP token bundle, the claims, and
    /// the relay token to hand to the browser.
    pub async fn exchange_code(
        &self,
        code: String,
        state: String,
    ) -> Result<(OidcToken, OidcClaims, String), String> {
        let nonce = {
            let mut sessions = self.sessions.write();
            match sessions.pending.remove(&state) {
                Some(p) if p.created.elapsed() < PENDING_TTL => p.nonce,
                _ => return Err("invalid or expired SSO state".into()),
            }
        };
        let metadata = self.metadata().await?;
        let token_uri = metadata
            .token_endpoint()
            .cloned()
            .ok_or_else(|| "IdP discovery has no token endpoint".to_string())?;
        let client = CoreClient::from_provider_metadata(
            metadata,
            ClientId::new(self.config.client_id.clone()),
            Some(ClientSecret::new(self.config.client_secret.clone())),
        )
        .set_token_uri(token_uri)
        .set_redirect_uri(
            RedirectUrl::new(self.config.redirect_url.clone())
                .map_err(|e| format!("invalid OIDC redirect URL: {e}"))?,
        );
        let token_response = client
            .exchange_code(AuthorizationCode::new(code))
            .request_async(&self.http)
            .await
            .map_err(|e| format!("OIDC code exchange failed: {e}"))?;
        let id_token_raw = token_response.id_token().map(|t| t.to_string());
        let id_token = token_response
            .id_token()
            .ok_or_else(|| "IdP did not return an ID token".to_string())?;
        let verifier = client.id_token_verifier();
        let expected_nonce = Nonce::new(nonce);
        let verified = id_token
            .claims(&verifier, &expected_nonce)
            .map_err(|e| format!("ID token verification failed: {e}"))?;
        let claims = claims_from_verified(verified, id_token_raw.as_deref());
        let relay_token = self.mint(&claims);
        let bundle = OidcToken {
            access_token: token_response.access_token().secret().to_string(),
            id_token: id_token_raw,
            token_type: format!("{:?}", token_response.token_type()),
            expires_in: token_response.expires_in().map(|d| d.as_secs()),
            refresh_token: token_response
                .refresh_token()
                .map(|t| t.secret().to_string()),
        };
        Ok((bundle, claims, relay_token))
    }

    /// Verify a client-supplied raw ID token for device registration and the
    /// connect-time SSO fallback. There is no relay-issued nonce on these
    /// paths, so nonce verification is skipped — the signature, `iss`, `aud`,
    /// and `exp` are still fully enforced. The `/verify` login flow uses
    /// [`OidcProvider::verify_and_mint`], which does bind a nonce.
    pub async fn verify_token(&self, token: String) -> Result<OidcClaims, String> {
        self.verify_id_token(token, skip_nonce).await
    }

    /// Issue a single-use nonce for a client-driven OIDC flow. The client
    /// passes it to the IdP's authorization request and back to
    /// [`OidcProvider::verify_and_mint`] within [`NONCE_TTL`].
    pub fn issue_nonce(&self) -> String {
        let nonce = Nonce::new_random().secret().to_string();
        self.sweep();
        insert_bounded(
            &mut self.sessions.write().nonces,
            nonce.clone(),
            Instant::now(),
            MAX_PENDING_NONCES,
            |issued| *issued,
        );
        nonce
    }

    /// Consume a relay-issued nonce: `true` exactly once per issued nonce, and
    /// only within [`NONCE_TTL`].
    pub fn take_nonce(&self, nonce: &str) -> bool {
        self.sessions
            .write()
            .nonces
            .remove(nonce)
            .is_some_and(|issued| issued.elapsed() < NONCE_TTL)
    }

    /// Verify a client-supplied ID token bound to a relay-issued nonce AND
    /// mint a relay token (the `/verify` login flow). The nonce is consumed
    /// before verification, so it is single use even when verification fails;
    /// the token's `nonce` claim must equal it, on top of the signature,
    /// `iss`, `aud` and `exp` checks.
    pub async fn verify_and_mint(
        &self,
        token: String,
        nonce: &str,
    ) -> Result<(OidcClaims, String), SsoVerifyError> {
        if !self.take_nonce(nonce) {
            return Err(SsoVerifyError::Nonce);
        }
        let expected = Nonce::new(nonce.to_string());
        let claims = self
            .verify_id_token(token, &expected)
            .await
            .map_err(SsoVerifyError::Token)?;
        let relay_token = self.mint(&claims);
        Ok((claims, relay_token))
    }

    /// Signature/`iss`/`aud`/`exp` verification plus the given nonce rule
    /// (`&Nonce` requires the claim to be present and equal).
    async fn verify_id_token(
        &self,
        token: String,
        nonce: impl openidconnect::NonceVerifier,
    ) -> Result<OidcClaims, String> {
        let metadata = self.metadata().await?;
        let client = CoreClient::from_provider_metadata(
            metadata,
            ClientId::new(self.config.client_id.clone()),
            Some(ClientSecret::new(self.config.client_secret.clone())),
        )
        .set_redirect_uri(
            RedirectUrl::new(self.config.redirect_url.clone())
                .map_err(|e| format!("invalid OIDC redirect URL: {e}"))?,
        );
        let id_token =
            CoreIdToken::from_str(&token).map_err(|e| format!("malformed ID token: {e}"))?;
        let verifier = client.id_token_verifier();
        let verified = id_token
            .claims(&verifier, nonce)
            .map_err(|e| format!("ID token verification failed: {e}"))?;
        Ok(claims_from_verified(verified, Some(&token)))
    }

    /// Test hook: install a discovery document so verification runs without
    /// a network round-trip to an IdP.
    #[doc(hidden)]
    pub fn install_discovery_for_tests(&self, metadata: Value) {
        *self.cache.write() = Some(CachedDiscovery {
            metadata: serde_json::from_value(metadata).expect("provider metadata"),
            fetched_at: Instant::now(),
        });
    }

    /// Resolve an opaque relay token to its verified identity, or `None` if it
    /// is unknown / expired. Used to authorize viewer API calls.
    pub fn resolve_relay_token(&self, token: &str) -> Option<OidcClaims> {
        if token.is_empty() {
            return None;
        }
        {
            let sessions = self.sessions.read();
            let entry = sessions.tokens.get(token)?;
            if entry.created.elapsed() <= RELAY_TOKEN_TTL {
                return Some(entry.claims.clone());
            }
        }
        let mut sessions = self.sessions.write();
        let entry = sessions.tokens.get(token)?;
        if entry.created.elapsed() > RELAY_TOKEN_TTL {
            sessions.tokens.remove(token);
            return None;
        }
        Some(entry.claims.clone())
    }

    /// Mint an opaque relay token bound to `claims`.
    fn mint(&self, claims: &OidcClaims) -> String {
        let token = uuid::Uuid::new_v4().to_string();
        self.sweep();
        insert_bounded(
            &mut self.sessions.write().tokens,
            token.clone(),
            RelayTokenEntry {
                claims: claims.clone(),
                created: Instant::now(),
            },
            MAX_RELAY_TOKENS,
            |entry| entry.created,
        );
        token
    }

    /// Drop expired pending states and relay tokens (lazy GC on each mutation).
    fn sweep(&self) {
        let mut sessions = self.sessions.write();
        sessions
            .pending
            .retain(|_, p| p.created.elapsed() < PENDING_TTL);
        sessions
            .tokens
            .retain(|_, e| e.created.elapsed() < RELAY_TOKEN_TTL);
        sessions
            .nonces
            .retain(|_, issued| issued.elapsed() < NONCE_TTL);
    }

    /// Discovery-derived config for the web viewer's login button
    /// (`GET /v1/auth/sso/config`).
    pub async fn client_config(&self) -> Value {
        let issuer_known = self.metadata().await.is_ok();
        json!({
            "enabled": true,
            "issuer": self.config.issuer_url,
            "clientId": self.config.client_id,
            "authorizeUrl": "/v1/auth/sso/authorize",
            "nonceUrl": "/v1/auth/sso/nonce",
            "discovered": issuer_known,
        })
    }
}

/// Why `/verify` refused an ID token.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SsoVerifyError {
    /// The nonce was never issued by this relay, already used, or expired.
    Nonce,
    /// The ID token failed signature/claim verification (including a
    /// `nonce` claim that does not match).
    Token(String),
}

/// Insert into a TTL map that must stay below `cap` entries: when full, the
/// oldest entry (by `created`) is dropped first. Callers sweep expired
/// entries before inserting, so eviction only bites under a flood.
fn insert_bounded<V>(
    map: &mut std::collections::HashMap<String, V>,
    key: String,
    value: V,
    cap: usize,
    created: impl Fn(&V) -> Instant,
) {
    while map.len() >= cap {
        let Some(oldest) = map
            .iter()
            .min_by_key(|(_, entry)| created(entry))
            .map(|(key, _)| key.clone())
        else {
            break;
        };
        map.remove(&oldest);
    }
    map.insert(key, value);
}

/// Nonce verifier that accepts any nonce (used for client-supplied ID tokens
/// where the relay did not originate the flow).
fn skip_nonce(_: Option<&Nonce>) -> Result<(), String> {
    Ok(())
}

/// Extract [`OidcClaims`] from a verified `openidconnect` claims object,
/// merging the `groups` (Keycloak/Okta) and `roles` (Azure AD) claims pulled
/// from the raw JWT payload so the result is provider-agnostic.
fn claims_from_verified(
    verified: &openidconnect::IdTokenClaims<
        openidconnect::EmptyAdditionalClaims,
        openidconnect::core::CoreGenderClaim,
    >,
    raw: Option<&str>,
) -> OidcClaims {
    let subject = verified.subject().to_string();
    let email = verified.email().map(|e| e.as_str().to_string());
    let (mut groups, has_groups_field) = match raw {
        Some(token) => extract_groups(token).unwrap_or_default(),
        None => (Vec::new(), false),
    };
    // Fall back to the verified `groups` accessor if the raw claim was absent.
    if !has_groups_field {
        // Best-effort: nothing further available from the typed claims; groups
        // already came from the raw payload decode above when present.
        let _ = &mut groups;
    }
    groups.sort();
    groups.dedup();
    OidcClaims {
        subject,
        email,
        groups,
    }
}

/// Decode a JWT payload (without signature verification — only call this AFTER
/// the crate has verified the signature) and pull out `groups`/`roles`. Returns
/// the list plus a flag telling whether a `groups`/`roles` field was present.
fn extract_groups(token: &str) -> Option<(Vec<String>, bool)> {
    let payload = token.split('.').nth(1)?;
    let json = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(payload)
        .or_else(|_| base64::engine::general_purpose::STANDARD_NO_PAD.decode(payload))
        .ok()?;
    let value: Value = serde_json::from_slice(&json).ok()?;
    let mut groups = Vec::new();
    let mut present = false;
    for key in ["groups", "roles"] {
        if let Some(arr) = value.get(key).and_then(|v| v.as_array()) {
            present = true;
            for g in arr {
                if let Some(s) = g.as_str() {
                    groups.push(s.to_string());
                }
            }
        } else if let Some(s) = value.get(key).and_then(|v| v.as_str()) {
            present = true;
            groups.push(s.to_string());
        }
    }
    Some((groups, present))
}

/// Group-based access control: does `viewer_groups` intersect `allowed`?
/// Pure (no provider state) so it can be unit-tested deterministically.
pub fn groups_allow_access(viewer_groups: &[String], allowed: &[String]) -> bool {
    if allowed.is_empty() {
        return true; // No allowlist configured ⇒ any authenticated viewer.
    }
    viewer_groups.iter().any(|g| allowed.contains(g))
}

#[cfg(test)]
include!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/tests/support/environment.rs"
));

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn oidc_transport_preserves_post_and_does_not_follow_redirects() {
        use openidconnect::AsyncHttpClient;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let app = axum::Router::new().route(
            "/token",
            axum::routing::post(|headers: axum::http::HeaderMap, body: String| async move {
                assert_eq!(headers["content-type"], "application/x-www-form-urlencoded");
                assert_eq!(body, "code=fixture&grant_type=authorization_code");
                (
                    axum::http::StatusCode::TEMPORARY_REDIRECT,
                    [
                        ("location", "/must-not-follow"),
                        ("x-oidc-fixture", "preserved"),
                    ],
                    "fixture-response",
                )
            }),
        );
        let server = tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        let provider = OidcProvider::new(OidcConfig {
            issuer_url: "https://idp.example.com".into(),
            client_id: "client".into(),
            client_secret: "test-secret".into(),
            redirect_url: "https://relay.example.com/callback".into(),
        })
        .unwrap();
        let request = openidconnect::http::Request::builder()
            .uri(format!("http://{address}/token"))
            .method("POST")
            .header("content-type", "application/x-www-form-urlencoded")
            .body(b"code=fixture&grant_type=authorization_code".to_vec())
            .unwrap();
        let response = provider.http.call(request).await.unwrap();
        server.abort();
        assert_eq!(
            response.status(),
            openidconnect::http::StatusCode::TEMPORARY_REDIRECT
        );
        assert_eq!(response.headers()["x-oidc-fixture"], "preserved");
        assert_eq!(response.body(), b"fixture-response");
    }

    #[tokio::test]
    async fn authorization_stores_the_nonce_sent_to_the_provider() {
        let provider = OidcProvider::new(OidcConfig {
            issuer_url: "https://idp.example.com".into(),
            client_id: "client".into(),
            client_secret: "test-secret".into(),
            redirect_url: "https://relay.example.com/v1/auth/sso/callback".into(),
        })
        .unwrap();
        *provider.cache.write() = Some(CachedDiscovery {
            metadata: serde_json::from_value(json!({
                "issuer": "https://idp.example.com",
                "authorization_endpoint": "https://idp.example.com/authorize",
                "token_endpoint": "https://idp.example.com/token",
                "jwks_uri": "https://idp.example.com/jwks",
                "response_types_supported": ["code"],
                "subject_types_supported": ["public"],
                "id_token_signing_alg_values_supported": ["RS256"]
            }))
            .unwrap(),
            fetched_at: Instant::now(),
        });
        let url = reqwest::Url::parse(&provider.authorize_url().await.unwrap()).unwrap();
        let query: std::collections::HashMap<_, _> = url.query_pairs().into_owned().collect();
        let sessions = provider.sessions.read();
        let pending = sessions.pending.get(query.get("state").unwrap()).unwrap();
        assert_eq!(&pending.nonce, query.get("nonce").unwrap());
    }

    #[test]
    fn required_groups_parse() {
        if isolated_environment(&[("RELAY_SSO_REQUIRED_GROUPS", Some("admins, dev , ,ops"))]) {
            return;
        }
        let g = required_groups_from_env();
        assert_eq!(g, vec!["admins", "dev", "ops"]);
    }

    #[test]
    fn missing_required_groups_are_empty() {
        if isolated_environment(&[("RELAY_SSO_REQUIRED_GROUPS", None)]) {
            return;
        }
        assert!(required_groups_from_env().is_empty());
    }

    #[test]
    fn group_acl_matching() {
        let viewer = vec!["dev".to_string(), "ops".to_string()];
        assert!(groups_allow_access(
            &viewer,
            &["admins".into(), "dev".into()]
        ));
        assert!(!groups_allow_access(
            &viewer,
            &["admins".into(), "finance".into()]
        ));
        // Empty allowlist ⇒ open to any authenticated viewer.
        assert!(groups_allow_access(&viewer, &[]));
        assert!(groups_allow_access(&[], &[]));
    }

    #[test]
    fn extract_groups_from_payload() {
        // Header.payload.sig — payload is a JSON object with groups + roles.
        let payload = serde_json::json!({
            "sub": "u1",
            "email": "a@b.com",
            "groups": ["admins", "devs"],
            "roles": ["Viewer"]
        });
        let payload_b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .encode(serde_json::to_string(&payload).unwrap());
        let token = format!("hdr.{payload_b64}.sig");
        let (groups, present) = extract_groups(&token).unwrap();
        assert!(present);
        assert!(groups.contains(&"admins".to_string()));
        assert!(groups.contains(&"Viewer".to_string()));
    }

    #[test]
    fn verify_nonces_are_single_use_and_expire() {
        let provider = OidcProvider::new(OidcConfig {
            issuer_url: "https://idp.example.com".into(),
            client_id: "c".into(),
            client_secret: "s".into(),
            redirect_url: "https://relay.example.com/v1/auth/sso/callback".into(),
        })
        .unwrap();
        let nonce = provider.issue_nonce();
        assert!(nonce.len() >= 22, "nonces carry at least 128 random bits");
        assert_ne!(provider.issue_nonce(), nonce);
        assert!(provider.take_nonce(&nonce));
        assert!(!provider.take_nonce(&nonce), "single use");
        assert!(!provider.take_nonce("never-issued"));
        let stale = provider.issue_nonce();
        if let Some(issued) = Instant::now().checked_sub(NONCE_TTL + Duration::from_secs(1)) {
            provider
                .sessions
                .write()
                .nonces
                .insert(stale.clone(), issued);
            assert!(!provider.take_nonce(&stale), "expired nonces are refused");
        }
        for _ in 0..MAX_PENDING_NONCES + 10 {
            provider.issue_nonce();
        }
        assert!(provider.sessions.read().nonces.len() <= MAX_PENDING_NONCES);
    }

    #[test]
    fn bounded_maps_drop_their_oldest_entry_when_full() {
        let mut map = std::collections::HashMap::new();
        let start = Instant::now();
        for index in 0..5u64 {
            insert_bounded(
                &mut map,
                format!("k{index}"),
                start + Duration::from_secs(index),
                3,
                |created| *created,
            );
            assert!(map.len() <= 3);
        }
        let mut keys: Vec<_> = map.keys().cloned().collect();
        keys.sort();
        assert_eq!(keys, ["k2", "k3", "k4"]);
    }

    #[test]
    fn relay_token_roundtrip_and_ttl() {
        let provider = OidcProvider::new(OidcConfig {
            issuer_url: "https://idp.example.com".into(),
            client_id: "c".into(),
            client_secret: "s".into(),
            redirect_url: "https://relay.example.com/v1/auth/sso/callback".into(),
        })
        .unwrap();
        let claims = OidcClaims {
            subject: "sub1".into(),
            email: Some("u@x.com".into()),
            groups: vec!["dev".into()],
        };
        let tok = provider.mint(&claims);
        assert_eq!(provider.resolve_relay_token(&tok), Some(claims.clone()));
        assert!(provider.resolve_relay_token("bogus").is_none());
        assert!(provider.resolve_relay_token("").is_none());
    }

    #[test]
    fn config_requires_all_four_vars() {
        if isolated_environment(&[("RELAY_OIDC_ISSUER", None)]) {
            return;
        }
        assert!(OidcConfig::from_env().is_none());
    }

    #[test]
    fn relay_tokens_resolve_and_expire_cleanly() {
        let provider = OidcProvider::new(OidcConfig {
            issuer_url: "https://idp.example.com".into(),
            client_id: "client".into(),
            client_secret: "test-secret".into(),
            redirect_url: "https://relay.example.com/callback".into(),
        })
        .unwrap();
        let claims = OidcClaims {
            subject: "subject".into(),
            email: Some("viewer@example.com".into()),
            groups: vec![],
        };
        let token = provider.mint(&claims);
        assert_eq!(provider.resolve_relay_token(&token), Some(claims));
        assert!(provider.resolve_relay_token("unknown").is_none());
        if let Some(old) = Instant::now().checked_sub(RELAY_TOKEN_TTL + Duration::from_secs(1)) {
            provider
                .sessions
                .write()
                .tokens
                .get_mut(&token)
                .unwrap()
                .created = old;
        }
        assert!(provider.resolve_relay_token(&token).is_none());
        assert!(!provider.sessions.read().tokens.contains_key(&token));
    }

    #[tokio::test]
    async fn oidc_transport_rejects_oversized_response_body() {
        use openidconnect::AsyncHttpClient;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let app = axum::Router::new().route(
            "/big",
            axum::routing::get(|| async move { vec![b'x'; MAX_OIDC_HTTP_BODY_BYTES + 1] }),
        );
        let server = tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        let provider = OidcProvider::new(OidcConfig {
            issuer_url: "https://idp.example.com".into(),
            client_id: "client".into(),
            client_secret: "test-secret".into(),
            redirect_url: "https://relay.example.com/callback".into(),
        })
        .unwrap();
        let request = openidconnect::http::Request::builder()
            .uri(format!("http://{address}/big"))
            .method("GET")
            .body(Vec::new())
            .unwrap();
        assert!(provider.http.call(request).await.is_err());
        server.abort();
    }
}
