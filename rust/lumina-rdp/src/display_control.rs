//! Display Control virtual channel state and monitor discovery.

use std::sync::{Arc, Mutex};

use ironrdp_core::{impl_as_any, Decode as _, ReadCursor};
use ironrdp_displaycontrol::pdu::{DisplayControlPdu, MonitorLayoutEntry};
use ironrdp_displaycontrol::CHANNEL_NAME;
use ironrdp_dvc::DvcMessage;
use ironrdp_dvc::DvcProcessor;
use ironrdp_pdu::PduResult;
use tracing::debug;

#[derive(Debug, Clone)]
pub struct StoredMonitor {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

const DISPLAYCONTROL_PDU_TYPE_CAPS: u32 = 0x00000005;

#[derive(Debug, Default, Clone)]
pub struct RdpDisplayControlState {
    pub ready: bool,
    pub max_num_monitors: u32,
    pub monitors: Vec<StoredMonitor>,
}

pub fn new_display_control_state() -> Arc<Mutex<RdpDisplayControlState>> {
    Arc::new(Mutex::new(RdpDisplayControlState::default()))
}

#[derive(Debug)]
pub struct LuminaDisplayControl {
    state: Arc<Mutex<RdpDisplayControlState>>,
}

impl LuminaDisplayControl {
    pub fn new(state: Arc<Mutex<RdpDisplayControlState>>) -> Self {
        Self { state }
    }
}

impl_as_any!(LuminaDisplayControl);

impl DvcProcessor for LuminaDisplayControl {
    fn channel_name(&self) -> &str {
        CHANNEL_NAME
    }

    fn start(&mut self, _channel_id: u32) -> PduResult<Vec<DvcMessage>> {
        Ok(Vec::new())
    }

    fn process(&mut self, _channel_id: u32, payload: &[u8]) -> PduResult<Vec<DvcMessage>> {
        if let Ok(pdu) = DisplayControlPdu::decode(&mut ReadCursor::new(payload)) {
            match pdu {
                DisplayControlPdu::Caps(caps) => {
                    debug!(?caps, "RDP display control capabilities received");
                    if let Ok(mut guard) = self.state.lock() {
                        guard.ready = true;
                        guard.max_num_monitors = caps_max_monitors(payload).max(1);
                    }
                }
                DisplayControlPdu::MonitorLayout(layout) => {
                    debug!(
                        monitors = layout.monitors().len(),
                        "RDP display control monitor layout"
                    );
                    if let Ok(mut guard) = self.state.lock() {
                        guard.ready = true;
                        guard.monitors = layout
                            .monitors()
                            .iter()
                            .enumerate()
                            .map(|(index, monitor)| monitor_to_display(index as u32, monitor))
                            .collect();
                        guard.max_num_monitors = guard.monitors.len().max(1) as u32;
                    }
                }
            }
            return Ok(Vec::new());
        }

        let max_monitors = caps_max_monitors(payload);
        if max_monitors > 0 {
            if let Ok(mut guard) = self.state.lock() {
                guard.ready = true;
                guard.max_num_monitors = max_monitors.max(1);
            }
        }

        Ok(Vec::new())
    }
}

pub fn populate_displays(
    state: &RdpDisplayControlState,
    desktop_width: u32,
    desktop_height: u32,
    desktop_name: &str,
) -> Vec<StoredMonitor> {
    if !state.monitors.is_empty() {
        return state.monitors.clone();
    }

    if state.ready && state.max_num_monitors > 1 {
        return split_desktop_displays(
            desktop_width,
            desktop_height,
            desktop_name,
            state.max_num_monitors,
        );
    }

    vec![StoredMonitor {
        index: 0,
        width: desktop_width,
        height: desktop_height,
        name: desktop_name.to_owned(),
        primary: true,
    }]
}

fn monitor_to_display(index: u32, monitor: &MonitorLayoutEntry) -> StoredMonitor {
    let (width, height) = monitor.dimensions();
    StoredMonitor {
        index,
        width,
        height,
        name: format!("Monitor {}", index + 1),
        primary: monitor.is_primary(),
    }
}

fn split_desktop_displays(
    desktop_width: u32,
    desktop_height: u32,
    desktop_name: &str,
    monitor_count: u32,
) -> Vec<StoredMonitor> {
    let count = monitor_count.clamp(1, 16);
    let monitor_width = ((desktop_width / count).max(200)) & !1;
    (0..count)
        .map(|index| StoredMonitor {
            index,
            width: monitor_width,
            height: desktop_height,
            name: format!("{desktop_name} {}", index + 1),
            primary: index == 0,
        })
        .collect()
}

fn caps_max_monitors(payload: &[u8]) -> u32 {
    if payload.len() < 12 {
        return 1;
    }
    let kind = u32::from_le_bytes(payload[0..4].try_into().unwrap_or([0; 4]));
    if kind != DISPLAYCONTROL_PDU_TYPE_CAPS {
        return 1;
    }
    u32::from_le_bytes(payload[8..12].try_into().unwrap_or([1, 0, 0, 0])).clamp(1, 16)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_caps_monitor_count() {
        let mut payload = Vec::new();
        payload.extend_from_slice(&DISPLAYCONTROL_PDU_TYPE_CAPS.to_le_bytes());
        payload.extend_from_slice(&20u32.to_le_bytes());
        payload.extend_from_slice(&3u32.to_le_bytes());
        payload.extend_from_slice(&1u32.to_le_bytes());
        payload.extend_from_slice(&1u32.to_le_bytes());
        assert_eq!(caps_max_monitors(&payload), 3);
    }

    #[test]
    fn falls_back_to_single_display() {
        let state = RdpDisplayControlState::default();
        let displays = populate_displays(&state, 1920, 1080, "Desktop");
        assert_eq!(displays.len(), 1);
        assert!(displays[0].primary);
    }
}
