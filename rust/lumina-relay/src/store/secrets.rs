//! Sealing of stored secrets with the store's local key.

use super::*;

pub(super) const SEALED_PREFIX: &str = "lfsec:v1:";
pub(super) const SECRET_KEY_LEN: usize = 32;
pub(super) const SECRET_NONCE_LEN: usize = 12;

/// AEAD wrapper for credentials that must survive relay restarts. The key is
/// deliberately kept outside SQLite, supplied by `RELAY_STATE_KEY` or stored in
/// an owner-only sidecar file.
pub(super) struct SecretCipher {
    pub(super) cipher: ChaCha20Poly1305,
}

impl SecretCipher {
    pub(super) fn random() -> Self {
        let key = Key::generate();
        Self {
            cipher: ChaCha20Poly1305::new(&key),
        }
    }

    pub(super) fn for_store(path: &Path) -> Result<Self> {
        if let Ok(encoded) = std::env::var("RELAY_STATE_KEY") {
            return Self::from_encoded(encoded.trim())
                .context("RELAY_STATE_KEY must be base64-encoded 32-byte key material");
        }

        let key_path = std::env::var_os("RELAY_STATE_KEY_FILE")
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| path.with_extension("key"));
        match std::fs::read_to_string(&key_path) {
            Ok(encoded) => Self::from_encoded(encoded.trim())
                .with_context(|| format!("reading relay state key at {}", key_path.display())),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                let key = Key::generate();
                let encoded = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(key);
                let mut options = OpenOptions::new();
                options.write(true).create_new(true);
                #[cfg(unix)]
                {
                    use std::os::unix::fs::OpenOptionsExt;
                    options.mode(0o600);
                }
                let mut temp_name = key_path
                    .file_name()
                    .map(std::ffi::OsStr::to_os_string)
                    .unwrap_or_else(|| "relay-state.key".into());
                temp_name.push(format!(".tmp.{}", uuid::Uuid::new_v4()));
                let temp_path = key_path.with_file_name(temp_name);
                let outcome = (|| -> Result<Self> {
                    let mut file = options.open(&temp_path).with_context(|| {
                        format!(
                            "creating relay state key temp file at {}",
                            temp_path.display()
                        )
                    })?;
                    file.write_all(encoded.as_bytes()).with_context(|| {
                        format!(
                            "writing relay state key temp file at {}",
                            temp_path.display()
                        )
                    })?;
                    file.sync_all()?;
                    drop(file);
                    match std::fs::hard_link(&temp_path, &key_path) {
                        Ok(()) => Self::from_encoded(&encoded),
                        Err(race) if race.kind() == std::io::ErrorKind::AlreadyExists => {
                            let existing = std::fs::read_to_string(&key_path)?;
                            Self::from_encoded(existing.trim())
                        }
                        Err(error) => Err(error).with_context(|| {
                            format!("publishing relay state key at {}", key_path.display())
                        }),
                    }
                })();
                let cleanup = std::fs::remove_file(&temp_path);
                match outcome {
                    Err(error) => {
                        let _ = cleanup;
                        Err(error)
                    }
                    Ok(cipher) => {
                        cleanup.with_context(|| {
                            format!(
                                "removing relay state key temp file at {}",
                                temp_path.display()
                            )
                        })?;
                        Ok(cipher)
                    }
                }
            }
            Err(error) => Err(error)
                .with_context(|| format!("reading relay state key at {}", key_path.display())),
        }
    }

    pub(super) fn from_encoded(encoded: &str) -> Result<Self> {
        let key = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(encoded)
            .or_else(|_| base64::engine::general_purpose::STANDARD.decode(encoded))?;
        anyhow::ensure!(
            key.len() == SECRET_KEY_LEN,
            "relay state key decoded to {} bytes, expected {SECRET_KEY_LEN}",
            key.len()
        );
        Ok(Self {
            cipher: ChaCha20Poly1305::new(&Key::try_from(&key[..])?),
        })
    }

    pub(super) fn seal(&self, plaintext: &str) -> Result<String> {
        let nonce = Nonce::generate();
        let ciphertext = self
            .cipher
            .encrypt(&nonce, plaintext.as_bytes())
            .map_err(|_| anyhow::anyhow!("failed to seal relay secret"))?;
        let mut record = Vec::with_capacity(SECRET_NONCE_LEN + ciphertext.len());
        record.extend_from_slice(&nonce);
        record.extend_from_slice(&ciphertext);
        Ok(format!(
            "{SEALED_PREFIX}{}",
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(record)
        ))
    }

    pub(super) fn open(&self, value: &str) -> Result<String> {
        let Some(encoded) = value.strip_prefix(SEALED_PREFIX) else {
            // Legacy plaintext is accepted only long enough for the startup
            // migration to rewrite it under AEAD.
            return Ok(value.to_string());
        };
        let record = base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(encoded)?;
        anyhow::ensure!(
            record.len() >= SECRET_NONCE_LEN + 16,
            "sealed relay secret is truncated"
        );
        let plaintext = self
            .cipher
            .decrypt(
                &Nonce::try_from(&record[..SECRET_NONCE_LEN])?,
                &record[SECRET_NONCE_LEN..],
            )
            .map_err(|_| anyhow::anyhow!("relay secret authentication failed"))?;
        String::from_utf8(plaintext).context("relay secret is not UTF-8")
    }
}

pub(super) fn decode_secret(
    row: &Row<'_>,
    column: usize,
    secrets: &SecretCipher,
) -> rusqlite::Result<String> {
    let value: String = row.get(column)?;
    secrets.open(&value).map_err(|error| {
        rusqlite::Error::FromSqlConversionFailure(column, Type::Text, error.into())
    })
}

pub(super) fn decode_optional_secret(
    row: &Row<'_>,
    column: usize,
    secrets: &SecretCipher,
) -> rusqlite::Result<Option<String>> {
    let value: Option<String> = row.get(column)?;
    value
        .map(|secret| {
            secrets.open(&secret).map_err(|error| {
                rusqlite::Error::FromSqlConversionFailure(column, Type::Text, error.into())
            })
        })
        .transpose()
}
