//! RFB client against a hostile server: the ProtocolVersion banner, security
//! negotiation (None, VNC auth, ARD), ServerInit, and then every server
//! message (framebuffer updates in all encodings, colour maps, bell, cut
//! text including extended clipboard), all from in-memory bytes.
#![no_main]

use std::io::{Cursor, Read, Write};

use libfuzzer_sys::fuzz_target;
use lumina_vnc::{VncAuthMode, VncClient, VncConnectOptions, VncEndpoint, parse_vnc_endpoint};

/// Server bytes in; client bytes discarded.
struct Server(Cursor<Vec<u8>>);

impl Read for Server {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.0.read(buf)
    }
}

impl Write for Server {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        Ok(buf.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

/// Bound the RGBA copy so one input cannot spend seconds converting pixels.
const MAX_COPY_PIXELS: usize = 1 << 20;

fuzz_target!(|data: &[u8]| {
    let Some((&config, server_bytes)) = data.split_first() else {
        return;
    };
    // The endpoint parser sees the same bytes as text.
    if let Ok(text) = std::str::from_utf8(server_bytes) {
        let _ = parse_vnc_endpoint(text, 5900);
    }

    let options = VncConnectOptions {
        endpoint: VncEndpoint {
            host: "fuzz.invalid".into(),
            port: 5900,
            password: None,
        },
        password: (config & 0x04 != 0).then(|| "password".into()),
        username: (config & 0x08 != 0).then(|| "user".into()),
        auth_mode: match config & 0x03 {
            0 => VncAuthMode::Auto,
            1 => VncAuthMode::VncPassword,
            2 => VncAuthMode::MacosLogin,
            _ => VncAuthMode::None,
        },
        ssh_tunnel: None,
        // VeNCrypt needs a real TLS peer; the banner and type list still run.
        use_tls: false,
        pinned_fingerprint: None,
    };
    let stream = Server(Cursor::new(server_bytes.to_vec()));
    let Ok(mut client) = VncClient::connect_stream_for_fuzzing(stream, &options) else {
        return;
    };
    let _ = client.desktop_name();
    for _ in 0..256 {
        let result = client.read_server_message(
            &mut |pixels, width, height| {
                let _ = (pixels.len(), width, height);
            },
            &mut |clipboard| {
                let _ = (clipboard.text.as_deref(), clipboard.image_png.as_deref());
            },
        );
        if result.is_err() {
            break;
        }
        if let Some(cursor) = client.cursor_state() {
            assert_eq!(
                cursor.rgba.len(),
                usize::from(cursor.width) * usize::from(cursor.height) * 4
            );
        }
        let displays = client.displays().len();
        for index in 0..displays.min(4) {
            let _ = client.select_display(index);
        }
        if usize::from(client.width()) * usize::from(client.height()) <= MAX_COPY_PIXELS {
            let rgba = client.copy_framebuffer_rgba();
            assert_eq!(
                rgba.len(),
                usize::from(client.width()) * usize::from(client.height()) * 4
            );
        }
    }
});
