//! Bound unread video independently of the connection's bulk-data window.
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use tokio::time::{self, Instant};

const MAGIC: [u8; 4] = *b"LURC";
const WAIT_LIMIT: Duration = Duration::from_secs(5);

pub(crate) fn record(sequence: u64) -> [u8; 12] {
    let mut record = [0; 12];
    record[..4].copy_from_slice(&MAGIC);
    record[4..].copy_from_slice(&sequence.to_le_bytes());
    record
}

pub(crate) fn allowance(rtt: Duration, fps: u32) -> u64 {
    // One bandwidth-delay product plus one frame, with bounded memory even
    // when a path reports an extreme RTT. LAN starts with two outstanding frames.
    ((rtt.as_secs_f64() * f64::from(fps.clamp(1, 240))).ceil() as u64)
        .saturating_add(1)
        .clamp(2, 12)
}

pub(crate) enum Feedback {
    Disabled,
    Unbound,
    Sending(Window),
    Receiving(u64),
    Failed,
}

impl Feedback {
    pub fn sender(&mut self) -> Result<&mut Window> {
        if matches!(self, Self::Unbound) {
            *self = Self::Sending(Window::default());
        }
        match self {
            Self::Sending(window) => Ok(window),
            _ => Err(LuminaError::Transport(
                "video stream is not a live sender".into(),
            )),
        }
    }

    pub fn receiver(&mut self) -> Result<&mut u64> {
        if matches!(self, Self::Unbound) {
            *self = Self::Receiving(0);
        }
        match self {
            Self::Receiving(sequence) => Ok(sequence),
            _ => Err(LuminaError::Transport(
                "video stream is not a live receiver".into(),
            )),
        }
    }
}

#[derive(Default)]
pub(crate) struct Window {
    sent: u64,
    received: u64,
    partial: [u8; 12],
    position: usize,
    // Diagnostic byte position; receipt parsing and the wire format are unchanged.
    read_offset: u64,
    waiting_since: Option<Instant>,
}

impl Window {
    pub fn trace_counters(&self, allowance: u64) -> [u64; 4] {
        [self.sent, self.received, allowance, self.position as u64]
    }

    pub fn pause(&mut self) {
        self.waiting_since = None;
    }
    pub fn sent(&mut self) -> Result<()> {
        self.sent = self
            .sent
            .checked_add(1)
            .ok_or_else(|| LuminaError::Transport("video receipt sequence exhausted".into()))?;
        Ok(())
    }

    fn acknowledge(&mut self, record: &[u8; 12]) -> Result<()> {
        if record[..4] != MAGIC {
            return Err(LuminaError::Transport("invalid video receipt".into()));
        }
        let sequence = u64::from_le_bytes([
            record[4], record[5], record[6], record[7], record[8], record[9], record[10],
            record[11],
        ]);
        if sequence == 0 || sequence > self.sent {
            return Err(LuminaError::Transport(
                "receipt acknowledges unsent video".into(),
            ));
        }
        self.received = self.received.max(sequence);
        Ok(())
    }

    /// Progress lives in the window, so a select cancellation cannot discard
    /// half a receipt. The deadline also survives cancellation and duplicate ACKs.
    pub async fn ready(
        &mut self,
        stream: &mut quinn::RecvStream,
        allowance: u64,
        trace_owner: u64,
        diagnostics: Option<&std::sync::Arc<crate::quic_diagnostics::ConnectionProbe>>,
    ) -> Result<()> {
        while self.sent - self.received >= allowance {
            let deadline = *self.waiting_since.get_or_insert_with(Instant::now) + WAIT_LIMIT;
            // Tokio can complete an immediately ready read even after its
            // timeout. Buffered duplicate receipts must not extend this budget.
            if Instant::now() >= deadline {
                return Err(LuminaError::Transport(
                    "viewer stopped reading video".into(),
                ));
            }
            let span = lumina_core::stage_trace::Span::start(
                lumina_core::stage_trace::Stage::ReceiptRead,
                trace_owner,
                0,
            )
            .detail(self.trace_counters(allowance));
            let stream_id = u64::from(stream.id());
            let read = time::timeout_at(
                deadline,
                crate::quic_diagnostics::receipt_read(
                    stream.read(&mut self.partial[self.position..]),
                    diagnostics,
                    trace_owner,
                    stream_id,
                    self.read_offset,
                ),
            )
            .await;
            let count_read = match &read {
                Ok(Ok(Some(count))) => *count,
                _ => 0,
            };
            span.finish(
                if matches!(&read, Ok(Ok(Some(_)))) {
                    lumina_core::stage_trace::Outcome::Success
                } else {
                    lumina_core::stage_trace::Outcome::Error
                },
                [
                    self.sent,
                    self.received,
                    allowance,
                    (self.position + count_read) as u64,
                ],
            );
            let count = read
                .map_err(|_| LuminaError::Transport("viewer stopped reading video".into()))?
                .map_err(|error| LuminaError::Transport(error.to_string()))?
                .ok_or_else(|| LuminaError::Transport("video receipts closed".into()))?;
            self.position += count;
            if diagnostics.is_some() && crate::quic_diagnostics::enabled() {
                let start = self.read_offset;
                self.read_offset = self.read_offset.saturating_add(count as u64);
                lumina_core::stage_trace::Span::start(
                    lumina_core::stage_trace::Stage::ReceiptReadRange,
                    trace_owner,
                    0,
                )
                .finish(
                    lumina_core::stage_trace::Outcome::Success,
                    [stream_id, start, self.read_offset, self.position as u64],
                );
            }
            if self.position == self.partial.len() {
                let record = self.partial;
                self.acknowledge(&record)?;
                self.position = 0;
            }
        }
        self.waiting_since = None;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn window_adapts_to_rtt_and_fps_with_a_memory_bound() {
        assert_eq!(allowance(Duration::from_millis(10), 60), 2);
        assert_eq!(allowance(Duration::from_millis(100), 60), 7);
        assert_eq!(allowance(Duration::from_millis(100), 30), 4);
        assert_eq!(allowance(Duration::from_secs(1000), u32::MAX), 12);
    }

    #[test]
    fn duplicate_receipts_do_not_create_credit_and_future_receipts_are_rejected() {
        let mut window = Window::default();
        window.sent().unwrap();
        window.sent().unwrap();
        window.acknowledge(&record(1)).unwrap();
        window.acknowledge(&record(1)).unwrap();
        assert_eq!(window.sent - window.received, 1);
        assert!(window.acknowledge(&record(0)).is_err());
        assert!(window.acknowledge(&record(3)).is_err());
        let mut malformed = record(2);
        malformed[0] ^= 1;
        assert!(window.acknowledge(&malformed).is_err());
        window.acknowledge(&record(2)).unwrap();
        assert_eq!(window.sent - window.received, 0);
    }
}
