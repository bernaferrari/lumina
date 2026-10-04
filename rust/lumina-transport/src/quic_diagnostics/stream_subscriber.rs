use super::{driver_id, driver_poll, enabled};
use lumina_core::stage_trace::{Outcome, Span, Stage};
use std::fmt::{self, Write as _};
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::OnceLock;
use tracing::callsite::Identifier;
use tracing::field::{Field, Visit};
use tracing::span::{Attributes, Id, Record};
use tracing::subscriber::Interest;
use tracing::{Dispatch, Event, Metadata, Subscriber};
use tracing_core::span::Current;

/// Scoped to Quinn's driver futures. Ordinary events and span lifetimes forward
/// to the original dispatcher; no global subscriber replacement/filter change.
pub(super) struct StreamSubscriber {
    forward: Dispatch,
    prepared_interest: OriginalCallsite,
    ingress_interest: OriginalCallsite,
}
#[derive(Default)]
struct OriginalCallsite {
    id: OnceLock<Identifier>,
    interest: AtomicU8,
}
impl StreamSubscriber {
    pub(super) fn new(forward: Dispatch) -> Self {
        Self {
            forward,
            prepared_interest: OriginalCallsite::default(),
            ingress_interest: OriginalCallsite::default(),
        }
    }

    fn interest(&self, stage: Stage) -> &OriginalCallsite {
        match stage {
            Stage::QuicStreamPrepared => &self.prepared_interest,
            _ => &self.ingress_interest,
        }
    }

    fn accepted(&self, metadata: &Metadata<'_>) -> Option<Stage> {
        let stage = stream_callsite(metadata)?;
        self.interest(stage)
            .id
            .get()
            .filter(|id| *id == &metadata.callsite())
            .map(|_| stage)
    }

    fn original_enabled(&self, metadata: &Metadata<'_>, stage: Stage) -> bool {
        match self.interest(stage).interest.load(Ordering::Acquire) {
            1 => true,
            3 => false,
            _ => self.forward.enabled(metadata),
        }
    }
}
impl Subscriber for StreamSubscriber {
    fn register_callsite(&self, metadata: &'static Metadata<'static>) -> Interest {
        // Span matchers/layer filters may require this registration even when
        // the process-wide dispatcher has also registered the original logger.
        let original = self.forward.register_callsite(metadata);
        if let Some(stage) = stream_callsite(metadata) {
            let slot = self.interest(stage);
            if slot.id.get_or_init(|| metadata.callsite()) != &metadata.callsite() {
                // Two exact current production callsites, not an open-ended
                // family of metadata with similar field names.
                return original;
            }
            slot.interest.store(
                if original.is_always() {
                    1
                } else if original.is_never() {
                    3
                } else {
                    2
                },
                Ordering::Release,
            );
            Interest::sometimes()
        } else {
            original
        }
    }
    fn max_level_hint(&self) -> Option<tracing::level_filters::LevelFilter> {
        Some(tracing::level_filters::LevelFilter::TRACE)
    }
    fn enabled(&self, metadata: &Metadata<'_>) -> bool {
        match self.accepted(metadata) {
            Some(stage) => enabled() || self.original_enabled(metadata, stage),
            None => self.forward.enabled(metadata),
        }
    }
    fn new_span(&self, attributes: &Attributes<'_>) -> Id {
        self.forward.new_span(attributes)
    }
    fn record(&self, span: &Id, values: &Record<'_>) {
        self.forward.record(span, values);
    }
    fn record_follows_from(&self, span: &Id, follows: &Id) {
        self.forward.record_follows_from(span, follows);
    }
    fn enter(&self, span: &Id) {
        self.forward.enter(span);
    }
    fn exit(&self, span: &Id) {
        self.forward.exit(span);
    }
    fn clone_span(&self, id: &Id) -> Id {
        self.forward.clone_span(id)
    }
    fn try_close(&self, id: Id) -> bool {
        self.forward.try_close(id)
    }
    fn current_span(&self) -> Current {
        self.forward.current_span()
    }
    fn event(&self, event: &Event<'_>) {
        if enabled() {
            if let Some(stage) = self.accepted(event.metadata()) {
                let mut fields = StreamFields::default();
                event.record(&mut fields);
                if let (Some(stream), Some(offset), Some(length)) =
                    (fields.id, fields.offset, fields.length)
                {
                    let owner = driver_id();
                    if owner != 0 {
                        Span::start(stage, owner, 0)
                            .finish(Outcome::Success, [stream, offset, length, driver_poll()]);
                    }
                }
            }
        }
        // Ordinary events reach this adapter only after original interest /
        // enabled checks. Forced TRACE metadata must separately respect the
        // original decision. Dispatch::event also calls original event_enabled.
        let forward = match self.accepted(event.metadata()) {
            Some(stage) => self.original_enabled(event.metadata(), stage),
            None => true,
        };
        if forward {
            self.forward.event(event);
        }
    }
}

fn stream_callsite(metadata: &Metadata<'_>) -> Option<Stage> {
    if !metadata.is_event()
        || metadata.level() != &tracing::Level::TRACE
        || metadata.target() != metadata.module_path()?
    {
        return None;
    }
    let fields = metadata.fields();
    if fields.iter().count() != 5
        || fields.field("message").is_none()
        || fields.field("id").is_none()
        || fields.field("len").is_none()
        || fields.field("fin").is_none()
    {
        return None;
    }
    match metadata.module_path()? {
        "quinn_proto::connection::streams::state" if fields.field("off").is_some() => {
            Some(Stage::QuicStreamPrepared)
        }
        "quinn_proto::connection" if fields.field("offset").is_some() => {
            Some(Stage::QuicStreamIngress)
        }
        _ => None,
    }
}

#[derive(Default)]
struct StreamFields {
    id: Option<u64>,
    offset: Option<u64>,
    length: Option<u64>,
}
impl Visit for StreamFields {
    fn record_u64(&mut self, field: &Field, value: u64) {
        match field.name() {
            "off" | "offset" => self.offset = Some(value),
            "len" => self.length = Some(value),
            _ => {}
        }
    }
    fn record_debug(&mut self, field: &Field, value: &dyn fmt::Debug) {
        if field.name() != "id" {
            return;
        }
        // Only the trusted callsite's StreamId Display is formatted. A fixed
        // stack buffer prevents unbounded fields or formatting allocations.
        let mut text = StackText::default();
        if write!(&mut text, "{value:?}").is_ok() {
            self.id = parse_stream_id(text.as_str());
        }
    }
}

struct StackText {
    bytes: [u8; 64],
    used: usize,
}
impl Default for StackText {
    fn default() -> Self {
        Self {
            bytes: [0; 64],
            used: 0,
        }
    }
}
impl StackText {
    fn as_str(&self) -> &str {
        std::str::from_utf8(&self.bytes[..self.used]).unwrap_or("")
    }
}
impl fmt::Write for StackText {
    fn write_str(&mut self, value: &str) -> fmt::Result {
        let end = self
            .used
            .checked_add(value.len())
            .filter(|end| *end <= self.bytes.len())
            .ok_or(fmt::Error)?;
        self.bytes[self.used..end].copy_from_slice(value.as_bytes());
        self.used = end;
        Ok(())
    }
}

pub(super) fn parse_stream_id(value: &str) -> Option<u64> {
    let (side, rest) = if let Some(rest) = value.strip_prefix("client ") {
        (0u64, rest)
    } else {
        (1u64, value.strip_prefix("server ")?)
    };
    let (direction, index) = if let Some(rest) = rest.strip_prefix("bidirectional stream ") {
        (0u64, rest)
    } else {
        (2u64, rest.strip_prefix("unidirectional stream ")?)
    };
    if index.is_empty() || !index.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    let index: u64 = index.parse().ok()?;
    if index > (u64::MAX >> 2) {
        return None;
    }
    Some((index << 2) | direction | side)
}
