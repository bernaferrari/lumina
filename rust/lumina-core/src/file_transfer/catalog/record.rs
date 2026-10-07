//! Immutable domain-separated AEAD records, tied to their own original descriptor identity.
use super::anchor::{invalid, safe_leaf, AnchoredDirectory, RootIdentity};
use super::witness::{FileFingerprint, FileWitness};
use ring::{aead, hmac};
use serde::{Deserialize, Serialize};
use std::fs::{File, Metadata};
use std::io;
use std::os::unix::fs::{FileExt, MetadataExt};

pub(super) const MAX_RECORD_BYTES: usize = 16_384;
const MAGIC: &[u8; 4] = b"LRC1";
const DOMAIN: &[u8] = b"com.lumina.received-file-catalog.v1";
const PREFIX: &str = "receipt-";
const EXTENSION: &str = ".lrc";

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub(super) struct RecordIdentity {
    dev: u64,
    ino: u64,
    uid: u32,
}
impl RecordIdentity {
    pub fn of(metadata: &Metadata) -> io::Result<Self> {
        // Requires the same private regular-file policy as the actual received witness.
        FileFingerprint::of(metadata)?;
        Ok(Self {
            dev: metadata.dev(),
            ino: metadata.ino(),
            uid: metadata.uid(),
        })
    }
    pub fn validate(&self, metadata: &Metadata) -> io::Result<()> {
        if Self::of(metadata)? != *self {
            return Err(invalid("Received record changed"));
        }
        Ok(())
    }
}
#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Record {
    pub version: u32,
    pub kind: String,
    pub id: String,
    pub name: String,
    pub completed_at_ms: u64,
    pub catalog_root: RootIdentity,
    pub incoming_root: RootIdentity,
    pub record_identity: RecordIdentity,
    pub file: FileWitness,
}
impl Record {
    pub fn validate(
        &self,
        leaf: &str,
        file: &File,
        catalog: &AnchoredDirectory,
        incoming: &AnchoredDirectory,
    ) -> io::Result<()> {
        if self.version != 1
            || self.kind != "file"
            || record_leaf(&self.id)? != leaf
            || self.name.is_empty()
            || self.name.len() > 1024
            || self.name.chars().any(char::is_control)
            || self.catalog_root != catalog.identity
            || self.incoming_root != incoming.identity
        {
            return Err(invalid("Received record is unavailable"));
        }
        safe_leaf(&self.file.leaf)?;
        self.record_identity.validate(&file.metadata()?)
    }
}
pub(super) struct RecordCipher(aead::LessSafeKey);
impl RecordCipher {
    pub fn new(device_key: &[u8; 32]) -> io::Result<Self> {
        let isolated = hmac::sign(&hmac::Key::new(hmac::HMAC_SHA256, device_key), DOMAIN);
        let key = aead::UnboundKey::new(&aead::CHACHA20_POLY1305, isolated.as_ref())
            .map_err(|_| invalid("Received catalog key is unavailable"))?;
        Ok(Self(aead::LessSafeKey::new(key)))
    }
    pub fn seal(&self, record: &Record) -> io::Result<Vec<u8>> {
        let mut plaintext = serde_json::to_vec(record).map_err(io::Error::other)?;
        if plaintext.len() > MAX_RECORD_BYTES - 32 {
            return Err(invalid("Received record exceeds its budget"));
        }
        let mut nonce = [0; 12];
        getrandom::fill(&mut nonce).map_err(io::Error::other)?;
        self.0
            .seal_in_place_append_tag(
                aead::Nonce::assume_unique_for_key(nonce),
                aead::Aad::from(DOMAIN),
                &mut plaintext,
            )
            .map_err(|_| invalid("Received record could not be sealed"))?;
        let mut bytes = Vec::with_capacity(16 + plaintext.len());
        bytes.extend_from_slice(MAGIC);
        bytes.extend_from_slice(&nonce);
        bytes.extend_from_slice(&plaintext);
        Ok(bytes)
    }
    pub fn open(&self, file: &File) -> io::Result<Record> {
        let before = FileFingerprint::of(&file.metadata()?)?;
        let length = usize::try_from(before.size)
            .map_err(|_| invalid("Received record exceeds its budget"))?;
        if !(32..=MAX_RECORD_BYTES).contains(&length) {
            return Err(invalid("Received record is unavailable"));
        }
        let mut bytes = vec![0; length];
        let mut offset = 0;
        while offset < length {
            match file.read_at(&mut bytes[offset..], offset as u64) {
                Ok(0) => return Err(invalid("Received record is incomplete")),
                Ok(count) => offset += count,
                Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
                Err(error) => return Err(error),
            }
        }
        before.validate(&file.metadata()?)?;
        if &bytes[..4] != MAGIC {
            return Err(invalid("Received record is unavailable"));
        }
        let nonce: [u8; 12] = bytes[4..16]
            .try_into()
            .map_err(|_| invalid("Received record is unavailable"))?;
        let plaintext = self
            .0
            .open_in_place(
                aead::Nonce::assume_unique_for_key(nonce),
                aead::Aad::from(DOMAIN),
                &mut bytes[16..],
            )
            .map_err(|_| invalid("Received record is unavailable"))?;
        let record = serde_json::from_slice(plaintext)
            .map_err(|_| invalid("Received record is unavailable"))?;
        before.validate(&file.metadata()?)?;
        Ok(record)
    }
}
pub(super) fn new_id() -> io::Result<String> {
    let mut bytes = [0; 32];
    getrandom::fill(&mut bytes).map_err(io::Error::other)?;
    Ok(bytes.iter().map(|byte| format!("{byte:02x}")).collect())
}
pub(super) fn record_leaf(id: &str) -> io::Result<String> {
    if id.len() != 64
        || !id
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    {
        return Err(invalid("Invalid received record"));
    }
    Ok(format!("{PREFIX}{id}{EXTENSION}"))
}
pub(super) fn is_record_leaf(leaf: &str) -> bool {
    leaf.strip_prefix(PREFIX)
        .and_then(|tail| tail.strip_suffix(EXTENSION))
        .is_some_and(|id| record_leaf(id).is_ok())
}
