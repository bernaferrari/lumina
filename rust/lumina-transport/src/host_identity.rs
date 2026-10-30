//! Host identity for the bound (version 3) handshake.
//!
//! [`HostIdentity`] is the host's certificate and its private key: the host
//! signs the bound transcript with it. [`HostPin`] is what a viewer stored at
//! pairing (the certificate DER or its SHA-256): the viewer checks the
//! certificate the host presents against it and verifies the signature.
//! Together they authenticate the host to the viewer on any transport,
//! including relay WebRTC where DTLS fingerprints travel through the relay.

use std::path::Path;
use std::sync::Arc;

use lumina_core::error::{LuminaError, Result};
use rustls::SignatureScheme;
use rustls::pki_types::CertificateDer;
use rustls::sign::SigningKey;

use crate::tls::{SIGNATURE_ALGS, SelfSigned};

/// Signature schemes a host may sign the transcript with. `rcgen` generates
/// ECDSA P-256 identities; the others cover imported keys.
const HOST_SIGNATURE_SCHEMES: [SignatureScheme; 3] = [
    SignatureScheme::ECDSA_NISTP256_SHA256,
    SignatureScheme::ECDSA_NISTP384_SHA384,
    SignatureScheme::ED25519,
];

/// Largest certificate a viewer accepts in a host proof.
pub const MAX_HOST_CERTIFICATE_BYTES: usize = 8 * 1024;

/// The host's certificate and signing key.
#[derive(Clone)]
pub struct HostIdentity {
    certificate: CertificateDer<'static>,
    fingerprint: [u8; 32],
    key: Arc<dyn SigningKey>,
}

impl std::fmt::Debug for HostIdentity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HostIdentity")
            .field(
                "fingerprint",
                &lumina_crypto::cert_fingerprint_hex(&self.certificate),
            )
            .finish_non_exhaustive()
    }
}

impl HostIdentity {
    /// Load the identity the host's QUIC listener serves.
    pub fn new(identity: &SelfSigned) -> Result<Self> {
        let key = rustls::crypto::ring::sign::any_supported_type(&identity.key())
            .map_err(|_| LuminaError::Crypto("unsupported host identity key".into()))?;
        if key.choose_scheme(&HOST_SIGNATURE_SCHEMES).is_none() {
            return Err(LuminaError::Crypto(
                "host identity key cannot sign the session handshake".into(),
            ));
        }
        let certificate = identity.cert();
        Ok(Self {
            fingerprint: lumina_crypto::cert_fingerprint(&certificate),
            certificate,
            key,
        })
    }

    /// SHA-256 of the certificate DER.
    pub fn fingerprint(&self) -> [u8; 32] {
        self.fingerprint
    }

    pub fn certificate_der(&self) -> &[u8] {
        &self.certificate
    }

    /// Sign `message`; returns the TLS 1.3 scheme code point and signature.
    pub(crate) fn sign(&self, message: &[u8]) -> Result<(u16, Vec<u8>)> {
        let signer = self
            .key
            .choose_scheme(&HOST_SIGNATURE_SCHEMES)
            .ok_or_else(|| LuminaError::Crypto("host identity key cannot sign".into()))?;
        let signature = signer
            .sign(message)
            .map_err(|_| LuminaError::Crypto("host identity signature failed".into()))?;
        Ok((u16::from(signer.scheme()), signature))
    }
}

/// The host identity a viewer stored at pairing.
///
/// Same rule as the TLS pin (`TrustedCertVerifier`): exactly 32 bytes is a
/// SHA-256 fingerprint, anything else is the full certificate DER.
#[derive(Clone, PartialEq, Eq)]
pub struct HostPin {
    pin: Vec<u8>,
    fingerprint: [u8; 32],
}

impl std::fmt::Debug for HostPin {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HostPin")
            .field("fingerprint", &self.fingerprint)
            .finish()
    }
}

impl HostPin {
    pub fn new(pin: Vec<u8>) -> Result<Self> {
        if pin.is_empty() {
            return Err(LuminaError::Auth(
                "This pairing has no computer identity. Pair this device again.".into(),
            ));
        }
        let fingerprint = if pin.len() == 32 {
            let mut fingerprint = [0u8; 32];
            fingerprint.copy_from_slice(&pin);
            fingerprint
        } else {
            lumina_crypto::cert_fingerprint(&pin)
        };
        Ok(Self { pin, fingerprint })
    }

    /// Read a pin file (the same file the QUIC viewer pins TLS with).
    pub fn from_file(path: &Path) -> Result<Self> {
        let pin = std::fs::read(path).map_err(|_| {
            LuminaError::Auth(
                "This pairing's computer identity is missing. Pair this device again.".into(),
            )
        })?;
        Self::new(pin)
    }

    /// SHA-256 of the pinned certificate.
    pub fn fingerprint(&self) -> [u8; 32] {
        self.fingerprint
    }

    /// Whether `certificate` is the pinned certificate.
    pub fn matches(&self, certificate: &[u8]) -> bool {
        if self.pin.len() == 32 {
            lumina_crypto::cert_fingerprint(certificate) == self.fingerprint
        } else {
            self.pin == certificate
        }
    }

    /// Check that `certificate` is the pinned one and that it signed `message`.
    pub(crate) fn verify(
        &self,
        certificate: &[u8],
        scheme: u16,
        message: &[u8],
        signature: &[u8],
    ) -> Result<()> {
        let mismatch = || {
            LuminaError::Auth(
                "This computer's identity doesn't match its pairing. Pair this device again."
                    .into(),
            )
        };
        if certificate.len() > MAX_HOST_CERTIFICATE_BYTES || !self.matches(certificate) {
            return Err(mismatch());
        }
        let scheme = SignatureScheme::from(scheme);
        if !HOST_SIGNATURE_SCHEMES.contains(&scheme) {
            return Err(mismatch());
        }
        let algorithm = SIGNATURE_ALGS
            .mapping
            .iter()
            .find(|(candidate, _)| *candidate == scheme)
            .and_then(|(_, algorithms)| algorithms.first())
            .ok_or_else(mismatch)?;
        let certificate = CertificateDer::from(certificate);
        let end_entity = webpki::EndEntityCert::try_from(&certificate).map_err(|_| mismatch())?;
        end_entity
            .verify_signature(*algorithm, message, signature)
            .map_err(|_| mismatch())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_pinned_host_signature_verifies_and_anything_else_does_not() {
        let host = crate::tls::generate_self_signed().unwrap();
        let other = crate::tls::generate_self_signed().unwrap();
        let identity = HostIdentity::new(&host).unwrap();
        let (scheme, signature) = identity.sign(b"transcript").unwrap();
        assert_eq!(
            scheme,
            u16::from(SignatureScheme::ECDSA_NISTP256_SHA256),
            "rcgen identities sign with P-256"
        );

        for pin in [
            HostPin::new(host.cert().to_vec()).unwrap(),
            HostPin::new(identity.fingerprint().to_vec()).unwrap(),
        ] {
            assert_eq!(pin.fingerprint(), identity.fingerprint());
            pin.verify(
                identity.certificate_der(),
                scheme,
                b"transcript",
                &signature,
            )
            .unwrap();
            // Wrong message, wrong signature, or a different certificate.
            assert!(
                pin.verify(identity.certificate_der(), scheme, b"other", &signature)
                    .is_err()
            );
            let mut tampered = signature.clone();
            *tampered.last_mut().unwrap() ^= 1;
            assert!(
                pin.verify(identity.certificate_der(), scheme, b"transcript", &tampered)
                    .is_err()
            );
            let impostor = HostIdentity::new(&other).unwrap();
            let (impostor_scheme, impostor_signature) = impostor.sign(b"transcript").unwrap();
            assert!(
                pin.verify(
                    impostor.certificate_der(),
                    impostor_scheme,
                    b"transcript",
                    &impostor_signature
                )
                .is_err()
            );
            // A scheme outside the allowed set is refused even if it parses.
            assert!(
                pin.verify(
                    identity.certificate_der(),
                    u16::from(SignatureScheme::RSA_PKCS1_SHA256),
                    b"transcript",
                    &signature
                )
                .is_err()
            );
        }
        assert!(HostPin::new(Vec::new()).is_err());
    }
}
