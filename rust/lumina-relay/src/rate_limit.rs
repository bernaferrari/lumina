//! Network-source rate limiting.
//!
//! Buckets are keyed by *network*, not by full address: an IPv4 client is one
//! /32, an IPv6 client is its /64 (a single subscriber routinely owns a whole
//! /64, so keying by full address would let it rotate addresses for free), and
//! every IPv6 /64 also draws from a larger aggregate budget for its /48 (a
//! typical site allocation) so one site cannot mint thousands of /64 buckets.
//! IPv4-mapped IPv6 addresses are folded back to IPv4.
//!
//! The limiter has its own mutex, separate from the relay's session state
//! lock, and each bucket is an O(1) sliding-window counter, so unauthenticated
//! traffic that is about to be rejected never contends with session updates.

use std::collections::HashMap;
use std::net::{IpAddr, Ipv6Addr};
use std::time::{Duration, Instant};

use parking_lot::Mutex;

/// Upper bound on tracked buckets. When the table is full and pruning frees
/// nothing, new sources are refused (fail closed) rather than growing memory.
pub const MAX_BUCKETS: usize = 65_536;
/// Budget shared by every request reaching the relay within one window.
pub const GLOBAL_BUDGET: u64 = 12_000;
/// Window of the global budget.
pub const GLOBAL_WINDOW: Duration = Duration::from_secs(60);
/// An IPv6 /48 may spend this many times the per-/64 budget.
pub const IPV6_SITE_MULTIPLIER: u64 = 4;

/// Network a rate-limit decision is charged to.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SourceKey {
    /// IPv4 /32 or IPv6 /64.
    pub subnet: String,
    /// IPv6 /48 aggregate (absent for IPv4).
    pub site: Option<String>,
}

impl SourceKey {
    /// Derive the bucket keys for a client address string. Unparseable input
    /// shares one "unknown" bucket.
    pub fn from_ip_str(ip: &str) -> Self {
        match ip.trim().parse::<IpAddr>() {
            Ok(ip) => Self::from_ip(ip),
            Err(_) => Self {
                subnet: "unknown".into(),
                site: None,
            },
        }
    }

    pub fn from_ip(ip: IpAddr) -> Self {
        match canonical_ip(ip) {
            IpAddr::V4(v4) => Self {
                subnet: format!("{v4}/32"),
                site: None,
            },
            IpAddr::V6(v6) => {
                let bits = u128::from(v6);
                Self {
                    subnet: format!("{}/64", Ipv6Addr::from(bits & (!0u128 << 64))),
                    site: Some(format!("{}/48", Ipv6Addr::from(bits & (!0u128 << 80)))),
                }
            }
        }
    }
}

/// Fold IPv4-mapped IPv6 (`::ffff:a.b.c.d`) back to IPv4 so a dual-stack
/// socket cannot give one client two budgets.
pub fn canonical_ip(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v6) => v6
            .to_ipv4_mapped()
            .map(IpAddr::V4)
            .unwrap_or(IpAddr::V6(v6)),
        v4 => v4,
    }
}

/// Sliding-window counter: the previous window's count is weighted by how much
/// of it still overlaps the sliding window ending now.
#[derive(Clone, Copy, Debug)]
struct Bucket {
    window_start: Instant,
    current: u64,
    previous: u64,
}

impl Bucket {
    fn new(now: Instant) -> Self {
        Self {
            window_start: now,
            current: 0,
            previous: 0,
        }
    }

    fn roll(&mut self, now: Instant, window: Duration) {
        let elapsed = now.saturating_duration_since(self.window_start);
        if elapsed >= window * 2 {
            self.previous = 0;
            self.current = 0;
            self.window_start = now;
        } else if elapsed >= window {
            self.previous = self.current;
            self.current = 0;
            self.window_start += window;
        }
    }

    fn estimate(&self, now: Instant, window: Duration) -> f64 {
        let into = now
            .saturating_duration_since(self.window_start)
            .as_secs_f64();
        let overlap = (1.0 - into / window.as_secs_f64()).clamp(0.0, 1.0);
        self.previous as f64 * overlap + self.current as f64
    }

    fn idle(&self, now: Instant, window: Duration) -> bool {
        now.saturating_duration_since(self.window_start) >= window * 2
    }
}

/// Shared limiter. Cheap to call; never touches the session-state lock.
#[derive(Default)]
pub struct RateLimiter {
    buckets: Mutex<HashMap<String, (Bucket, Duration)>>,
}

impl RateLimiter {
    pub fn new() -> Self {
        Self::default()
    }

    /// Charge one request from `ip` against `scope` with a budget of `max`
    /// requests per `window`. Returns `true` when the request must be refused.
    /// Also charges the IPv6 /48 aggregate and the global budget.
    pub fn check(&self, scope: &str, ip: &str, max: u64, window: Duration) -> bool {
        let key = SourceKey::from_ip_str(ip);
        let now = Instant::now();
        let mut buckets = self.buckets.lock();
        let mut keys = vec![(format!("{scope}/{max}/{}", key.subnet), max, window)];
        if let Some(site) = &key.site {
            keys.push((
                format!("{scope}/{max}/{site}"),
                max.saturating_mul(IPV6_SITE_MULTIPLIER),
                window,
            ));
        }
        keys.push(("global".to_string(), GLOBAL_BUDGET, GLOBAL_WINDOW));

        let missing = keys
            .iter()
            .filter(|(name, _, _)| !buckets.contains_key(name))
            .count();
        if missing > 0 && buckets.len() + missing > MAX_BUCKETS {
            buckets.retain(|_, (bucket, window)| !bucket.idle(now, *window));
            if buckets.len() + missing > MAX_BUCKETS {
                return true;
            }
        }
        // Decide on every bucket first, then charge, so a refused request
        // does not consume budget in the buckets that would have allowed it.
        for (name, budget, window) in &keys {
            let entry = buckets
                .entry(name.clone())
                .or_insert_with(|| (Bucket::new(now), *window));
            entry.0.roll(now, entry.1);
            if entry.0.estimate(now, entry.1) + 1.0 > *budget as f64 {
                return true;
            }
        }
        for (name, _, _) in &keys {
            if let Some((bucket, _)) = buckets.get_mut(name) {
                bucket.current += 1;
            }
        }
        false
    }

    /// Check without charging: `true` when `scope` is already exhausted for
    /// `ip`. Used to refuse sources that keep failing authentication before
    /// any authentication work is done.
    pub fn exhausted(&self, scope: &str, ip: &str, max: u64) -> bool {
        let key = SourceKey::from_ip_str(ip);
        let now = Instant::now();
        let mut buckets = self.buckets.lock();
        let name = format!("{scope}/{max}/{}", key.subnet);
        match buckets.get_mut(&name) {
            Some((bucket, bucket_window)) => {
                bucket.roll(now, *bucket_window);
                bucket.estimate(now, *bucket_window) + 1.0 > max as f64
            }
            None => false,
        }
    }

    /// Record one event (e.g. a failed authentication) without a decision.
    pub fn record(&self, scope: &str, ip: &str, max: u64, window: Duration) {
        let key = SourceKey::from_ip_str(ip);
        let now = Instant::now();
        let mut buckets = self.buckets.lock();
        let name = format!("{scope}/{max}/{}", key.subnet);
        if !buckets.contains_key(&name) && buckets.len() >= MAX_BUCKETS {
            buckets.retain(|_, (bucket, window)| !bucket.idle(now, *window));
            if buckets.len() >= MAX_BUCKETS {
                return;
            }
        }
        let entry = buckets
            .entry(name)
            .or_insert_with(|| (Bucket::new(now), window));
        entry.0.roll(now, entry.1);
        entry.0.current += 1;
    }

    /// Drop idle buckets (called from the eviction loop).
    pub fn prune(&self) {
        let now = Instant::now();
        self.buckets
            .lock()
            .retain(|_, (bucket, window)| !bucket.idle(now, *window));
    }

    /// Number of live buckets (diagnostics/tests).
    pub fn len(&self) -> usize {
        self.buckets.lock().len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Test hook: pre-load the global bucket as if `count` requests had just
    /// been served.
    pub fn saturate_global_for_tests(&self, count: u64) {
        let now = Instant::now();
        let mut bucket = Bucket::new(now);
        bucket.current = count;
        self.buckets
            .lock()
            .insert("global".to_string(), (bucket, GLOBAL_WINDOW));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MINUTE: Duration = Duration::from_secs(60);

    #[test]
    fn source_keys_group_ipv6_by_64_and_48_and_fold_mapped_ipv4() {
        let cases = [
            ("192.0.2.7", "192.0.2.7/32", None),
            ("::ffff:192.0.2.7", "192.0.2.7/32", None),
            (
                "2001:db8:1234:5678:aaaa::1",
                "2001:db8:1234:5678::/64",
                Some("2001:db8:1234::/48"),
            ),
            (
                "2001:db8:1234:ffff::9",
                "2001:db8:1234:ffff::/64",
                Some("2001:db8:1234::/48"),
            ),
            ("not-an-ip", "unknown", None),
        ];
        for (ip, subnet, site) in cases {
            let key = SourceKey::from_ip_str(ip);
            assert_eq!(key.subnet, subnet, "{ip}");
            assert_eq!(key.site.as_deref(), site, "{ip}");
        }
    }

    #[test]
    fn rotating_interface_ids_inside_one_64_share_a_budget() {
        let limiter = RateLimiter::new();
        assert!(!limiter.check("t", "2001:db8:1:2::1", 2, MINUTE));
        assert!(!limiter.check("t", "2001:db8:1:2::2", 2, MINUTE));
        assert!(limiter.check("t", "2001:db8:1:2:ffff:ffff:ffff:ffff", 2, MINUTE));
        // A different /64 has its own budget...
        assert!(!limiter.check("t", "2001:db8:1:3::1", 2, MINUTE));
    }

    #[test]
    fn rotating_64s_inside_one_48_hit_the_site_budget() {
        let limiter = RateLimiter::new();
        let max = 2;
        let mut allowed = 0;
        for subnet in 0..64u16 {
            if !limiter.check("t", &format!("2001:db8:77:{subnet:x}::1"), max, MINUTE) {
                allowed += 1;
            }
        }
        assert_eq!(allowed, max * IPV6_SITE_MULTIPLIER);
    }

    #[test]
    fn refused_requests_do_not_consume_other_budgets() {
        let limiter = RateLimiter::new();
        assert!(!limiter.check("t", "198.51.100.1", 1, MINUTE));
        for _ in 0..10 {
            assert!(limiter.check("t", "198.51.100.1", 1, MINUTE));
        }
        // Global was charged exactly once.
        let global = limiter.buckets.lock().get("global").unwrap().0.current;
        assert_eq!(global, 1);
    }

    #[test]
    fn failure_budget_is_checked_without_charging() {
        let limiter = RateLimiter::new();
        assert!(!limiter.exhausted("fail", "203.0.113.5", 2));
        limiter.record("fail", "203.0.113.5", 2, MINUTE);
        assert!(!limiter.exhausted("fail", "203.0.113.5", 2));
        limiter.record("fail", "203.0.113.5", 2, MINUTE);
        assert!(limiter.exhausted("fail", "203.0.113.5", 2));
        assert!(!limiter.exhausted("fail", "203.0.113.6", 2));
    }

    #[test]
    fn global_budget_cannot_be_bypassed_with_new_addresses() {
        let limiter = RateLimiter::new();
        limiter.saturate_global_for_tests(GLOBAL_BUDGET);
        assert!(limiter.check("t", "192.0.2.200", 60, MINUTE));
    }

    #[test]
    fn sliding_window_forgets_old_traffic() {
        let window = Duration::from_millis(50);
        let limiter = RateLimiter::new();
        assert!(!limiter.check("t", "192.0.2.9", 1, window));
        assert!(limiter.check("t", "192.0.2.9", 1, window));
        std::thread::sleep(window * 2 + Duration::from_millis(10));
        assert!(!limiter.check("t", "192.0.2.9", 1, window));
        limiter.prune();
    }
}
