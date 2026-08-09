use std::sync::atomic::{AtomicBool, Ordering};

static CURTAIN_ENABLED: AtomicBool = AtomicBool::new(false);

pub fn set_curtain(enabled: bool) {
    CURTAIN_ENABLED.store(enabled, Ordering::SeqCst);
}

pub fn is_curtain_enabled() -> bool {
    CURTAIN_ENABLED.load(Ordering::SeqCst)
}
