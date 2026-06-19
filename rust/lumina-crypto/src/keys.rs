use lumina_core::error::{LuminaError, Result};
use ring::hkdf::{HKDF_SHA256, KeyType, Salt};
use ring::rand::{SecureRandom, SystemRandom};

struct SessionKeyMaterial(usize);

impl KeyType for SessionKeyMaterial {
    fn len(&self) -> usize {
        self.0
    }
}
use serde::{Deserialize, Serialize};
use x25519_dalek::{PublicKey, StaticSecret};

const SESSION_INFO: &[u8] = b"lumina-flex-session-v1";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct KeyPair {
    pub public_key: Vec<u8>,
    pub secret_key: Vec<u8>,
}

impl KeyPair {
    pub fn generate() -> Result<Self> {
        let rng = SystemRandom::new();
        let mut secret_bytes = [0u8; 32];
        rng.fill(&mut secret_bytes)
            .map_err(|_| LuminaError::Crypto("failed to generate key material".into()))?;
        let secret = StaticSecret::from(secret_bytes);
        let public = PublicKey::from(&secret);
        Ok(Self {
            public_key: public.as_bytes().to_vec(),
            secret_key: secret.to_bytes().to_vec(),
        })
    }

    pub fn public_key_base64(&self) -> String {
        base64::Engine::encode(&base64::engine::general_purpose::STANDARD, &self.public_key)
    }
}

#[derive(Debug, Clone)]
pub struct SessionKeys {
    pub send_key: [u8; 32],
    pub recv_key: [u8; 32],
}

impl SessionKeys {
    pub fn derive(local: &KeyPair, remote_public: &[u8]) -> Result<Self> {
        if remote_public.len() != 32 {
            return Err(LuminaError::Crypto("invalid remote public key length".into()));
        }
        let local_secret_bytes: [u8; 32] = local
            .secret_key
            .as_slice()
            .try_into()
            .map_err(|_| LuminaError::Crypto("invalid local secret key length".into()))?;
        let local_secret = StaticSecret::from(local_secret_bytes);
        let remote_key_bytes: [u8; 32] = remote_public
            .try_into()
            .map_err(|_| LuminaError::Crypto("invalid remote public key bytes".into()))?;
        let remote_key = PublicKey::from(remote_key_bytes);
        let shared = local_secret.diffie_hellman(&remote_key);
        let salt = Salt::new(HKDF_SHA256, b"lumina-flex-ecdh-v1");
        let prk = salt.extract(shared.as_bytes());
        let okm = prk
            .expand(&[SESSION_INFO], SessionKeyMaterial(64))
            .map_err(|_| LuminaError::Crypto("HKDF expand failed".into()))?;
        let mut material = [0u8; 64];
        okm.fill(&mut material)
            .map_err(|_| LuminaError::Crypto("HKDF output failed".into()))?;
        let mut send_key = [0u8; 32];
        let mut recv_key = [0u8; 32];
        send_key.copy_from_slice(&material[..32]);
        recv_key.copy_from_slice(&material[32..]);
        Ok(Self { send_key, recv_key })
    }
}