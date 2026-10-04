use super::HostInputAuthority;

/// Carries the exact scope and connection beyond the native callback thread.
/// Platforms retain this object through queued UI work and recheck before
/// applying an operating-system action; no active-session lookup is involved.
#[derive(uniffi::Object)]
pub struct NativeHostInputAdmission {
    pub(super) authority: HostInputAuthority,
}

#[uniffi::export]
impl NativeHostInputAdmission {
    pub fn is_current(&self) -> bool {
        self.authority.is_current()
    }
}
