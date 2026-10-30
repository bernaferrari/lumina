//! Bounded file work owned by one already-authenticated control connection.
//! No input dispatch waits for disk IO. Explicit shutdown awaits real ownership.
use super::*;
use std::sync::atomic::{AtomicBool, Ordering};
use tokio::sync::mpsc;

const FILE_INBOX: usize = 16;
const CANCEL_INBOX: usize = 1;
#[cfg(unix)]
const RETIRED_PREPARATIONS: usize = 64;

#[cfg(unix)]
#[derive(Default)]
pub(super) struct Preparations {
    records: HashMap<String, Preparation>,
    retired: std::collections::VecDeque<String>,
}
#[cfg(unix)]
struct Preparation {
    active: Arc<AtomicBool>,
    group: Option<String>,
    settled: bool,
}
#[cfg(unix)]
impl Preparations {
    fn register(
        &mut self,
        id: &str,
    ) -> std::result::Result<(), lumina_core::control::FolderFailure> {
        use lumina_core::control::FolderFailure;
        if self.records.contains_key(id) || self.records.values().any(|record| !record.settled) {
            return Err(FolderFailure::Busy);
        }
        self.records.insert(
            id.into(),
            Preparation {
                active: Arc::new(AtomicBool::new(true)),
                group: None,
                settled: false,
            },
        );
        Ok(())
    }
    fn cancel_ingress(&mut self, id: &str) -> Option<bool> {
        let record = self.records.get_mut(id)?;
        record.active.store(false, Ordering::Release);
        Some(record.settled)
    }
    pub(super) fn active(&self, id: &str) -> Option<Arc<AtomicBool>> {
        self.records.get(id).map(|record| record.active.clone())
    }
    pub(super) fn settle(&mut self, id: &str, group: Option<String>) {
        let retired = if let Some(record) = self.records.get_mut(id) {
            record.group = group;
            record.settled = true;
            if record.group.is_none() {
                record.active.store(false, Ordering::Release);
                true
            } else {
                false
            }
        } else {
            false
        };
        if retired {
            self.retired.push_back(id.into());
            self.prune_retired();
        }
    }
    pub(super) fn bound_group(&self, id: &str) -> Option<Option<String>> {
        self.records
            .get(id)
            .filter(|record| record.settled)
            .map(|record| record.group.clone())
    }
    pub(super) fn retire_group(&mut self, group: &str) {
        let retired: Vec<_> = self
            .records
            .iter_mut()
            .filter_map(|(id, record)| {
                if record.group.as_deref() != Some(group) {
                    return None;
                }
                record.group = None;
                record.settled = true;
                record.active.store(false, Ordering::Release);
                Some(id.clone())
            })
            .collect();
        self.retired.extend(retired);
        self.prune_retired();
    }
    fn prune_retired(&mut self) {
        while self.retired.len() > RETIRED_PREPARATIONS {
            let Some(id) = self.retired.pop_front() else {
                break;
            };
            // Pending preparations and exact live groups are always pinned.
            if self.records.get(&id).is_some_and(|record| {
                record.settled && record.group.is_none() && !record.active.load(Ordering::Acquire)
            }) {
                self.records.remove(&id);
            }
        }
    }
    fn retire(&mut self) {
        for record in self.records.values() {
            record.active.store(false, Ordering::Release);
        }
    }
}

enum Work {
    Record(ControlMessage, bool),
    #[cfg(unix)]
    RejectedFolder(lumina_core::control::FolderResponse),
}

pub struct FileTransferActor {
    active: Arc<AtomicBool>,
    session: Option<FileTransferSession>,
    records: Option<mpsc::Sender<Work>>,
    cancels: Option<mpsc::Sender<Work>>,
    worker: Option<tokio::task::JoinHandle<Result<()>>>,
    #[cfg(unix)]
    preparations: Arc<Mutex<Preparations>>,
}
impl FileTransferActor {
    pub fn new(mut session: FileTransferSession) -> Self {
        let active = Arc::new(AtomicBool::new(true));
        let check = active.clone();
        let admitted = session.admission.clone();
        session.admission = Arc::new(move || check.load(Ordering::Acquire) && admitted());
        #[cfg(unix)]
        let preparations = session.preparations.clone();
        Self {
            active,
            session: Some(session),
            records: None,
            cancels: None,
            worker: None,
            #[cfg(unix)]
            preparations,
        }
    }
    /// Full inbox is a connection error, never a wait in the control dispatcher.
    /// Sixteen queued + one processing existing bounded control records,
    /// plus the one reserved small pending-cancel record; no file-sized queue.
    pub fn try_submit(&mut self, message: &ControlMessage, permitted: bool) -> Result<bool> {
        if !is_file(message.kind) {
            return Ok(false);
        }
        if !self.active.load(Ordering::Acquire) {
            return Err(retired());
        }
        self.start()?;
        #[cfg(unix)]
        if message.kind == lumina_core::control::MSG_FOLDER_REQUEST {
            use lumina_core::control::{
                FolderFailure, FolderOperation, FolderOutcome, FolderResponse,
            };
            let request = message.parse_folder_request()?;
            let rejection = match &request.operation {
                FolderOperation::PrepareDownload { .. } | FolderOperation::BeginUpload { .. }
                    if permitted =>
                {
                    self.preparations.lock().register(&request.request_id).err()
                }
                FolderOperation::CancelPending { request_id } if permitted => {
                    let registered = self.preparations.lock().cancel_ingress(request_id);
                    if let Some(settled) = registered {
                        // An unsettled preparation is already in the normal FIFO.
                        // Flip its fence now, but its cancellation response must
                        // follow the actual preparation and cleanup.
                        let lane = if settled {
                            &self.cancels
                        } else {
                            &self.records
                        };
                        return lane
                            .as_ref()
                            .expect("started cancellation lane")
                            .try_send(Work::Record(message.clone(), permitted))
                            .map(|()| true)
                            .map_err(|_| overloaded());
                    }
                    return self
                        .records
                        .as_ref()
                        .expect("started file lane")
                        .try_send(Work::RejectedFolder(FolderResponse {
                            version: 1,
                            request_id: request.request_id,
                            outcome: FolderOutcome::Failed {
                                error: FolderFailure::UnknownGroup,
                            },
                        }))
                        .map(|()| true)
                        .map_err(|_| overloaded());
                }
                _ => None,
            };
            if let Some(error) = rejection {
                return self
                    .records
                    .as_ref()
                    .expect("started file lane")
                    .try_send(Work::RejectedFolder(FolderResponse {
                        version: 1,
                        request_id: request.request_id,
                        outcome: FolderOutcome::Failed { error },
                    }))
                    .map(|()| true)
                    .map_err(|_| overloaded());
            }
        }
        self.records
            .as_ref()
            .expect("started file lane")
            .try_send(Work::Record(message.clone(), permitted))
            .map(|()| true)
            .map_err(|_| overloaded())
    }
    fn start(&mut self) -> Result<()> {
        if self.worker.is_some() {
            return Ok(());
        }
        // Resolve the runtime before transferring session ownership.
        let runtime = tokio::runtime::Handle::try_current().map_err(|_| retired())?;
        let Some(mut session) = self.session.take() else {
            return Err(retired());
        };
        let (records, mut inbox) = mpsc::channel(FILE_INBOX);
        let (cancels, mut cancellation) = mpsc::channel(CANCEL_INBOX);
        self.records = Some(records);
        self.cancels = Some(cancels);
        let active = self.active.clone();
        self.worker = Some(tokio::task::spawn_blocking(move || {
            runtime.block_on(async move {
                let result = async {
                    loop {
                        if !active.load(Ordering::Acquire) {
                            break;
                        }
                        let work = tokio::select! {
                            biased;
                            work = cancellation.recv() => work,
                            work = inbox.recv() => work,
                        };
                        let Some(work) = work else {
                            break;
                        };
                        if !active.load(Ordering::Acquire) {
                            break;
                        }
                        match work {
                            Work::Record(message, permitted) => {
                                session.handle(&message, permitted).await?;
                            }
                            #[cfg(unix)]
                            Work::RejectedFolder(response) => {
                                session
                                    .sender
                                    .send(ControlMessage::folder_response(&response)?)
                                    .await?;
                            }
                        }
                    }
                    Ok(())
                }
                .await;
                let cleanup = session.retire_joined().await;
                result.and(cleanup)
            })
        }));
        Ok(())
    }
    /// Selected by the real control loop so an actor error retires its connection.
    pub async fn wait_finished(&mut self) -> Result<()> {
        let Some(worker) = self.worker.as_mut() else {
            return std::future::pending().await;
        };
        let result = worker.await;
        self.worker = None;
        self.active.store(false, Ordering::Release);
        result.map_err(|_| retired())?
    }
    pub async fn shutdown(&mut self) -> Result<()> {
        self.active.store(false, Ordering::Release);
        #[cfg(unix)]
        self.preparations.lock().retire();
        self.records.take();
        self.cancels.take();
        if let Some(session) = self.session.as_mut() {
            session.retire_joined().await?;
        }
        self.session.take();
        if let Some(worker) = self.worker.as_mut() {
            let result = worker.await;
            self.worker = None;
            result.map_err(|_| retired())??;
        }
        Ok(())
    }
}
impl Drop for FileTransferActor {
    fn drop(&mut self) {
        self.active.store(false, Ordering::Release);
        #[cfg(unix)]
        self.preparations.lock().retire();
        self.records.take();
        self.cancels.take();
        // A cancelled caller cannot truthfully certify cleanup. Preserve the
        // join owner in the captured runtime, which outlives normal host tasks.
        if let Some(worker) = self.worker.take() {
            match tokio::runtime::Handle::try_current() {
                Ok(runtime) => {
                    runtime.spawn(async move {
                        if !matches!(worker.await, Ok(Ok(()))) {
                            tracing::warn!("Owned file actor cleanup could not be confirmed");
                        }
                    });
                }
                _ => {
                    tracing::warn!("Owned file actor join owner unavailable; cleanup unconfirmed");
                }
            }
        }
    }
}
fn is_file(kind: u8) -> bool {
    #[cfg(unix)]
    if kind == lumina_core::control::MSG_FOLDER_REQUEST {
        return true;
    }
    matches!(
        kind,
        lumina_core::control::MSG_LIST_DIR
            | MSG_FILE_START
            | MSG_FILE_CHUNK
            | MSG_FILE_ACK
            | MSG_FILE_CANCEL
            | MSG_FILE_DOWNLOAD_REQUEST
    )
}
fn retired() -> LuminaError {
    LuminaError::Transport("Owned file actor retired".into())
}
fn overloaded() -> LuminaError {
    LuminaError::Transport("Owned file actor inbox full".into())
}
