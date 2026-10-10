//! A cross-process admission gate shared with the Linux release installer.
//! Each connection holds a shared lock for its entire lifetime, including auth.
//! The installer can exclusively lock only when all connections have gone away.
use anyhow::{Context, Result};
use std::fs::{File, OpenOptions};
use std::path::Path;

pub(crate) struct UpdateGuard {
    _file: Option<File>,
}

impl UpdateGuard {
    pub(crate) fn connection() -> Result<Self> {
        if !cfg!(target_os = "linux") {
            return Ok(Self { _file: None });
        }
        let path = dirs::config_dir()
            .context("Cannot locate update admission gate")?
            .join("lumina/update.lock");
        Self::at(&path)
    }

    fn at(path: &Path) -> Result<Self> {
        std::fs::create_dir_all(path.parent().context("Missing gate directory")?)?;
        let mut options = OpenOptions::new();
        options.read(true).write(true).create(true).truncate(false);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let file = options.open(path)?;
        file.try_lock_shared()
            .context("Lumina is installing an update; retry shortly")?;
        Ok(Self { _file: Some(file) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn update_waits_for_every_connection_and_blocks_new_admissions() {
        let path = std::env::temp_dir().join(format!("lumina-update-gate-{}", std::process::id()));
        let first = UpdateGuard::at(&path).unwrap();
        let second = UpdateGuard::at(&path).unwrap();
        let updater = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&path)
            .unwrap();
        assert!(updater.try_lock().is_err());
        drop(first);
        assert!(updater.try_lock().is_err());
        drop(second);
        updater.try_lock().unwrap();
        assert!(UpdateGuard::at(&path).is_err());
        drop(updater);
        assert!(UpdateGuard::at(&path).is_ok());
        std::fs::remove_file(path).unwrap();
    }
}
