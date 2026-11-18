//! RDP and VNC pulls use the app's received-file journal after a genuine EOF.

#[cfg(unix)]
use crate::errors::LuminaFfiError;

#[derive(uniffi::Record)]
pub struct LuminaDownloadReceipt {
    pub bytes: u64,
    pub completion_token: Option<String>,
}

#[cfg(unix)]
pub(crate) use unix::LocalDownload;

#[cfg(unix)]
mod unix {
    use super::*;
    use crate::received_catalog::{PublicationReservation, reserve_local_download};
    use lumina_core::control::FileStartPayload;
    use lumina_core::error::{LuminaError, Result};
    use lumina_core::file_transfer::{CommittedReceivedFile, IncomingFileTransfers};
    use std::io::{self, Read};
    use std::path::PathBuf;
    use std::sync::{Arc, mpsc};

    pub(crate) struct LocalDownload {
        name: String,
        reservation: PublicationReservation,
        incoming: PathBuf,
    }

    /// The owned received descriptor is deleted only if source ownership is
    /// lost before the app catalog accepts it.
    pub(crate) struct LocalDownloadPublication {
        reservation: PublicationReservation,
        name: String,
        receipt: Option<Arc<CommittedReceivedFile>>,
    }

    impl LocalDownload {
        pub(crate) fn reserve(name: String) -> std::result::Result<Self, LuminaFfiError> {
            let (reservation, incoming) = reserve_local_download()?;
            Ok(Self::new(name, reservation, incoming))
        }

        pub(crate) fn new(
            name: String,
            reservation: PublicationReservation,
            incoming: PathBuf,
        ) -> Self {
            Self {
                name,
                reservation,
                incoming,
            }
        }

        pub(crate) fn read(
            self,
            source: &mut dyn Read,
            expected: u64,
            source_is_current: impl Fn() -> bool,
        ) -> Result<LocalDownloadPublication> {
            let transfer_id = crate::received_file::completion_token().map_err(|_| {
                LuminaError::Io(io::Error::other("Local download identity unavailable"))
            })?;
            let start = FileStartPayload {
                transfer_id,
                file_name: self.name.clone(),
                total_bytes: expected,
                direction: "download".into(),
                remote_path: None,
            };
            let mut incoming = IncomingFileTransfers::default();
            incoming.register_incoming_at(&start, &self.incoming)?;
            let mut buffer = [0; 64 * 1024];
            let mut offset = 0;
            loop {
                if !source_is_current() {
                    return Err(io::Error::from(io::ErrorKind::ConnectionAborted).into());
                }
                let count = match source.read(&mut buffer) {
                    Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                    result => result?,
                };
                if count == 0 {
                    break;
                }
                offset = incoming.write(&start.transfer_id, offset, &buffer[..count])?;
            }
            let receipt = incoming
                .finish_committed(&start.transfer_id)
                .ok_or_else(|| {
                    io::Error::other("Download did not finish with the announced size")
                })?;
            Ok(LocalDownloadPublication {
                name: self.name,
                reservation: self.reservation,
                receipt: Some(receipt),
            })
        }
    }

    impl LocalDownloadPublication {
        pub(crate) fn admit(
            &mut self,
        ) -> std::result::Result<
            (
                u64,
                mpsc::Receiver<std::result::Result<String, LuminaFfiError>>,
            ),
            LuminaFfiError,
        > {
            let (sender, response) = mpsc::channel();
            let receipt = self.receipt.as_ref().expect("unpublished descriptor");
            if !self.reservation.accept_local(
                std::mem::take(&mut self.name),
                receipt.clone(),
                Arc::new(move |result| {
                    let _ = sender.send(result);
                }),
            ) {
                return Err(LuminaFfiError::FileTransfer);
            }
            let size = receipt.size();
            self.receipt.take();
            Ok((size, response))
        }
    }

    impl Drop for LocalDownloadPublication {
        fn drop(&mut self) {
            if let Some(receipt) = &self.receipt
                && let Err(error) = receipt.discard_unpublished()
            {
                tracing::warn!(kind = ?error.kind(), "Unpublished download cleanup could not be confirmed");
            }
        }
    }
}

#[cfg(unix)]
pub(crate) fn await_publication(
    (bytes, response): (
        u64,
        std::sync::mpsc::Receiver<Result<String, LuminaFfiError>>,
    ),
) -> Result<LuminaDownloadReceipt, LuminaFfiError> {
    let completion_token = response
        .recv()
        .map_err(|_| LuminaFfiError::FileTransfer)??;
    Ok(LuminaDownloadReceipt {
        bytes,
        completion_token: Some(completion_token),
    })
}

#[cfg(not(unix))]
pub(crate) fn saved_directly(bytes: u64) -> LuminaDownloadReceipt {
    LuminaDownloadReceipt {
        bytes,
        completion_token: None,
    }
}
