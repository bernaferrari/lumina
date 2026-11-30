//! RFB negotiation ends before a frame buffer or an input queue exists.
use std::io::{Read, Write};

use lumina_core::error::{LuminaError, Result};

use crate::auth::encrypt_challenge;
use crate::auth_ard::{SECURITY_ARD, authenticate_ard};
use crate::protocol::{
    RFB_VERSION, SECURITY_NONE, SECURITY_VNC_AUTH, ServerInfo, VncAuthMode, VncConnectOptions,
    parse_server_init,
};
use crate::tls_stream::TlsVncStream;
use crate::transport::VncTransport;
use crate::vencrypt::{CertificateAuth, SECURITY_VENCRYPT, negotiate_vencrypt};

pub(crate) const MAX_TEXT_BYTES: usize = 64 * 1024 * 1024;
const MAX_HANDSHAKE_TEXT_BYTES: usize = 64 * 1024;

pub(crate) struct OpenedVnc {
    pub(crate) stream: VncTransport,
    pub(crate) server: ServerInfo,
    pub(crate) peer_fingerprint: Option<String>,
}

struct RfbHandshake<'a> {
    stream: VncTransport,
    tls_host: &'a str,
    peer_fingerprint: Option<String>,
}

pub(crate) fn open_rfb(stream: VncTransport, options: &VncConnectOptions) -> Result<OpenedVnc> {
    let endpoint = &options.endpoint;
    let mut handshake = RfbHandshake {
        stream,
        tls_host: &endpoint.host,
        peer_fingerprint: None,
    };
    let password = options.password.as_deref().or(endpoint.password.as_deref());
    handshake.exchange_protocol_version()?;
    handshake = handshake.negotiate_security(
        password,
        options.username.as_deref(),
        options.auth_mode,
        options.use_tls,
        options.pinned_fingerprint.as_deref(),
    )?;
    handshake
        .stream
        .write_all(&[1])
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let mut init = [0u8; 24];
    handshake.read_fully(&mut init)?;
    let name_length = crate::protocol::read_u32_be(&init, 20) as usize;
    if name_length > MAX_HANDSHAKE_TEXT_BYTES {
        return Err(LuminaError::Other(format!(
            "server name length {name_length} exceeds limit"
        )));
    }
    let mut name_bytes = vec![0u8; name_length];
    handshake.read_fully(&mut name_bytes)?;
    let mut payload = init.to_vec();
    payload.extend_from_slice(&name_bytes);
    let server = parse_server_init(&payload)?;
    Ok(OpenedVnc {
        stream: handshake.stream,
        server,
        peer_fingerprint: handshake.peer_fingerprint,
    })
}

impl RfbHandshake<'_> {
    fn read_fully(&mut self, buffer: &mut [u8]) -> Result<()> {
        self.stream
            .read_exact(buffer)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }
    fn exchange_protocol_version(&mut self) -> Result<()> {
        let mut server_version = [0u8; 12];
        self.read_fully(&mut server_version)?;
        let version = String::from_utf8_lossy(&server_version);
        if !version.starts_with("RFB ") {
            return Err(LuminaError::Other(format!(
                "invalid RFB version: {version}"
            )));
        }
        self.stream
            .write_all(RFB_VERSION.as_bytes())
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    fn negotiate_security(
        mut self,
        password: Option<&str>,
        username: Option<&str>,
        auth_mode: VncAuthMode,
        use_tls: bool,
        pinned_fingerprint: Option<&str>,
    ) -> Result<Self> {
        let mut count_buf = [0u8; 1];
        self.read_fully(&mut count_buf)?;
        let count = count_buf[0] as usize;
        if count == 0 {
            return Err(LuminaError::Other(
                "server rejected all security types".into(),
            ));
        }
        let mut types = vec![0u8; count];
        self.read_fully(&mut types)?;
        let selected = pick_security_type(
            &types,
            auth_mode,
            username,
            password,
            use_tls || pinned_fingerprint.is_some(),
        )?;
        self.stream
            .write_all(&[selected])
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        match selected {
            SECURITY_VENCRYPT => {
                let methods = match (auth_mode, username.is_some(), password.is_some()) {
                    (VncAuthMode::None, _, _) => &[CertificateAuth::None][..],
                    (VncAuthMode::VncPassword, _, _) => &[CertificateAuth::VncPassword],
                    (VncAuthMode::Auto, true, true) => &[
                        CertificateAuth::UsernamePassword,
                        CertificateAuth::VncPassword,
                        CertificateAuth::None,
                    ],
                    (VncAuthMode::Auto, _, true) => {
                        &[CertificateAuth::VncPassword, CertificateAuth::None]
                    }
                    (VncAuthMode::Auto, _, _) => &[CertificateAuth::None],
                    (VncAuthMode::MacosLogin, _, _) => &[],
                };
                let method = negotiate_vencrypt(&mut self.stream, methods)?;
                self = self.upgrade_stream_to_tls(pinned_fingerprint)?;
                match method {
                    CertificateAuth::None => self.verify_security_result(),
                    CertificateAuth::VncPassword => self.authenticate_vnc_password(password),
                    CertificateAuth::UsernamePassword => {
                        let username = username.unwrap_or_default().as_bytes();
                        let password = password.unwrap_or_default().as_bytes();
                        let user_len = u32::try_from(username.len())
                            .map_err(|_| LuminaError::Config("VNC username is too long".into()))?;
                        let pass_len = u32::try_from(password.len())
                            .map_err(|_| LuminaError::Config("VNC password is too long".into()))?;
                        self.stream.write_all(&user_len.to_be_bytes())?;
                        self.stream.write_all(&pass_len.to_be_bytes())?;
                        self.stream.write_all(username)?;
                        self.stream.write_all(password)?;
                        self.stream.flush()?;
                        self.verify_security_result()
                    }
                }
            }
            SECURITY_NONE => self.verify_security_result(),
            SECURITY_VNC_AUTH => self.authenticate_vnc_password(password),
            SECURITY_ARD => {
                authenticate_ard(
                    &mut self.stream,
                    username.unwrap_or(""),
                    password.unwrap_or(""),
                )?;
                self.verify_security_result()
            }
            other => Err(LuminaError::Other(format!(
                "unsupported security type {other}"
            ))),
        }?;
        Ok(self)
    }

    fn authenticate_vnc_password(&mut self, password: Option<&str>) -> Result<()> {
        let mut challenge = [0u8; 16];
        self.read_fully(&mut challenge)?;
        let response = encrypt_challenge(password.unwrap_or_default(), &challenge)?;
        self.stream.write_all(&response)?;
        self.stream.flush()?;
        self.verify_security_result()
    }

    fn upgrade_stream_to_tls(mut self, pinned_fingerprint: Option<&str>) -> Result<Self> {
        self.stream = match self.stream {
            VncTransport::Tcp(stream) => VncTransport::Tls(TlsVncStream::connect_with_fingerprint(
                self.tls_host,
                stream,
                pinned_fingerprint,
            )?),
            #[cfg(feature = "ssh-tunnel")]
            VncTransport::Ssh(tunnel) => VncTransport::Tls(TlsVncStream::connect_with_fingerprint(
                self.tls_host,
                tunnel,
                pinned_fingerprint,
            )?),
            VncTransport::Tls(tls) => VncTransport::Tls(tls),
            #[cfg(feature = "fuzzing")]
            VncTransport::Memory(_) => {
                return Err(LuminaError::Transport(
                    "TLS is not available on an in-memory stream".into(),
                ));
            }
        };
        if let VncTransport::Tls(tls) = &self.stream {
            self.peer_fingerprint = tls.peer_fingerprint();
        }
        Ok(self)
    }

    fn verify_security_result(&mut self) -> Result<()> {
        let mut result = [0u8; 4];
        self.read_fully(&mut result)?;
        let status = crate::protocol::read_u32_be(&result, 0);
        if status != 0 {
            let reason = self.read_security_reason()?;
            // The server checked the credentials and said no: a sign-in failure, so the
            // viewer asks again rather than retrying the same credentials.
            return Err(LuminaError::Auth(format!(
                "VNC authentication failed: {reason}"
            )));
        }
        Ok(())
    }

    fn read_security_reason(&mut self) -> Result<String> {
        let mut len_buf = [0u8; 4];
        self.read_fully(&mut len_buf)?;
        let length = crate::protocol::read_u32_be(&len_buf, 0) as usize;
        if length == 0 {
            return Ok("unknown".to_string());
        }
        if length > MAX_HANDSHAKE_TEXT_BYTES {
            return Err(LuminaError::Other(format!(
                "security reason length {length} exceeds limit"
            )));
        }
        let mut bytes = vec![0u8; length];
        self.read_fully(&mut bytes)?;
        Ok(String::from_utf8_lossy(&bytes).to_string())
    }
}

pub(crate) fn pick_security_type(
    types: &[u8],
    auth_mode: VncAuthMode,
    username: Option<&str>,
    password: Option<&str>,
    use_tls: bool,
) -> Result<u8> {
    let has_vencrypt = types.contains(&SECURITY_VENCRYPT);
    let has_ard = types.contains(&SECURITY_ARD);
    let has_vnc = types.contains(&SECURITY_VNC_AUTH);
    let has_none = types.contains(&SECURITY_NONE);
    if use_tls {
        return if has_vencrypt {
            Ok(SECURITY_VENCRYPT)
        } else {
            Err(LuminaError::Config(
                "This VNC server does not offer the required TLS security type".into(),
            ))
        };
    }
    match auth_mode {
        VncAuthMode::None if has_none => Ok(SECURITY_NONE),
        VncAuthMode::VncPassword if has_vnc => Ok(SECURITY_VNC_AUTH),
        VncAuthMode::MacosLogin if has_ard => {
            if username.is_none() || password.is_none() {
                return Err(LuminaError::Other(
                    "macOS login requires username and password".into(),
                ));
            }
            Ok(SECURITY_ARD)
        }
        VncAuthMode::Auto => {
            if has_ard && username.is_some() && password.is_some() {
                Ok(SECURITY_ARD)
            } else if has_vnc && password.is_some() {
                Ok(SECURITY_VNC_AUTH)
            } else if has_none {
                Ok(SECURITY_NONE)
            } else if has_vnc {
                Ok(SECURITY_VNC_AUTH)
            } else if has_ard {
                Ok(SECURITY_ARD)
            } else {
                Err(LuminaError::Other(format!(
                    "unsupported security types: {types:?}"
                )))
            }
        }
        _ => Err(LuminaError::Other(format!(
            "unsupported security types: {types:?}"
        ))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{TcpListener, TcpStream};
    use std::time::Duration;

    fn negotiation_pair() -> (RfbHandshake<'static>, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let peer = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (client, _) = listener.accept().unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        (
            RfbHandshake {
                stream: VncTransport::Tcp(client),
                tls_host: "test",
                peer_fingerprint: None,
            },
            peer,
        )
    }

    fn send(stream: &mut TcpStream, bytes: &[u8]) {
        stream.write_all(bytes).unwrap();
        stream.flush().unwrap();
    }

    #[test]
    fn vencrypt_uses_the_selected_auth_after_verifying_the_tls_certificate() {
        use rustls::pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer};
        let _ = rustls::crypto::ring::default_provider().install_default();
        let identity = rcgen::generate_simple_self_signed(vec!["test".into()]).unwrap();
        let pin = crate::tls_stream::cert_fingerprint_hex(identity.cert.der().as_ref());
        let config = rustls::ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(
                vec![identity.cert.der().clone()],
                PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
                    identity.signing_key.serialize_der(),
                )),
            )
            .unwrap();
        let (client, mut server_end) = negotiation_pair();
        server_end
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let challenge = [5; 16];
        let server = std::thread::spawn(move || {
            send(&mut server_end, &[1, SECURITY_VENCRYPT, 0, 2]);
            let mut choice = [0u8; 3];
            server_end.read_exact(&mut choice).unwrap();
            assert_eq!(choice, [SECURITY_VENCRYPT, 0, 2]);
            send(&mut server_end, &[0, 1]);
            send(
                &mut server_end,
                &(CertificateAuth::VncPassword as u32).to_be_bytes(),
            );
            let mut subtype = [0; 4];
            server_end.read_exact(&mut subtype).unwrap();
            assert_eq!(
                u32::from_be_bytes(subtype),
                CertificateAuth::VncPassword as u32
            );
            send(&mut server_end, &[1]);
            let mut tls = rustls::StreamOwned::new(
                rustls::ServerConnection::new(std::sync::Arc::new(config)).unwrap(),
                server_end,
            );
            tls.write_all(&challenge).unwrap();
            tls.flush().unwrap();
            let mut response = [0; 16];
            tls.read_exact(&mut response).unwrap();
            assert_eq!(response, encrypt_challenge("fixture", &challenge).unwrap());
            tls.write_all(&[0; 4]).unwrap();
            tls.flush().unwrap();
        });
        client
            .negotiate_security(
                Some("fixture"),
                None,
                VncAuthMode::VncPassword,
                true,
                Some(&pin),
            )
            .unwrap();
        server.join().unwrap();
    }

    /// Runs security negotiation for macOS login against a loopback server
    /// thread that implements the ARD server side and then sends `result`.
    fn ard_negotiation(result: Vec<u8>) -> (Result<()>, (String, String)) {
        let (client, mut server_end) = negotiation_pair();
        let server = std::thread::spawn(move || {
            let ard = crate::auth_ard::tests::TestServer::oakley();
            send(&mut server_end, &[1, SECURITY_ARD]);
            let mut selected = [0u8; 1];
            server_end.read_exact(&mut selected).unwrap();
            assert_eq!(selected[0], SECURITY_ARD);
            send(&mut server_end, &ard.challenge());
            let mut response = vec![0u8; ard.response_len()];
            server_end.read_exact(&mut response).unwrap();
            send(&mut server_end, &result);
            ard.credentials(&response)
        });
        let outcome = client.negotiate_security(
            Some("hunter2"),
            Some("alice"),
            VncAuthMode::MacosLogin,
            false,
            None,
        );
        (outcome.map(|_| ()), server.join().unwrap())
    }

    #[test]
    fn ard_login_sends_credentials_and_reads_security_result() {
        let (outcome, credentials) = ard_negotiation(vec![0, 0, 0, 0]);
        outcome.unwrap();
        assert_eq!(credentials, ("alice".to_string(), "hunter2".to_string()));
    }

    #[test]
    fn ard_login_failure_reports_server_reason() {
        let mut result = vec![0, 0, 0, 1, 0, 0, 0, 13];
        result.extend_from_slice(b"wrong account");
        let (outcome, credentials) = ard_negotiation(result);
        let error = outcome.unwrap_err();
        assert!(error.to_string().contains("wrong account"), "{error}");
        assert_eq!(credentials, ("alice".to_string(), "hunter2".to_string()));
    }
}
