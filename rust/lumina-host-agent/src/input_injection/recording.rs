//! Test-only input backend that records injected events instead of driving
//! the OS (`e2e-test-hooks` feature, `--test-input-log PATH`).
//!
//! Each event is appended to the log as one JSON object per line and flushed
//! immediately, so a test can read the file while the session is still live.
//! It runs on the same session-owned worker thread and behind the same queue,
//! permission checks and output mapping as the native backends.

use std::fs::{File, OpenOptions};
use std::io::{self, Write};
use std::path::Path;

use serde_json::{json, Value};

pub(super) struct RecordingInput {
    log: File,
}

impl RecordingInput {
    pub(super) fn open(path: &Path) -> io::Result<Self> {
        let log = OpenOptions::new().create(true).append(true).open(path)?;
        Ok(Self { log })
    }

    fn record(&mut self, event: Value) -> io::Result<()> {
        let mut line = serde_json::to_vec(&event)?;
        line.push(b'\n');
        self.log.write_all(&line)?;
        self.log.flush()
    }
}

impl super::InputBackend for RecordingInput {
    fn move_mouse(&mut self, x: i32, y: i32, width: u32, height: u32) -> io::Result<()> {
        self.record(json!({"event": "move", "x": x, "y": y, "width": width, "height": height}))
    }
    fn move_on_output(
        &mut self,
        output: &str,
        point: crate::output_mapping::InputPoint,
    ) -> io::Result<()> {
        self.record(json!({
            "event": "move", "output": output, "x": point.x, "y": point.y,
            "width": point.width, "height": point.height,
        }))
    }
    fn button(&mut self, button: u32, pressed: bool) -> io::Result<()> {
        self.record(json!({"event": "button", "button": button, "pressed": pressed}))
    }
    fn scroll(&mut self, dx: i32, dy: i32) -> io::Result<()> {
        self.record(json!({"event": "scroll", "dx": dx, "dy": dy}))
    }
    fn key(&mut self, code: u32, pressed: bool) -> io::Result<()> {
        self.record(json!({"event": "key", "code": code, "pressed": pressed}))
    }
    fn key_click(&mut self, code: u32) -> io::Result<()> {
        self.record(json!({"event": "key_click", "code": code}))
    }
    fn text(&mut self, text: &str) -> io::Result<()> {
        self.record(json!({"event": "text", "text": text}))
    }
    fn paste_text(&mut self, text: &str) -> io::Result<()> {
        self.record(json!({"event": "paste_text", "text": text}))
    }
}
