//! One app-owned IO thread. All authority acceptance gates are memory-only.
//! Accepted EOF jobs outlive their original transport; no filesystem IO runs under them.
use super::*;
use crate::transport_registry::TransportLease;
use parking_lot::Condvar;
use std::sync::{Mutex as StdMutex, Weak};
use std::thread::JoinHandle;
const MAX_PUBLICATIONS: usize = 8;
pub(crate) type Finished = Arc<dyn Fn(Result<String, LuminaFfiError>) + Send + Sync>;
struct Job {
    name: String,
    receipt: Arc<CommittedReceivedFile>,
    token: Mutex<Option<String>>,
    finished: Finished,
}
struct Slot {
    id: u64,
    job: Option<Arc<Job>>,
    attempted: Option<u64>,
    retryable: bool,
}
struct Work {
    closing: bool,
    next: u64,
    epoch: u64,
    slots: Vec<Slot>,
}
struct Shared {
    work: Mutex<Work>,
    changed: Condvar,
    catalog: Arc<Mutex<CatalogState>>,
    #[cfg(test)]
    probe: Mutex<Option<Arc<IoProbe>>>,
}
pub(super) struct PublicationSupervisor {
    shared: Arc<Shared>,
    // IO-lifetime mutex only: no ENGINE, task, transport, registry or authority gate.
    join: StdMutex<Option<JoinHandle<()>>>,
}
pub(crate) struct PublicationReservation {
    shared: Weak<Shared>,
    id: u64,
    generation: u64,
}
impl PublicationSupervisor {
    pub(super) fn start(catalog: Arc<Mutex<CatalogState>>) -> Result<Self, LuminaFfiError> {
        let shared = Arc::new(Shared {
            work: Mutex::new(Work {
                closing: false,
                next: 0,
                epoch: 0,
                slots: Vec::new(),
            }),
            changed: Condvar::new(),
            catalog,
            #[cfg(test)]
            probe: Mutex::new(None),
        });
        let worker = shared.clone();
        let handle = std::thread::Builder::new()
            .name("Lumina received files".into())
            .spawn(move || run(worker))
            .map_err(catalog_failure)?;
        Ok(Self {
            shared,
            join: StdMutex::new(Some(handle)),
        })
    }
    #[cfg(test)]
    pub(super) fn hold_next_io(&self) -> HeldIo {
        let probe = Arc::new(IoProbe {
            state: Mutex::new((false, false)),
            changed: Condvar::new(),
        });
        *self.shared.probe.lock() = Some(probe.clone());
        HeldIo { probe }
    }
    /// Memory-only acceptance gate, always acquired before CatalogState.
    pub(super) fn with_open<T>(
        &self,
        action: impl FnOnce() -> Result<T, LuminaFfiError>,
    ) -> Result<T, LuminaFfiError> {
        let work = self.shared.work.lock();
        if work.closing {
            return Err(closed());
        }
        action()
    }
    #[cfg(test)]
    pub(super) fn is_closing(&self) -> bool {
        self.shared.work.lock().closing
    }
    pub(crate) fn reserve(
        &self,
        generation: u64,
    ) -> Result<PublicationReservation, LuminaFfiError> {
        let mut work = self.shared.work.lock();
        if work.closing {
            return Err(closed());
        }
        if work.slots.len() >= MAX_PUBLICATIONS {
            return Err(LuminaFfiError::InvalidInput(
                "Finish the pending downloads or remove saved files from history, then try again."
                    .into(),
            ));
        }
        work.next = work.next.checked_add(1).ok_or_else(closed)?;
        let id = work.next;
        work.slots.push(Slot {
            id,
            job: None,
            attempted: None,
            retryable: false,
        });
        Ok(PublicationReservation {
            shared: Arc::downgrade(&self.shared),
            id,
            generation,
        })
    }
    pub(super) fn retry(&self) -> Result<(), LuminaFfiError> {
        let mut work = self.shared.work.lock();
        if work.closing {
            return Err(closed());
        }
        work.epoch = work.epoch.checked_add(1).ok_or_else(closed)?;
        drop(work);
        self.shared.changed.notify_one();
        Ok(())
    }
    /// Only short memory locks, in work -> state order. Revisions let the consumer reject
    /// a concurrently delivered older callback without serializing foreign callback execution.
    pub(super) fn snapshot(
        &self,
    ) -> Result<
        (
            Option<Arc<dyn ReceivedCatalogCallback>>,
            LuminaReceivedCatalogSnapshot,
        ),
        LuminaFfiError,
    > {
        snapshot(&self.shared)
    }
    pub(super) fn notify(&self) {
        notify(&self.shared);
    }
    pub(super) fn pending(&self) -> usize {
        self.shared
            .work
            .lock()
            .slots
            .iter()
            .filter(|slot| slot.job.is_some())
            .count()
    }
    pub(super) fn begin_close(&self) {
        let mut work = self.shared.work.lock();
        work.closing = true;
        drop(work);
        self.shared.changed.notify_one();
    }
    pub(super) fn join(&self) -> Result<(), LuminaFfiError> {
        self.begin_close();
        // A second closer waits for the first real join; None is never observed early.
        let mut handle = self
            .join
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let result = handle.take().map(|worker| worker.join()).transpose();
        // Even a panicked joined worker has actually stopped. Release retained genuine
        // EOF readers only after join, outside all memory gates; original bytes remain.
        let jobs: Vec<_> = self
            .shared
            .work
            .lock()
            .slots
            .drain(..)
            .filter_map(|slot| slot.job)
            .collect();
        for job in jobs {
            job.receipt.revoke();
        }
        if result.is_err() {
            Err(LuminaFfiError::InvalidInput(
                "Received-file finishing stopped unexpectedly. Your original files have been kept."
                    .into(),
            ))
        } else {
            Ok(())
        }
    }
}
impl PublicationReservation {
    pub(crate) fn accept(
        &self,
        transport: &TransportLease,
        owner: &Mutex<bool>,
        task: &Mutex<bool>,
        name: String,
        receipt: Arc<CommittedReceivedFile>,
        finished: Finished,
    ) -> bool {
        if transport.generation() != self.generation {
            return false;
        }
        let owner = owner.lock();
        let task = task.lock();
        *owner
            && *task
            && transport
                .publish_if_active(|| self.enqueue(name, receipt, finished))
                .unwrap_or(false)
    }

    /// Called while the RDP share or SSH sidecar still owns the source.
    pub(crate) fn accept_local(
        &self,
        name: String,
        receipt: Arc<CommittedReceivedFile>,
        finished: Finished,
    ) -> bool {
        self.generation == 0 && self.enqueue(name, receipt, finished)
    }

    fn enqueue(
        &self,
        name: String,
        receipt: Arc<CommittedReceivedFile>,
        finished: Finished,
    ) -> bool {
        let Some(shared) = self.shared.upgrade() else {
            return false;
        };
        let mut work = shared.work.lock();
        if work.closing {
            return false;
        }
        let Some(slot) = work.slots.iter_mut().find(|slot| slot.id == self.id) else {
            return false;
        };
        if slot.job.is_some() {
            return false;
        }
        slot.job = Some(Arc::new(Job {
            name,
            receipt,
            token: Mutex::new(None),
            finished,
        }));
        drop(work);
        shared.changed.notify_one();
        true
    }

    /// Cancelling/closing a network task only releases a reservation, never an accepted EOF job.
    pub(crate) fn release_reserved(&self) {
        if let Some(shared) = self.shared.upgrade() {
            shared
                .work
                .lock()
                .slots
                .retain(|slot| slot.id != self.id || slot.job.is_some());
        }
    }
}
impl Drop for PublicationReservation {
    fn drop(&mut self) {
        self.release_reserved();
    }
}
impl Drop for PublicationSupervisor {
    fn drop(&mut self) {
        let _ = self.join();
    }
}
fn run(shared: Arc<Shared>) {
    loop {
        let selected = {
            let mut work = shared.work.lock();
            loop {
                let epoch = work.epoch;
                if let Some(slot) = work
                    .slots
                    .iter_mut()
                    .find(|slot| slot.job.is_some() && slot.attempted != Some(epoch))
                {
                    slot.attempted = Some(epoch);
                    slot.retryable = false;
                    if let Some(job) = slot.job.as_ref() {
                        break Some((slot.id, job.clone()));
                    }
                }
                if work.closing {
                    break None;
                }
                shared.changed.wait(&mut work);
            }
        };
        let Some((id, job)) = selected else {
            return;
        };
        notify(&shared);
        #[cfg(test)]
        {
            let probe = shared.probe.lock().take();
            if let Some(probe) = probe {
                probe.enter();
            }
        }
        let result = finish(&shared.catalog, &job);
        {
            let mut work = shared.work.lock();
            if result.is_ok() {
                work.slots.retain(|slot| slot.id != id);
            } else if let Some(slot) = work.slots.iter_mut().find(|slot| slot.id == id) {
                slot.retryable = true;
            }
        }
        notify(&shared);
        // Foreign/remote feedback is outside every catalog IO/memory/authority gate.
        (job.finished)(result.map(|metadata| metadata.completion_token));
    }
}
fn finish(
    state: &Mutex<CatalogState>,
    job: &Job,
) -> Result<LuminaReceivedCatalogFile, LuminaFfiError> {
    let (catalog, owner) = {
        let state = state.lock();
        (
            state.catalog.clone().ok_or_else(closed)?,
            state.app_owner.as_ref().and_then(Weak::upgrade),
        )
    };
    // Retain a fresh token owner before disk publication, including randomness failure retries.
    let cached = job.token.lock().clone();
    let token = match cached {
        Some(token) => token,
        None => {
            let token = crate::received_file::completion_token()?;
            *job.token.lock() = Some(token.clone());
            token
        }
    };
    if let Some(owner) = &owner {
        crate::received_file::LOCAL_RECEIVED_FILES.reserve_finishing(owner, &token)?;
    }
    let entry = catalog
        .commit(job.name.clone(), job.receipt.clone())
        .map_err(catalog_failure)?;
    if let Some(owner) = &owner {
        crate::received_file::LOCAL_RECEIVED_FILES.publish_finished(
            owner,
            &token,
            job.name.clone(),
            job.receipt.clone(),
        )?;
    }
    let metadata = LuminaReceivedCatalogFile {
        completion_token: token,
        catalog_id: entry.id,
        name: entry.name,
        size: entry.size,
    };
    let metadata = {
        let mut state = state.lock();
        if !state
            .catalog
            .as_ref()
            .is_some_and(|owned| Arc::ptr_eq(owned, &catalog))
        {
            return Err(closed());
        }

        match state
            .records
            .iter()
            .find(|entry| entry.catalog_id == metadata.catalog_id)
        {
            Some(existing) => existing.clone(),
            None => {
                state.records.push(metadata.clone());
                metadata
            }
        }
    };
    Ok(metadata)
}
fn snapshot(
    shared: &Shared,
) -> Result<
    (
        Option<Arc<dyn ReceivedCatalogCallback>>,
        LuminaReceivedCatalogSnapshot,
    ),
    LuminaFfiError,
> {
    let work = shared.work.lock();
    if work.closing {
        return Err(closed());
    }
    let pending_count = work.slots.iter().filter(|slot| slot.job.is_some()).count() as u32;
    let retryable_count = work
        .slots
        .iter()
        .filter(|slot| slot.job.is_some() && slot.retryable)
        .count() as u32;
    let mut state = shared.catalog.lock();
    if state.catalog.is_none() {
        return Err(closed());
    }
    state.revision = state.revision.checked_add(1).ok_or_else(closed)?;
    Ok((
        state.callback.clone(),
        LuminaReceivedCatalogSnapshot {
            revision: state.revision,
            files: state.records.clone(),
            pending_count,
            retryable_count,
        },
    ))
}
fn notify(shared: &Shared) {
    if let Ok((Some(callback), snapshot)) = snapshot(shared) {
        callback.on_received_files(snapshot);
    }
}

/// Instance-local regression hold immediately before the real digest/fsync lane.
/// It never substitutes a receipt, result, filesystem write or thread join.
#[cfg(test)]
struct IoProbe {
    state: Mutex<(bool, bool)>,
    changed: Condvar,
}
#[cfg(test)]
impl IoProbe {
    fn enter(&self) {
        let mut state = self.state.lock();
        state.0 = true;
        self.changed.notify_all();
        while !state.1 {
            self.changed.wait(&mut state);
        }
    }
    fn release(&self) {
        self.state.lock().1 = true;
        self.changed.notify_all();
    }
}
#[cfg(test)]
pub(crate) struct HeldIo {
    probe: Arc<IoProbe>,
}
#[cfg(test)]
impl HeldIo {
    pub(crate) fn wait_entered(&self) -> bool {
        let mut state = self.probe.state.lock();
        let end = std::time::Instant::now() + std::time::Duration::from_secs(2);
        while !state.0 {
            let now = std::time::Instant::now();
            if now >= end {
                return false;
            }
            self.probe.changed.wait_for(&mut state, end - now);
        }
        true
    }
    pub(crate) fn release(&self) {
        self.probe.release();
    }
}
#[cfg(test)]
impl Drop for HeldIo {
    fn drop(&mut self) {
        self.probe.release();
    }
}
