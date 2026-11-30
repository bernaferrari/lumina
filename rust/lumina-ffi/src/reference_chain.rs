//! Bounded recovery shared by one receiver and its decoder, never a facade.

#[cfg(feature = "software-decode")]
use std::collections::VecDeque;
use std::sync::Arc;
use std::time::{Duration, Instant};

use parking_lot::Mutex;

use crate::transport_registry::TransportLease;

const RETRY_INTERVAL: Duration = Duration::from_millis(500);
const SEND_DEADLINE: Duration = Duration::from_millis(400);
#[cfg(feature = "software-decode")]
const MAX_KEYFRAME_CANDIDATES: usize = 64;

pub(crate) struct ChainRecovery {
    transport: TransportLease,
    trace_owner: u64,
    state: Mutex<RecoveryState>,
}

#[derive(Default)]
struct RecoveryState {
    latest_broken: Option<u64>,
    healthy_epoch: Option<u64>,
    last: Option<Request>,
    pending: Option<u64>,
    next_id: u64,
    #[cfg(feature = "software-decode")]
    candidates: VecDeque<KeyframeCandidate>,
    #[cfg(feature = "software-decode")]
    decoder_reference: Option<lumina_decode::DecoderReferenceIdentity>,
    #[cfg(feature = "software-decode")]
    last_input_pts: Option<u64>,
}

struct Request {
    id: u64,
    /// Only the software decoder confirms a trusted picture, which fulfils
    /// requests for this epoch or older.
    #[cfg(feature = "software-decode")]
    epoch: u64,
    submitted: Instant,
    fulfilled: bool,
}

#[cfg(feature = "software-decode")]
struct KeyframeCandidate {
    epoch: u64,
    pts: u64,
}

impl ChainRecovery {
    pub(crate) fn new(transport: TransportLease, trace_owner: u64) -> Arc<Self> {
        Arc::new(Self {
            transport,
            trace_owner,
            state: Mutex::new(RecoveryState::default()),
        })
    }

    pub(crate) fn broken(self: &Arc<Self>, epoch: u64) {
        if !crate::engine::transport_is_current(&self.transport) {
            return;
        }
        let mut state = self.state.lock();
        if state.healthy_epoch.is_some_and(|healthy| epoch <= healthy) {
            return;
        }
        state.latest_broken = Some(state.latest_broken.map_or(epoch, |old| old.max(epoch)));
        drop(state);
        self.request_if_needed();
    }

    #[cfg(feature = "software-decode")]
    pub(crate) fn synchronize_decoder(
        &self,
        reference: Option<lumina_decode::DecoderReferenceIdentity>,
    ) {
        let mut state = self.state.lock();
        if reference != state.decoder_reference {
            state.candidates.clear();
            state.healthy_epoch = None;
            state.decoder_reference = reference;
        }
    }

    #[cfg(feature = "software-decode")]
    pub(crate) fn submitted_input(&self, epoch: u64, pts: u64, keyframe: bool) {
        if !crate::engine::transport_is_current(&self.transport) {
            return;
        }
        let mut state = self.state.lock();
        let fresh = state.last_input_pts.is_none_or(|last| pts > last);
        state.last_input_pts = Some(state.last_input_pts.map_or(pts, |last| last.max(pts)));
        if keyframe && fresh && state.decoder_reference.is_some() {
            // Keep older NoOutput candidates when a newer AU is submitted.
            // Eviction can withhold proof; it can never certify an unrelated output.
            if state.candidates.len() == MAX_KEYFRAME_CANDIDATES {
                state.candidates.pop_front();
            }
            state.candidates.push_back(KeyframeCandidate { epoch, pts });
        }
    }

    #[cfg(feature = "software-decode")]
    pub(crate) fn decoded(self: &Arc<Self>, picture: &crate::viewer_pump::DecodedPicture) {
        if !crate::engine::transport_is_current(&self.transport) {
            return;
        }
        let mut state = self.state.lock();
        if picture.reference().is_none() || picture.reference() != state.decoder_reference {
            return;
        }
        let Some(index) = state
            .candidates
            .iter()
            .position(|candidate| candidate.pts == picture.timestamp_us())
        else {
            return;
        };
        let Some(candidate) = state.candidates.remove(index) else {
            return;
        };
        state.healthy_epoch = Some(
            state
                .healthy_epoch
                .map_or(candidate.epoch, |old| old.max(candidate.epoch)),
        );
        if state
            .latest_broken
            .is_some_and(|epoch| epoch <= candidate.epoch)
        {
            state.latest_broken = None;
        }
        if let Some(request) = state
            .last
            .as_mut()
            .filter(|request| request.epoch <= candidate.epoch)
        {
            // Newer trusted chains cover older requests, never the reverse.
            request.fulfilled = true;
        }
        drop(state);
        self.request_if_needed();
    }

    #[cfg(any(feature = "software-decode", feature = "webrtc"))]
    pub(crate) fn tick(self: &Arc<Self>) {
        // NoOutput is not evidence of a break. Only retry a break already known
        // to this exact owner, using the unchanged unfulfilled retry interval.
        self.request_if_needed();
    }

    fn request_if_needed(self: &Arc<Self>) {
        if !crate::engine::transport_is_current(&self.transport) {
            return;
        }
        let mut state = self.state.lock();
        #[cfg(feature = "software-decode")]
        let Some(epoch) = state.latest_broken else {
            return;
        };
        #[cfg(not(feature = "software-decode"))]
        if state.latest_broken.is_none() {
            return;
        }
        let trace = lumina_core::stage_trace::Span::start(
            lumina_core::stage_trace::Stage::RecoveryEnqueue,
            self.trace_owner,
            0,
        );
        if state.pending.is_some()
            || state
                .last
                .as_ref()
                .is_some_and(|last| !last.fulfilled && last.submitted.elapsed() < RETRY_INTERVAL)
        {
            trace.finish(lumina_core::stage_trace::Outcome::Rejected, [1, 0, 0, 0]);
            return;
        }
        let Some(id) = state.next_id.checked_add(1) else {
            return;
        };
        state.next_id = id;
        state.pending = Some(id);
        state.last = Some(Request {
            id,
            #[cfg(feature = "software-decode")]
            epoch,
            submitted: Instant::now(),
            fulfilled: false,
        });
        drop(state);
        let owner = Arc::clone(self);
        if crate::video_recovery::spawn_for_transport(&self.transport, SEND_DEADLINE, move || {
            owner.sent(id);
        })
        .is_ok()
        {
            // This remains enqueue admission, not peer delivery or recovery.
            trace.finish(lumina_core::stage_trace::Outcome::Success, [0; 4]);
        } else {
            let mut state = self.state.lock();
            if state.pending == Some(id) {
                state.pending = None;
                if state.last.as_ref().is_some_and(|last| last.id == id) {
                    state.last = None;
                }
            }
            trace.finish(lumina_core::stage_trace::Outcome::Rejected, [2, 0, 0, 0]);
        }
    }

    fn sent(self: &Arc<Self>, id: u64) {
        let mut state = self.state.lock();
        if state.pending != Some(id) {
            return;
        }
        state.pending = None;
        // Only a validated keyframe can refill the request opportunity. A send
        // completion or a timeout does not itself prove the chain recovered.
        let fulfilled = state
            .last
            .as_ref()
            .is_some_and(|last| last.id == id && last.fulfilled);
        drop(state);
        if fulfilled {
            self.request_if_needed();
        }
    }

    #[cfg(all(test, feature = "software-decode"))]
    pub(crate) fn last_submission(&self) -> Option<Instant> {
        self.state
            .lock()
            .last
            .as_ref()
            .map(|request| request.submitted)
    }
}
