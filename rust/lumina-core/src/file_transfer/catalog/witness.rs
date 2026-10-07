//! Private genuine-EOF witness, never a public path/size restore capability.
use super::anchor::invalid;
use serde::{Deserialize, Serialize};
use std::fs::Metadata;
use std::io;
use std::os::unix::fs::MetadataExt;

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub(in crate::file_transfer) struct FileWitness {
    pub leaf: String,
    pub fingerprint: FileFingerprint,
    pub sha256: [u8; 32],
}
#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub(in crate::file_transfer) struct FileFingerprint {
    pub dev: u64,
    pub ino: u64,
    pub uid: u32,
    pub size: u64,
    pub mtime: i64,
    pub mtime_ns: i64,
    pub ctime: i64,
    pub ctime_ns: i64,
}
impl FileFingerprint {
    pub fn of(metadata: &Metadata) -> io::Result<Self> {
        if !metadata.is_file()
            || metadata.uid() != rustix::process::geteuid().as_raw()
            || metadata.mode() & 0o777 != 0o600
        {
            return Err(invalid("Received file ownership changed"));
        }
        Ok(Self {
            dev: metadata.dev(),
            ino: metadata.ino(),
            uid: metadata.uid(),
            size: metadata.len(),
            mtime: metadata.mtime(),
            mtime_ns: metadata.mtime_nsec(),
            ctime: metadata.ctime(),
            ctime_ns: metadata.ctime_nsec(),
        })
    }
    pub fn validate(&self, metadata: &Metadata) -> io::Result<()> {
        if Self::of(metadata)? != *self {
            return Err(invalid("Received file changed"));
        }
        Ok(())
    }
}
