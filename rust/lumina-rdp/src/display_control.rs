//! Display Control virtual channel state and monitor discovery.

use std::sync::{Arc, Mutex};

use ironrdp_core::{Decode as _, ReadCursor, impl_as_any};
use ironrdp_displaycontrol::CHANNEL_NAME;
use ironrdp_displaycontrol::pdu::{DisplayControlPdu, MonitorLayoutEntry};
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
        if max_monitors > 0
            && let Ok(mut guard) = self.state.lock()
        {
            guard.ready = true;
            guard.max_num_monitors = max_monitors.max(1);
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
    fn display_capacity_does_not_imply_an_observed_layout() {
        let state = RdpDisplayControlState {
            ready: true,
            max_num_monitors: 3,
            ..Default::default()
        };
        let displays = populate_displays(&state, 1920, 1080, "Desktop");
        assert_eq!(displays.len(), 1);
        assert!(displays[0].primary);
        assert_eq!((displays[0].width, displays[0].height), (1920, 1080));
    }

    #[test]
    fn caps_max_monitors_enforces_short_type_and_clamp_bounds() {
        assert_eq!(caps_max_monitors(&[]), 1);
        assert_eq!(caps_max_monitors(&[0u8; 11]), 1);

        let make_caps = |pdu_type: u32, count: u32| {
            let mut payload = Vec::new();
            payload.extend_from_slice(&pdu_type.to_le_bytes());
            payload.extend_from_slice(&20u32.to_le_bytes());
            payload.extend_from_slice(&count.to_le_bytes());
            payload.extend_from_slice(&1u32.to_le_bytes());
            payload.extend_from_slice(&1u32.to_le_bytes());
            payload
        };

        // Wrong PDU type defaults to 1.
        assert_eq!(caps_max_monitors(&make_caps(0x0000_0002, 8)), 1);
        // Zero clamps up to 1; values within 1..=16 pass through; >16 clamps to 16.
        assert_eq!(
            caps_max_monitors(&make_caps(DISPLAYCONTROL_PDU_TYPE_CAPS, 0)),
            1
        );
        assert_eq!(
            caps_max_monitors(&make_caps(DISPLAYCONTROL_PDU_TYPE_CAPS, 1)),
            1
        );
        assert_eq!(
            caps_max_monitors(&make_caps(DISPLAYCONTROL_PDU_TYPE_CAPS, 16)),
            16
        );
        assert_eq!(
            caps_max_monitors(&make_caps(DISPLAYCONTROL_PDU_TYPE_CAPS, 17)),
            16
        );
        assert_eq!(
            caps_max_monitors(&make_caps(DISPLAYCONTROL_PDU_TYPE_CAPS, u32::MAX)),
            16
        );
    }

    #[test]
    fn processor_handles_caps_and_multi_monitor_layout_pdus() {
        use ironrdp_core::encode_vec;
        use ironrdp_displaycontrol::pdu::{
            DisplayControlCapabilities, DisplayControlMonitorLayout,
        };

        let state = new_display_control_state();
        let mut processor = LuminaDisplayControl::new(state.clone());
        assert_eq!(processor.channel_name(), CHANNEL_NAME);
        assert!(processor.start(1).unwrap().is_empty());

        // Caps PDU marks channel ready and clamps monitor count.
        let caps_pdu =
            DisplayControlPdu::Caps(DisplayControlCapabilities::new(4, 1024, 1024).unwrap());
        let caps_bytes = encode_vec(&caps_pdu).unwrap();
        assert!(processor.process(1, &caps_bytes).unwrap().is_empty());
        {
            let guard = state.lock().unwrap();
            assert!(guard.ready);
            assert_eq!(guard.max_num_monitors, 4);
            assert!(guard.monitors.is_empty());
        }

        // MonitorLayout PDU with primary + secondary populates observed displays.
        let primary = MonitorLayoutEntry::new_primary(1920, 1080).unwrap();
        let secondary = MonitorLayoutEntry::new_secondary(2560, 1440)
            .unwrap()
            .with_position(1920, 0)
            .unwrap();
        let layout_pdu = DisplayControlPdu::MonitorLayout(
            DisplayControlMonitorLayout::new(&[primary, secondary]).unwrap(),
        );
        let layout_bytes = encode_vec(&layout_pdu).unwrap();
        assert!(processor.process(1, &layout_bytes).unwrap().is_empty());

        let snapshot = state.lock().unwrap().clone();
        assert!(snapshot.ready);
        assert_eq!(snapshot.max_num_monitors, 2);
        let displays = populate_displays(&snapshot, 800, 600, "Fallback");
        assert_eq!(displays.len(), 2);
        assert_eq!(
            (displays[0].width, displays[0].height, displays[0].primary),
            (1920, 1080, true)
        );
        assert_eq!(displays[0].name, "Monitor 1");
        assert_eq!(
            (displays[1].width, displays[1].height, displays[1].primary),
            (2560, 1440, false)
        );
        assert_eq!(displays[1].name, "Monitor 2");
    }

    #[test]
    fn monitor_layout_resize_bounds_enforce_spec_constraints() {
        use ironrdp_displaycontrol::pdu::DisplayControlMonitorLayout;

        // Spec requires width & height in [200, 8192] and even width.
        assert!(
            DisplayControlMonitorLayout::new_single_primary_monitor(199, 600, None, None).is_err()
        );
        assert!(
            DisplayControlMonitorLayout::new_single_primary_monitor(800, 199, None, None).is_err()
        );
        assert!(
            DisplayControlMonitorLayout::new_single_primary_monitor(8194, 600, None, None).is_err()
        );
        assert!(
            DisplayControlMonitorLayout::new_single_primary_monitor(800, 8193, None, None).is_err()
        );

        let (adj_w, adj_h) = MonitorLayoutEntry::adjust_display_size(199, 9999);
        assert_eq!((adj_w, adj_h), (200, 8192));
        let (odd_w, odd_h) = MonitorLayoutEntry::adjust_display_size(1921, 1081);
        assert_eq!(odd_w % 2, 0);
        assert!((200..=8192).contains(&odd_w));
        assert!((200..=8192).contains(&odd_h));
        assert!(
            DisplayControlMonitorLayout::new_single_primary_monitor(adj_w, adj_h, None, None)
                .is_ok()
        );
    }
}
