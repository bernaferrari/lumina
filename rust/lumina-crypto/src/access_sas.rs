//! Short authentication string for "Ask to connect".
//!
//! A device that isn't paired yet has no pin for the computer's certificate, so the person
//! at the computer compares a six-digit code on both screens before allowing it. A code
//! derived from static material (a certificate fingerprint) can be ground offline: an
//! attacker in the middle tries certificates until one shows the same digits. A code
//! derived only from the TLS session can be ground online by whoever picks the last
//! handshake value. This module removes both: every input an attacker controls is fixed
//! before the other side's randomness is known.
//!
//! The exchange runs inside the first-contact TLS session (viewer `V`, host `H`):
//!
//! ```text
//! V -> H  ask    { version, device_name, commitment = SHA-256(COMMIT_LABEL || n_v) }
//! H -> V  nonce  { version, n_h }        H has not seen n_v, only its commitment
//! V -> H  reveal { n_v }                 V has already received n_h
//! both    code = SAS(binding, host certificate, device name, commitment, n_v, n_h)
//! ```
//!
//! The party that commits first reveals last. A man in the middle runs two sessions with
//! two different TLS channel bindings; on at least one side its own contribution is fixed
//! before the honest party's random nonce arrives, so both codes agree with probability
//! 10⁻⁶ per attempt, and each failed attempt shows a mismatching code to the owner.
use ring::digest::{Context, SHA256};
use ring::rand::{SecureRandom, SystemRandom};
use subtle::ConstantTimeEq;

/// Wire version of the exchange. A peer speaking anything else is told to update, never
/// silently given the weaker legacy prompt.
pub const ACCESS_SAS_VERSION: u32 = 1;
/// Length of each side's random contribution.
pub const ACCESS_NONCE_LEN: usize = 32;
/// Number of decimal digits in the code people compare.
pub const SECURITY_CODE_DIGITS: usize = 6;

const COMMIT_LABEL: &[u8] = b"Lumina access SAS v1 commitment";
const CODE_LABEL: &[u8] = b"Lumina access SAS v1 code";

pub type AccessNonce = [u8; ACCESS_NONCE_LEN];
pub type AccessCommitment = [u8; 32];

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum SasError {
    #[error("the revealed value does not match the commitment")]
    CommitmentMismatch,
    #[error("the other side echoed this side's value")]
    Reflected,
    #[error("a value in the exchange is empty")]
    Empty,
    #[error("no secure randomness available")]
    Random,
}

/// What each endpoint saw of the connection, in its own view. In a man-in-the-middle
/// attack the two honest endpoints see different bindings and certificates.
#[derive(Debug, Clone, Copy)]
pub struct SasTranscript<'a> {
    /// TLS exporter value of this connection, as this endpoint computed it.
    pub channel_binding: &'a [u8; 32],
    /// The host's certificate (DER): the host's own, or the one the viewer was shown.
    pub host_certificate: &'a [u8],
    /// The name the viewer sent, byte for byte as sent and as received.
    pub device_name: &'a str,
}

/// SHA-256 of the domain label and the viewer's nonce.
pub fn commitment(viewer_nonce: &AccessNonce) -> AccessCommitment {
    let mut hash = Context::new(&SHA256);
    field(&mut hash, COMMIT_LABEL);
    field(&mut hash, viewer_nonce);
    let mut out = [0u8; 32];
    out.copy_from_slice(hash.finish().as_ref());
    out
}

/// The six decimal digits both screens show, without spacing.
pub fn security_code(
    transcript: &SasTranscript<'_>,
    commitment: &AccessCommitment,
    viewer_nonce: &AccessNonce,
    host_nonce: &AccessNonce,
) -> String {
    let certificate = ring::digest::digest(&SHA256, transcript.host_certificate);
    let mut hash = Context::new(&SHA256);
    field(&mut hash, CODE_LABEL);
    field(&mut hash, transcript.channel_binding);
    field(&mut hash, certificate.as_ref());
    field(&mut hash, transcript.device_name.as_bytes());
    field(&mut hash, commitment);
    field(&mut hash, viewer_nonce);
    field(&mut hash, host_nonce);
    let digest = hash.finish();
    let mut head = [0u8; 8];
    head.copy_from_slice(&digest.as_ref()[..8]);
    // 2^64 is ~1.8e13 times 10^6, so the modulo bias is far below anything observable.
    format!("{:06}", u64::from_be_bytes(head) % 1_000_000)
}

/// "123456" → "123 456", the form shown on every screen.
pub fn format_security_code(code: &str) -> String {
    if code.len() == SECURITY_CODE_DIGITS && code.bytes().all(|b| b.is_ascii_digit()) {
        format!("{} {}", &code[..3], &code[3..])
    } else {
        code.to_owned()
    }
}

/// Constant-time equality for secrets and commitments.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && bool::from(a.ct_eq(b))
}

/// Lowercase hex, as the exchange carries nonces and commitments in JSON.
pub fn to_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

/// Exactly 64 hex digits, or nothing.
pub fn from_hex32(text: &str) -> Option<[u8; 32]> {
    // `from_str_radix` alone also takes a sign ("+f"), which would give one value
    // several wire spellings; only hex digits are hex.
    if text.len() != 64 || !text.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return None;
    }
    let mut out = [0u8; 32];
    for (index, slot) in out.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&text[index * 2..index * 2 + 2], 16).ok()?;
    }
    Some(out)
}

/// The viewer's half: commit, then reveal only once the host's nonce is in.
pub struct ViewerSas {
    nonce: AccessNonce,
    commitment: AccessCommitment,
}

impl ViewerSas {
    pub fn generate() -> Result<Self, SasError> {
        Self::from_nonce(random_nonce()?)
    }

    /// Fixed nonce, for test vectors.
    pub fn from_nonce(nonce: AccessNonce) -> Result<Self, SasError> {
        if nonce == [0u8; ACCESS_NONCE_LEN] {
            return Err(SasError::Empty);
        }
        Ok(Self {
            commitment: commitment(&nonce),
            nonce,
        })
    }

    pub fn commitment(&self) -> AccessCommitment {
        self.commitment
    }

    /// Consumes the commitment: a nonce is revealed at most once, and only after the
    /// host's own nonce was received. Returns the nonce to send and the code to show.
    pub fn reveal(
        self,
        host_nonce: &AccessNonce,
        transcript: &SasTranscript<'_>,
    ) -> Result<(AccessNonce, String), SasError> {
        if host_nonce == &[0u8; ACCESS_NONCE_LEN] {
            return Err(SasError::Empty);
        }
        if constant_time_eq(host_nonce, &self.nonce) {
            return Err(SasError::Reflected);
        }
        let code = security_code(transcript, &self.commitment, &self.nonce, host_nonce);
        Ok((self.nonce, code))
    }
}

/// The host's half: answer a commitment with a fresh nonce, then check the reveal.
pub struct HostSas {
    commitment: AccessCommitment,
    nonce: AccessNonce,
}

impl HostSas {
    pub fn generate(commitment: AccessCommitment) -> Result<Self, SasError> {
        Self::from_parts(commitment, random_nonce()?)
    }

    /// Fixed nonce, for test vectors.
    pub fn from_parts(commitment: AccessCommitment, nonce: AccessNonce) -> Result<Self, SasError> {
        if commitment == [0u8; 32] || nonce == [0u8; ACCESS_NONCE_LEN] {
            return Err(SasError::Empty);
        }
        Ok(Self { commitment, nonce })
    }

    pub fn nonce(&self) -> AccessNonce {
        self.nonce
    }

    /// Consumes the exchange, so one connection yields at most one code.
    pub fn verify(
        self,
        revealed: &AccessNonce,
        transcript: &SasTranscript<'_>,
    ) -> Result<String, SasError> {
        if !constant_time_eq(&commitment(revealed), &self.commitment) {
            return Err(SasError::CommitmentMismatch);
        }
        if constant_time_eq(revealed, &self.nonce) {
            return Err(SasError::Reflected);
        }
        Ok(security_code(
            transcript,
            &self.commitment,
            revealed,
            &self.nonce,
        ))
    }
}

fn random_nonce() -> Result<AccessNonce, SasError> {
    let mut nonce = [0u8; ACCESS_NONCE_LEN];
    SystemRandom::new()
        .fill(&mut nonce)
        .map_err(|_| SasError::Random)?;
    Ok(nonce)
}

/// Length-prefixed, so no two different field lists hash the same bytes.
fn field(hash: &mut Context, bytes: &[u8]) {
    hash.update(&(bytes.len() as u32).to_be_bytes());
    hash.update(bytes);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(serde::Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Vector {
        channel_binding: String,
        host_certificate: String,
        device_name: String,
        viewer_nonce: String,
        host_nonce: String,
        commitment: String,
        code: String,
        formatted: String,
    }

    fn hex(text: &str) -> Vec<u8> {
        (0..text.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
            .collect()
    }

    fn vectors() -> Vec<Vector> {
        serde_json::from_str(include_str!("../../../shared/test-vectors/access-sas.json")).unwrap()
    }

    #[test]
    fn shared_vectors_match_both_sides() {
        let vectors = vectors();
        assert!(vectors.len() >= 3);
        for vector in vectors {
            let binding = from_hex32(&vector.channel_binding).unwrap();
            let certificate = hex(&vector.host_certificate);
            let transcript = SasTranscript {
                channel_binding: &binding,
                host_certificate: &certificate,
                device_name: &vector.device_name,
            };
            let viewer_nonce = from_hex32(&vector.viewer_nonce).unwrap();
            let host_nonce = from_hex32(&vector.host_nonce).unwrap();
            let viewer = ViewerSas::from_nonce(viewer_nonce).unwrap();
            assert_eq!(to_hex(&viewer.commitment()), vector.commitment);
            let host = HostSas::from_parts(viewer.commitment(), host_nonce).unwrap();
            let (revealed, viewer_code) = viewer.reveal(&host.nonce(), &transcript).unwrap();
            let host_code = host.verify(&revealed, &transcript).unwrap();
            assert_eq!(viewer_code, vector.code);
            assert_eq!(host_code, vector.code);
            assert_eq!(format_security_code(&host_code), vector.formatted);
        }
    }

    #[test]
    fn hex_values_have_one_spelling() {
        // Found by rust/fuzz access-request: a sign inside a digit pair parsed.
        let canonical = "50b042bbd2f770a4d8ace29e02e13d4080a33ea11b95dd1f2309d045e0e98af4";
        let signed = "50b042bbd2f770a4d8ace29e02e13d4080a33ea11b95dd1f23+9d045e0e98af4";
        assert!(from_hex32(canonical).is_some());
        assert_eq!(from_hex32(signed), None);
        assert_eq!(from_hex32(&"+f".repeat(32)), None);
        assert_eq!(from_hex32(&"-0".repeat(32)), None);
        assert_eq!(
            to_hex(&from_hex32(&canonical.to_uppercase()).unwrap()),
            canonical
        );
    }

    #[test]
    fn a_wrong_reveal_aborts_the_exchange() {
        let binding = [7u8; 32];
        let transcript = SasTranscript {
            channel_binding: &binding,
            host_certificate: b"host",
            device_name: "Phone",
        };
        let viewer = ViewerSas::from_nonce([1u8; 32]).unwrap();
        let host = HostSas::from_parts(viewer.commitment(), [2u8; 32]).unwrap();
        // An attacker who relays the commitment cannot open it to a value of its choice.
        assert_eq!(
            host.verify(&[3u8; 32], &transcript).unwrap_err(),
            SasError::CommitmentMismatch
        );
    }

    #[test]
    fn reflected_and_empty_values_are_refused() {
        let binding = [7u8; 32];
        let transcript = SasTranscript {
            channel_binding: &binding,
            host_certificate: b"host",
            device_name: "Phone",
        };
        let viewer = ViewerSas::from_nonce([1u8; 32]).unwrap();
        assert_eq!(
            viewer.reveal(&[1u8; 32], &transcript).unwrap_err(),
            SasError::Reflected
        );
        let viewer = ViewerSas::from_nonce([1u8; 32]).unwrap();
        assert_eq!(
            viewer.reveal(&[0u8; 32], &transcript).unwrap_err(),
            SasError::Empty
        );
        assert_eq!(
            ViewerSas::from_nonce([0u8; 32]).err(),
            Some(SasError::Empty)
        );
        // A host that echoes the commitment's own opening gets nothing either.
        let host = HostSas::from_parts(commitment(&[5u8; 32]), [5u8; 32]).unwrap();
        assert_eq!(
            host.verify(&[5u8; 32], &transcript).unwrap_err(),
            SasError::Reflected
        );
    }

    /// A man in the middle runs two sessions. Toward the host it must commit before it
    /// sees the host's nonce; toward the viewer it must send its nonce before the viewer
    /// reveals. Whatever it picks, the two codes are independent and almost never match.
    #[test]
    fn a_man_in_the_middle_cannot_make_both_codes_match() {
        let host_certificate = b"the real host certificate".to_vec();
        let attacker_certificate = b"a certificate the attacker made".to_vec();
        let mut matches = 0;
        let trials = 5_000;
        for _ in 0..trials {
            // Session 1: attacker (as viewer) <-> real host.
            let binding_host_side = random_nonce().unwrap();
            let attacker_as_viewer = ViewerSas::generate().unwrap();
            let host = HostSas::generate(attacker_as_viewer.commitment()).unwrap();
            let host_transcript = SasTranscript {
                channel_binding: &binding_host_side,
                host_certificate: &host_certificate,
                device_name: "Phone",
            };
            let (opened, _) = attacker_as_viewer
                .reveal(&host.nonce(), &host_transcript)
                .unwrap();
            let host_code = host.verify(&opened, &host_transcript).unwrap();

            // Session 2: real viewer <-> attacker (as host), with the attacker's certificate.
            let binding_viewer_side = random_nonce().unwrap();
            let viewer = ViewerSas::generate().unwrap();
            let viewer_transcript = SasTranscript {
                channel_binding: &binding_viewer_side,
                host_certificate: &attacker_certificate,
                device_name: "Phone",
            };
            // The attacker knows host_code already, but only the viewer's commitment.
            let attacker_nonce = random_nonce().unwrap();
            let (_, viewer_code) = viewer.reveal(&attacker_nonce, &viewer_transcript).unwrap();
            if viewer_code == host_code {
                matches += 1;
            }
        }
        // Expected matches: 0.005. More than one would mean the codes are not independent.
        assert!(matches <= 1, "{matches} of {trials} attacks matched");
    }

    #[test]
    fn every_input_changes_the_code() {
        let binding = [7u8; 32];
        let base = SasTranscript {
            channel_binding: &binding,
            host_certificate: b"host",
            device_name: "Phone",
        };
        let commit = commitment(&[1u8; 32]);
        let code = security_code(&base, &commit, &[1u8; 32], &[2u8; 32]);
        let other_binding = [8u8; 32];
        let variants = [
            security_code(
                &SasTranscript {
                    channel_binding: &other_binding,
                    ..base
                },
                &commit,
                &[1u8; 32],
                &[2u8; 32],
            ),
            security_code(
                &SasTranscript {
                    host_certificate: b"other host",
                    ..base
                },
                &commit,
                &[1u8; 32],
                &[2u8; 32],
            ),
            security_code(
                &SasTranscript {
                    device_name: "Phone 2",
                    ..base
                },
                &commit,
                &[1u8; 32],
                &[2u8; 32],
            ),
            security_code(&base, &commit, &[1u8; 32], &[3u8; 32]),
            security_code(&base, &commit, &[4u8; 32], &[2u8; 32]),
        ];
        for variant in variants {
            assert_ne!(variant, code);
        }
        assert_eq!(code.len(), SECURITY_CODE_DIGITS);
    }

    #[test]
    fn hex_is_strict() {
        assert!(from_hex32(&"a".repeat(63)).is_none());
        assert!(from_hex32(&"g".repeat(64)).is_none());
        assert!(from_hex32(&"é".repeat(32)).is_none());
        assert_eq!(from_hex32(&"0f".repeat(32)), Some([15u8; 32]));
        assert_eq!(format_security_code("012345"), "012 345");
    }
}
