//! Bounded in-flight work with a per-source cap.
//!
//! Used for state a remote peer can create before it has authenticated
//! (QUIC handshakes, pre-authentication sessions): a total bound keeps memory
//! finite, and a per-source bound keeps one address from consuming the whole
//! budget. IPv6 sources are grouped by /64, the smallest allocation a single
//! peer typically controls; IPv4-mapped IPv6 addresses count as IPv4.
use std::collections::HashMap;
use std::net::{IpAddr, Ipv6Addr};
use std::sync::Arc;

use parking_lot::Mutex;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BudgetExceeded {
    /// Every slot is in use.
    Total,
    /// This source already holds its share.
    Source,
}

struct State {
    in_flight: usize,
    by_source: HashMap<IpAddr, usize>,
}

struct Inner {
    total: usize,
    per_source: usize,
    state: Mutex<State>,
}

#[derive(Clone)]
pub struct SourceBudget {
    inner: Arc<Inner>,
}

/// Holds one slot until dropped.
pub struct SourcePermit {
    inner: Arc<Inner>,
    source: IpAddr,
}

impl std::fmt::Debug for SourcePermit {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("SourcePermit")
            .field("source", &self.source)
            .finish()
    }
}

/// The key a source is accounted under.
pub fn source_key(address: IpAddr) -> IpAddr {
    match address {
        IpAddr::V4(_) => address,
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => IpAddr::V4(v4),
            None => {
                let mut segments = v6.segments();
                segments[4..].fill(0);
                IpAddr::V6(Ipv6Addr::from(segments))
            }
        },
    }
}

impl SourceBudget {
    pub fn new(total: usize, per_source: usize) -> Self {
        Self {
            inner: Arc::new(Inner {
                total,
                per_source,
                state: Mutex::new(State {
                    in_flight: 0,
                    by_source: HashMap::new(),
                }),
            }),
        }
    }

    pub fn try_acquire(&self, address: IpAddr) -> Result<SourcePermit, BudgetExceeded> {
        let source = source_key(address);
        let mut state = self.inner.state.lock();
        if state.in_flight >= self.inner.total {
            return Err(BudgetExceeded::Total);
        }
        let held = state.by_source.entry(source).or_insert(0);
        if *held >= self.inner.per_source {
            return Err(BudgetExceeded::Source);
        }
        *held += 1;
        state.in_flight += 1;
        Ok(SourcePermit {
            inner: self.inner.clone(),
            source,
        })
    }

    pub fn in_flight(&self) -> usize {
        self.inner.state.lock().in_flight
    }
}

impl Drop for SourcePermit {
    fn drop(&mut self) {
        let mut state = self.inner.state.lock();
        state.in_flight = state.in_flight.saturating_sub(1);
        if let Some(held) = state.by_source.get_mut(&self.source) {
            *held = held.saturating_sub(1);
            if *held == 0 {
                state.by_source.remove(&self.source);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(raw: &str) -> IpAddr {
        raw.parse().unwrap()
    }

    #[test]
    fn one_source_cannot_take_the_whole_budget() {
        let budget = SourceBudget::new(4, 2);
        let first = budget.try_acquire(ip("192.0.2.1")).unwrap();
        let _second = budget.try_acquire(ip("192.0.2.1")).unwrap();
        assert_eq!(
            budget.try_acquire(ip("192.0.2.1")).unwrap_err(),
            BudgetExceeded::Source
        );
        // Other sources still get in until the total is reached.
        let _third = budget.try_acquire(ip("192.0.2.2")).unwrap();
        let _fourth = budget.try_acquire(ip("192.0.2.3")).unwrap();
        assert_eq!(
            budget.try_acquire(ip("192.0.2.4")).unwrap_err(),
            BudgetExceeded::Total
        );
        // Releasing returns the slot to both the source and the total.
        drop(first);
        assert_eq!(budget.in_flight(), 3);
        assert!(budget.try_acquire(ip("192.0.2.1")).is_ok());
    }

    #[test]
    fn ipv6_is_grouped_by_prefix_and_mapped_ipv4_counts_as_ipv4() {
        let budget = SourceBudget::new(16, 1);
        let _held = budget.try_acquire(ip("2001:db8:1:2::1")).unwrap();
        assert_eq!(
            budget.try_acquire(ip("2001:db8:1:2:ffff::9")).unwrap_err(),
            BudgetExceeded::Source
        );
        assert!(budget.try_acquire(ip("2001:db8:1:3::1")).is_ok());
        let _v4 = budget.try_acquire(ip("198.51.100.7")).unwrap();
        assert_eq!(
            budget.try_acquire(ip("::ffff:198.51.100.7")).unwrap_err(),
            BudgetExceeded::Source
        );
    }
}
