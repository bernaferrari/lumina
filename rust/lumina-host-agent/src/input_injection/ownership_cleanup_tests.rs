//! Worker/lease handoff against one shared OS state, without native device access.
use super::*;
use crate::session_media::companion_lease::CompanionLeaseRegistry;
use lumina_core::companion::CompanionLeaseError;
use std::collections::HashSet;
use std::sync::mpsc::{Receiver, Sender, channel};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum Hold {
    Key(u32),
    Button(u32),
}

#[derive(Debug, PartialEq, Eq)]
enum Observed {
    Press(&'static str, Hold),
    CleanupStarted(&'static str),
    CleanupFinished(&'static str),
}

#[derive(Default)]
struct CleanupGate {
    released: Mutex<bool>,
    wake: Condvar,
}
impl CleanupGate {
    fn open(&self) {
        *self.released.lock().unwrap() = true;
        self.wake.notify_all();
    }
    fn wait(&self) {
        let mut released = self.released.lock().unwrap();
        while !*released {
            released = self.wake.wait(released).unwrap();
        }
    }
}
struct ReleaseOnExit(Arc<CleanupGate>);
impl Drop for ReleaseOnExit {
    fn drop(&mut self) {
        self.0.open();
    }
}

struct SharedOsBackend {
    owner: &'static str,
    os: Arc<Mutex<HashSet<Hold>>>,
    held: HashSet<Hold>,
    gate: Arc<CleanupGate>,
    observed: Sender<Observed>,
}
impl SharedOsBackend {
    fn dispatch(&mut self, command: InputCommand) {
        let (hold, pressed) = match command {
            InputCommand::Key(code, pressed) => (Hold::Key(code), pressed),
            InputCommand::Button(button, pressed) => (Hold::Button(button), pressed),
            _ => panic!("this fixture only injects key/button commands"),
        };
        if pressed {
            self.os.lock().unwrap().insert(hold);
            self.held.insert(hold);
            self.observed
                .send(Observed::Press(self.owner, hold))
                .unwrap();
        } else {
            self.os.lock().unwrap().remove(&hold);
            self.held.remove(&hold);
        }
    }
}
impl Drop for SharedOsBackend {
    fn drop(&mut self) {
        let _ = self.observed.send(Observed::CleanupStarted(self.owner));
        self.gate.wait();
        // Model Enigo's unconditional native key/button-up for this owner's
        // held codes; there is no OS peer token on those events.
        for hold in self.held.drain() {
            self.os.lock().unwrap().remove(&hold);
        }
        let _ = self.observed.send(Observed::CleanupFinished(self.owner));
    }
}

fn next(observed: &Receiver<Observed>) -> Observed {
    observed
        .recv_timeout(Duration::from_secs(2))
        .expect("actual worker must reach the held lifecycle boundary")
}

fn held_handoff(hold: Hold, expire: bool) {
    let registry = CompanionLeaseRegistry::default();
    let os = Arc::new(Mutex::new(HashSet::new()));
    let (events, observed) = channel();
    let old_gate = Arc::new(CleanupGate::default());
    let _unblock = ReleaseOnExit(old_gate.clone());
    let new_gate = Arc::new(CleanupGate::default());
    new_gate.open();
    registry.acquire("old-peer", 5_000, 100).unwrap();
    let make = |owner, gate: Arc<CleanupGate>| {
        let os = os.clone();
        let events = events.clone();
        NativeOwner::start_with_result_registered(
            4,
            move || {
                Ok(SharedOsBackend {
                    owner,
                    os,
                    held: HashSet::new(),
                    gate,
                    observed: events,
                })
            },
            |backend, command| {
                backend.dispatch(command);
                Ok(())
            },
            |cleanup| {
                registry
                    .register_input_cleanup(
                        owner,
                        cleanup,
                        if owner == "old-peer" { 100 } else { 5_103 },
                    )
                    .map_err(|_| InputStatus::BackendUnavailable)
            },
        )
        .unwrap()
    };
    let old = make("old-peer", old_gate.clone());
    let press = || match hold {
        Hold::Key(code) => InputCommand::Key(code, true),
        Hold::Button(button) => InputCommand::Button(button, true),
    };
    old.send(press()).unwrap();
    assert_eq!(next(&observed), Observed::Press("old-peer", hold));
    if expire {
        assert!(!registry.can_mutate("old-peer", 5_100));
    } else {
        assert!(registry.release_session("old-peer", 101));
    }
    assert_eq!(next(&observed), Observed::CleanupStarted("old-peer"));
    assert_eq!(
        registry.acquire("replacement-peer", 5_000, 5_101),
        Err(CompanionLeaseError::Busy),
        "replacement admission must stay closed while native cleanup is held"
    );
    assert!(!registry.can_mutate("replacement-peer", 5_102));
    assert!(
        os.lock().unwrap().contains(&hold),
        "cleanup has not completed yet"
    );
    old_gate.open();
    assert_eq!(next(&observed), Observed::CleanupFinished("old-peer"));
    let deadline = std::time::Instant::now() + Duration::from_secs(2);
    loop {
        match registry.acquire("replacement-peer", 5_000, 5_103) {
            Ok(_) => break,
            Err(CompanionLeaseError::Busy) if std::time::Instant::now() < deadline => {
                std::thread::yield_now()
            }
            other => panic!("cleanup acknowledgement must unblock admission: {other:?}"),
        }
    }
    // The actual retired queue is closed even if its sender handle lives.
    assert!(old.send(press()).is_err());
    drop(old);
    let replacement = make("replacement-peer", new_gate);
    replacement.send(press()).unwrap();
    assert_eq!(next(&observed), Observed::Press("replacement-peer", hold));
    assert!(registry.can_mutate("replacement-peer", 5_104));
    assert!(
        os.lock().unwrap().contains(&hold),
        "no old cleanup may release replacement input"
    );
    drop(replacement);
}

#[test]
fn retired_worker_cannot_release_replacement_peers_held_key() {
    held_handoff(Hold::Key(17), false);
}

#[test]
fn retired_worker_cannot_release_replacement_peers_held_mouse_button() {
    held_handoff(Hold::Button(0), false);
}

#[test]
fn expired_worker_cannot_release_replacement_peers_held_key() {
    held_handoff(Hold::Key(17), true);
}
#[test]
fn expired_worker_cannot_release_replacement_peers_held_mouse_button() {
    held_handoff(Hold::Button(0), true);
}

#[test]
fn retired_owner_is_rejected_before_backend_creation_or_first_injection() {
    let registry = CompanionLeaseRegistry::default();
    registry.acquire("retired-peer", 5_000, 100).unwrap();
    assert!(registry.release_session("retired-peer", 101));
    let created = Arc::new(AtomicBool::new(false));
    let worker_created = created.clone();
    let result = NativeOwner::start_with_result_registered(
        4,
        move || {
            worker_created.store(true, Ordering::Release);
            Ok(())
        },
        |_, _| Ok(()),
        |cleanup| {
            registry
                .register_input_cleanup("retired-peer", cleanup, 102)
                .map_err(|_| InputStatus::BackendUnavailable)
        },
    );
    assert!(matches!(result, Err(InputStatus::BackendUnavailable)));
    assert!(
        !created.load(Ordering::Acquire),
        "rejected ownership cannot even create an injectable backend"
    );
    assert!(registry.acquire("replacement-peer", 5_000, 103).is_ok());
}

#[test]
fn registration_closes_startup_retirement_gap_before_first_injection() {
    let registry = Arc::new(CompanionLeaseRegistry::default());
    registry.acquire("starting-peer", 5_000, 100).unwrap();
    let gate = Arc::new(CleanupGate::default());
    let _unblock = ReleaseOnExit(gate.clone());
    let (entered, starting) = channel();
    let registry_worker = registry.clone();
    let gate_worker = gate.clone();
    let constructor = std::thread::spawn(move || {
        NativeOwner::start_with_result_registered(
            4,
            move || {
                entered.send(()).unwrap();
                gate_worker.wait();
                Ok(())
            },
            |_, _| panic!("retirement before startup completion must never dispatch queued input"),
            |cleanup| {
                registry_worker
                    .register_input_cleanup("starting-peer", cleanup, 100)
                    .map_err(|_| InputStatus::BackendUnavailable)
            },
        )
    });
    starting.recv_timeout(Duration::from_secs(2)).unwrap();
    assert!(registry.release_session("starting-peer", 101));
    assert_eq!(
        registry.acquire("replacement-peer", 5_000, 102),
        Err(CompanionLeaseError::Busy)
    );
    gate.open();
    let old = constructor.join().unwrap().unwrap();
    assert!(old.send(InputCommand::Key(17, true)).is_err());
    let deadline = std::time::Instant::now() + Duration::from_secs(2);
    loop {
        match registry.acquire("replacement-peer", 5_000, 103) {
            Ok(_) => break,
            Err(CompanionLeaseError::Busy) if std::time::Instant::now() < deadline => {
                std::thread::yield_now()
            }
            other => panic!("completed backend destruction must unblock admission: {other:?}"),
        }
    }
    drop(old);
}

fn takeover_fixture(
    gate: Arc<CleanupGate>,
) -> (
    CompanionLeaseRegistry,
    NativeOwner,
    Arc<Mutex<HashSet<Hold>>>,
    Receiver<Observed>,
) {
    use crate::session_media::companion_lease::DeviceClaim;
    let registry = CompanionLeaseRegistry::default();
    registry.bind_device("stale-phone", DeviceClaim::for_device("phone").unwrap());
    registry.acquire("stale-phone", 30_000, 100).unwrap();
    let os = Arc::new(Mutex::new(HashSet::new()));
    let (events, observed) = channel();
    let backend_os = os.clone();
    let stale = NativeOwner::start_with_result_registered(
        4,
        move || {
            Ok(SharedOsBackend {
                owner: "stale-phone",
                os: backend_os,
                held: HashSet::new(),
                gate,
                observed: events,
            })
        },
        |backend, command| {
            backend.dispatch(command);
            Ok(())
        },
        |cleanup| {
            registry
                .register_input_cleanup("stale-phone", cleanup, 100)
                .map_err(|_| InputStatus::BackendUnavailable)
        },
    )
    .unwrap();
    stale.send(InputCommand::Key(17, true)).unwrap();
    assert_eq!(
        next(&observed),
        Observed::Press("stale-phone", Hold::Key(17))
    );
    registry.bind_device("fresh-phone", DeviceClaim::for_device("phone").unwrap());
    (registry, stale, os, observed)
}

#[test]
fn same_device_takeover_waits_for_the_stale_workers_key_release() {
    let gate = Arc::new(CleanupGate::default());
    let _unblock = ReleaseOnExit(gate.clone());
    let (registry, stale, os, observed) = takeover_fixture(gate.clone());
    let opener = std::thread::spawn({
        let gate = gate.clone();
        move || {
            std::thread::sleep(Duration::from_millis(20));
            gate.open();
        }
    });
    // No retry needed: the takeover retires the stale worker and waits for it.
    registry.acquire("fresh-phone", 30_000, 200).unwrap();
    opener.join().unwrap();
    assert_eq!(next(&observed), Observed::CleanupStarted("stale-phone"));
    assert_eq!(next(&observed), Observed::CleanupFinished("stale-phone"));
    assert!(
        os.lock().unwrap().is_empty(),
        "the stale session's held key is released before the new owner gets control"
    );
    assert!(stale.send(InputCommand::Key(17, true)).is_err());
    assert!(registry.can_mutate("fresh-phone", 201));
    assert!(!registry.can_mutate("stale-phone", 201));
}

#[test]
fn same_device_takeover_fails_closed_while_stale_cleanup_is_stuck() {
    let gate = Arc::new(CleanupGate::default());
    let _unblock = ReleaseOnExit(gate.clone());
    let (registry, _stale, os, observed) = takeover_fixture(gate.clone());
    assert_eq!(
        registry.acquire("fresh-phone", 30_000, 200),
        Err(CompanionLeaseError::Busy),
        "never two injectors: a stuck native release keeps admission closed"
    );
    assert_eq!(next(&observed), Observed::CleanupStarted("stale-phone"));
    assert!(os.lock().unwrap().contains(&Hold::Key(17)));
    // The stale lease is already retired, so the next attempt after cleanup wins.
    assert!(!registry.can_mutate("stale-phone", 201));
    gate.open();
    assert_eq!(next(&observed), Observed::CleanupFinished("stale-phone"));
    let deadline = std::time::Instant::now() + Duration::from_secs(2);
    loop {
        match registry.acquire("fresh-phone", 30_000, 202) {
            Ok(_) => break,
            Err(CompanionLeaseError::Busy) if std::time::Instant::now() < deadline => {
                std::thread::yield_now()
            }
            other => panic!("finished cleanup must admit the replacement: {other:?}"),
        }
    }
}
