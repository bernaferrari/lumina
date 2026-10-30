//! Authenticate the server's PIN commitment before trusting its certificate.
//! Starfire exposes the ladder phases but its convenience pair() omits this
//! proof, so keep the authentication check at our trust boundary.
use crate::Error;
use ring::signature;
use starfire_core::pairing::{PairingClient, crypto};

const MAX_SERVER_CERT_PEM: usize = 64 * 1024;

fn auth_error() -> Error {
    Error::Identity("Sunshine PIN proof did not authenticate the host".into())
}

pub fn pair_verified(client: &PairingClient, salt: &[u8; 16], pin: &str) -> Result<Vec<u8>, Error> {
    let server_pem = client.get_server_cert(salt)?;
    if server_pem.len() > MAX_SERVER_CERT_PEM {
        return Err(auth_error());
    }
    let server_der = starfire_core::https::cert_pem_to_der(&server_pem)?;
    let key = crypto::pin_key(salt, pin);
    let challenge = crypto::random_bytes::<16>()?;
    let encrypted = client.client_challenge(&key, &challenge)?;
    if encrypted.len() != 48 {
        return Err(auth_error());
    }
    let response = crypto::aes_ecb_decrypt(&key, &encrypted);
    if response.len() != 48 {
        return Err(auth_error());
    }
    let server_challenge: [u8; 16] = response[32..48].try_into().map_err(|_| auth_error())?;
    let client_secret = crypto::random_bytes::<16>()?;
    let proof = client.server_challenge_resp(&key, &server_challenge, &client_secret)?;
    verify_proof(&server_der, &challenge, &response[..32], &proof)?;
    client.client_pairing_secret(&client_secret)?;
    Ok(server_der)
}

fn verify_proof(
    der: &[u8],
    challenge: &[u8; 16],
    commitment: &[u8],
    proof: &[u8],
) -> Result<(), Error> {
    if der.is_empty()
        || der.len() > crate::MAX_SERVER_CERT_DER
        || proof.len() <= 16
        || proof.len() > 1040
    {
        return Err(auth_error());
    }
    let (rest, cert) = x509_parser::parse_x509_certificate(der).map_err(|_| auth_error())?;
    if !rest.is_empty() {
        return Err(auth_error());
    }
    let (secret, signed) = proof.split_at(16);
    let expected = crypto::sha256(&[challenge, cert.signature_value.data.as_ref(), secret]);
    // Fixed-size commitment; avoid data-dependent comparison of the PIN proof.
    if commitment.len() != expected.len()
        || commitment
            .iter()
            .zip(expected.iter())
            .fold(0u8, |diff, (a, b)| diff | (a ^ b))
            != 0
    {
        return Err(auth_error());
    }
    let public = &cert.public_key().subject_public_key.data;
    let algorithm = cert.public_key().algorithm.algorithm.to_id_string();
    let verifier: &dyn signature::VerificationAlgorithm = match algorithm.as_str() {
        "1.2.840.113549.1.1.1" => &signature::RSA_PKCS1_2048_8192_SHA256,
        "1.2.840.10045.2.1" => &signature::ECDSA_P256_SHA256_ASN1,
        _ => return Err(auth_error()),
    };
    signature::UnparsedPublicKey::new(verifier, public.as_ref())
        .verify(secret, signed)
        .map_err(|_| auth_error())
}

pub fn query_component(value: &str) -> String {
    let mut encoded = String::new();
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || b"-._~".contains(&byte) {
            encoded.push(byte as char);
        } else {
            use std::fmt::Write;
            let _ = write!(encoded, "%{byte:02X}");
        }
    }
    encoded
}

#[cfg(test)]
mod tests {
    use super::*;
    use starfire_core::pairing::ClientIdentity;
    #[test]
    fn accepts_valid_proof_and_rejects_wrong_pin_cert_or_signature() {
        let host = ClientIdentity::generate("Host").unwrap();
        let der = starfire_core::https::cert_pem_to_der(host.cert_pem.as_bytes()).unwrap();
        let challenge = [7; 16];
        let secret = [9; 16];
        let commitment = crypto::sha256(&[&challenge, &host.cert_signature().unwrap(), &secret]);
        let mut proof = secret.to_vec();
        proof.extend_from_slice(&host.sign(&secret).unwrap());
        assert!(verify_proof(&der, &challenge, &commitment, &proof).is_ok());
        assert!(verify_proof(&der, &[8; 16], &commitment, &proof).is_err());
        let other = ClientIdentity::generate("Other host").unwrap();
        let other_der = starfire_core::https::cert_pem_to_der(other.cert_pem.as_bytes()).unwrap();
        assert!(verify_proof(&other_der, &challenge, &commitment, &proof).is_err());
        let end = proof.len() - 1;
        proof[end] ^= 1;
        assert!(verify_proof(&der, &challenge, &commitment, &proof).is_err());
    }

    #[test]
    fn device_name_cannot_inject_pairing_query_fields() {
        assert_eq!(
            query_component("Lumina phone&pin=1234"),
            "Lumina%20phone%26pin%3D1234"
        );
    }

    #[test]
    fn malformed_proof_is_rejected_before_certificate_parsing() {
        let challenge = [0; 16];
        let commitment = [0; 32];
        assert!(verify_proof(&[0xff], &challenge, &commitment, &[0; 16]).is_err());
        assert!(
            verify_proof(
                &vec![0; crate::MAX_SERVER_CERT_DER + 1],
                &challenge,
                &commitment,
                &[0; 17]
            )
            .is_err()
        );
        assert!(verify_proof(&[0xff], &challenge, &commitment, &vec![0; 1041]).is_err());
    }
}
