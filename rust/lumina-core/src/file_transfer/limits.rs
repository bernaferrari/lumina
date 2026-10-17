//! Upload byte budgets and the free-disk-space reserve for one receiving connection.
//!
//! A remote peer declares a size in `FILE_START`, but the receiver never trusts it
//! alone: the declared size is checked before anything is created, every accepted
//! chunk is counted against the per-file and per-connection budgets, and free
//! space is probed again every [`UploadLimits::recheck_bytes`] so a disk that fills
//! for any other reason aborts the transfer before the reserve is used up.
use std::fs::File;
use std::io;
use std::sync::Arc;

use parking_lot::Mutex;

const MIB: u64 = 1024 * 1024;
const GIB: u64 = 1024 * MIB;

/// Largest single uploaded file a host accepts by default (16 GiB). Large enough
/// for disk images and long recordings; small enough that one file cannot fill
/// an ordinary laptop disk.
pub const DEFAULT_MAX_UPLOAD_FILE_BYTES: u64 = 16 * GIB;
/// Bytes one viewer connection may upload in total by default (64 GiB): four
/// maximum-size files. Counts every accepted byte, including partial files that
/// were later removed, so cancel-and-retry cannot reset the budget.
pub const DEFAULT_MAX_UPLOAD_SESSION_BYTES: u64 = 64 * GIB;
/// The free-space reserve is 5% of the filesystem size, clamped to
/// [`MIN_FREE_SPACE_RESERVE_BYTES`, `MAX_FREE_SPACE_RESERVE_BYTES`].
pub const FREE_SPACE_RESERVE_PERCENT: u64 = 5;
/// Never leave less than 1 GiB free: logs, swap files and package caches need room.
pub const MIN_FREE_SPACE_RESERVE_BYTES: u64 = GIB;
/// On large disks 5% is tens of GiB; 4 GiB is ample headroom for the system.
pub const MAX_FREE_SPACE_RESERVE_BYTES: u64 = 4 * GIB;
/// Free space is probed again after this many accepted bytes of one file.
pub const FREE_SPACE_RECHECK_BYTES: u64 = 64 * MIB;

/// Space on the filesystem holding a received file, in bytes. `available` is
/// what an unprivileged writer may still use (`f_bavail`), not raw free blocks.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DiskSpace {
    pub available: u64,
    pub total: u64,
}

/// Reports the space of the filesystem holding `file`. `Ok(None)` means the
/// platform cannot tell; the check is then skipped and write errors still apply.
pub type FreeSpaceProbe = Arc<dyn Fn(&File) -> io::Result<Option<DiskSpace>> + Send + Sync>;

/// Byte budgets for files received on one connection.
#[derive(Clone)]
pub struct UploadLimits {
    pub max_file_bytes: u64,
    pub max_session_bytes: u64,
    /// A fixed free-space reserve in bytes. `None` derives it from the
    /// filesystem size (see [`UploadLimits::reserve_for`]).
    pub free_space_reserve: Option<u64>,
    pub recheck_bytes: u64,
    pub(super) probe: Option<FreeSpaceProbe>,
}

impl std::fmt::Debug for UploadLimits {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("UploadLimits")
            .field("max_file_bytes", &self.max_file_bytes)
            .field("max_session_bytes", &self.max_session_bytes)
            .field("free_space_reserve", &self.free_space_reserve)
            .field("recheck_bytes", &self.recheck_bytes)
            .field("free_space_check", &self.probe.is_some())
            .finish()
    }
}

impl Default for UploadLimits {
    /// No budget and no free-space check: a viewer receiving a download it asked
    /// for. Hosts receiving uploads use [`host_upload_limits`].
    fn default() -> Self {
        Self::unlimited()
    }
}

impl UploadLimits {
    pub fn unlimited() -> Self {
        Self {
            max_file_bytes: u64::MAX,
            max_session_bytes: u64::MAX,
            free_space_reserve: None,
            recheck_bytes: FREE_SPACE_RECHECK_BYTES,
            probe: None,
        }
    }

    /// The defaults for a host receiving uploads from viewers.
    pub fn host_default() -> Self {
        Self {
            max_file_bytes: DEFAULT_MAX_UPLOAD_FILE_BYTES,
            max_session_bytes: DEFAULT_MAX_UPLOAD_SESSION_BYTES,
            free_space_reserve: None,
            recheck_bytes: FREE_SPACE_RECHECK_BYTES,
            probe: Some(Arc::new(system_free_space)),
        }
    }

    pub fn with_max_file_bytes(mut self, bytes: u64) -> Self {
        self.max_file_bytes = bytes;
        self
    }

    pub fn with_max_session_bytes(mut self, bytes: u64) -> Self {
        self.max_session_bytes = bytes;
        self
    }

    /// A fixed reserve instead of the size-derived one.
    pub fn with_free_space_reserve(mut self, bytes: Option<u64>) -> Self {
        self.free_space_reserve = bytes;
        self
    }

    /// Replace the platform free-space query (tests inject a fake disk).
    pub fn with_free_space_probe(mut self, probe: FreeSpaceProbe) -> Self {
        self.probe = Some(probe);
        self
    }

    pub fn has_free_space_check(&self) -> bool {
        self.probe.is_some()
    }

    /// Space that must stay free after a file is complete.
    pub fn reserve_for(&self, total: u64) -> u64 {
        self.free_space_reserve.unwrap_or_else(|| {
            let share = u128::from(total) * u128::from(FREE_SPACE_RESERVE_PERCENT) / 100;
            u64::try_from(share)
                .unwrap_or(u64::MAX)
                .clamp(MIN_FREE_SPACE_RESERVE_BYTES, MAX_FREE_SPACE_RESERVE_BYTES)
        })
    }

    /// Refuse a declared size that alone, or together with what this connection
    /// already accepted and still has in flight, exceeds a budget.
    pub(super) fn admit_declared(
        &self,
        declared: u64,
        committed_to_session: u64,
    ) -> io::Result<()> {
        if declared > self.max_file_bytes {
            return Err(io::Error::new(
                io::ErrorKind::FileTooLarge,
                format!(
                    "file of {declared} bytes exceeds the {} byte upload limit",
                    self.max_file_bytes
                ),
            ));
        }
        if committed_to_session.saturating_add(declared) > self.max_session_bytes {
            return Err(session_exceeded(self.max_session_bytes));
        }
        Ok(())
    }

    /// Require room for `still_to_write` more bytes plus the reserve on the
    /// filesystem that holds `file`.
    pub(super) fn ensure_space(&self, file: &File, still_to_write: u64) -> io::Result<()> {
        let Some(probe) = &self.probe else {
            return Ok(());
        };
        let Some(space) = probe(file)? else {
            return Ok(());
        };
        let needed = still_to_write.saturating_add(self.reserve_for(space.total));
        if space.available < needed {
            return Err(io::Error::new(
                io::ErrorKind::StorageFull,
                format!(
                    "not enough free disk space: {} bytes available, {needed} needed including the reserve",
                    space.available
                ),
            ));
        }
        Ok(())
    }
}

pub(super) fn session_exceeded(limit: u64) -> io::Error {
    io::Error::new(
        io::ErrorKind::QuotaExceeded,
        format!("uploads on this connection exceed the {limit} byte session limit"),
    )
}

/// True for the refusals above and a real out-of-space write error. These
/// reach the viewer as `write_failed` ("check free space and folder access").
pub fn is_capacity_error(error: &io::Error) -> bool {
    matches!(
        error.kind(),
        io::ErrorKind::FileTooLarge | io::ErrorKind::QuotaExceeded | io::ErrorKind::StorageFull
    )
}

#[cfg(unix)]
fn system_free_space(file: &File) -> io::Result<Option<DiskSpace>> {
    let stats = rustix::fs::fstatvfs(file)?;
    let unit = if stats.f_frsize > 0 {
        stats.f_frsize
    } else {
        stats.f_bsize
    };
    Ok(Some(DiskSpace {
        available: stats.f_bavail.saturating_mul(unit),
        total: stats.f_blocks.saturating_mul(unit),
    }))
}

/// No portable free-space query without a platform dependency: the budgets
/// still apply and a full disk still fails the write.
#[cfg(not(unix))]
fn system_free_space(_file: &File) -> io::Result<Option<DiskSpace>> {
    Ok(None)
}

static HOST_UPLOAD_LIMITS: Mutex<Option<UploadLimits>> = Mutex::new(None);

/// Configure the limits every host file session created afterwards uses.
pub fn set_host_upload_limits(limits: UploadLimits) {
    *HOST_UPLOAD_LIMITS.lock() = Some(limits);
}

/// The configured host limits, or [`UploadLimits::host_default`].
pub fn host_upload_limits() -> UploadLimits {
    HOST_UPLOAD_LIMITS
        .lock()
        .clone()
        .unwrap_or_else(UploadLimits::host_default)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reserve_is_five_percent_clamped_between_one_and_four_gib() {
        let limits = UploadLimits::host_default();
        assert_eq!(limits.reserve_for(8 * GIB), GIB);
        assert_eq!(limits.reserve_for(40 * GIB), 2 * GIB);
        assert_eq!(limits.reserve_for(1024 * GIB), 4 * GIB);
        let fixed = UploadLimits {
            free_space_reserve: Some(7),
            ..UploadLimits::host_default()
        };
        assert_eq!(fixed.reserve_for(1024 * GIB), 7);
    }

    #[test]
    fn declared_sizes_are_checked_against_both_budgets() {
        let limits = UploadLimits {
            max_file_bytes: 10,
            max_session_bytes: 25,
            ..UploadLimits::unlimited()
        };
        assert!(limits.admit_declared(10, 0).is_ok());
        let too_large = limits.admit_declared(11, 0).unwrap_err();
        assert_eq!(too_large.kind(), io::ErrorKind::FileTooLarge);
        assert!(limits.admit_declared(10, 15).is_ok());
        let over_session = limits.admit_declared(10, 16).unwrap_err();
        assert_eq!(over_session.kind(), io::ErrorKind::QuotaExceeded);
        assert!(is_capacity_error(&over_session));
    }

    #[cfg(unix)]
    #[test]
    fn the_platform_probe_reports_the_filesystem_of_an_open_file() {
        let file = File::open(std::env::temp_dir()).unwrap();
        let space = system_free_space(&file).unwrap().unwrap();
        assert!(space.total > 0 && space.available <= space.total);
    }

    #[test]
    fn host_limits_default_until_configured() {
        let configured = host_upload_limits();
        assert!(configured.has_free_space_check());
    }
}
