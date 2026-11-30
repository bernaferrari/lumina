use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::time::{Duration, Instant};

use crate::encodings::{
    ENCODING_RAW, ENCODING_RRE, ENCODING_TIGHT, ENCODING_ZRLE, Framebuffer, PSEUDO_CURSOR,
    PSEUDO_DESKTOP_SIZE, PSEUDO_EXTENDED_DESKTOP_SIZE, PSEUDO_LAST_RECT,
};
use crate::extended_clipboard::ExtendedClipboardData;
use crate::handshake::pick_security_type;
use crate::protocol::{PixelFormat, SECURITY_NONE, SECURITY_VNC_AUTH, ServerInfo, VncAuthMode};
use crate::transport::{ReadTimeout, VncTransport};
use crate::vencrypt::SECURITY_VENCRYPT;

use super::framebuffer::MAX_RRE_SUBRECTS;
use super::io::key_message;
use super::*;

/// Builds a client around a loopback socket pair so rect decoding can be
/// exercised against crafted server bytes without a real server.
fn loopback_client(width: u16, height: u16) -> (VncClient, TcpStream) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let server_end = TcpStream::connect(addr).unwrap();
    let client_end = listener.accept().unwrap().0;
    let read_timeout = ReadTimeout::Tcp(client_end.try_clone().unwrap());
    let client = VncClient {
        stream: VncTransport::Tcp(client_end),
        server: ServerInfo {
            width,
            height,
            pixel_format: PixelFormat::RGBA_32,
            name: "test".to_string(),
        },
        framebuffer: Framebuffer::new(width, height, PixelFormat::RGBA_32).unwrap(),
        displays: Vec::new(),
        selected_display: None,
        needs_full_update: false,
        viewport_x: 0,
        viewport_y: 0,
        viewport_w: width,
        viewport_h: height,
        viewport_revision: 0,
        viewport_refresh: None,
        cursor: None,
        cursor_revision: 0,
        input: None,
        input_read_deadline: None,
        extended_clipboard_enabled: false,
        logged_rects: 0,
        read_timeout,
        update_requested_at: None,
        peer_fingerprint: None,
    };
    (client, server_end)
}

fn send(server_end: &mut TcpStream, bytes: &[u8]) {
    server_end.write_all(bytes).unwrap();
    server_end.flush().unwrap();
}

#[test]
fn changing_screens_releases_old_input_and_waits_for_the_new_picture() {
    let (mut client, mut server) = loopback_client(8, 2);
    server
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    client.displays = vec![
        VncDisplay {
            id: 1,
            x: 0,
            y: 0,
            width: 4,
            height: 2,
            name: "Left".into(),
            primary: true,
            flags: 0,
        },
        VncDisplay {
            id: 2,
            x: 4,
            y: 0,
            width: 4,
            height: 2,
            name: "Right".into(),
            primary: false,
            flags: 0,
        },
    ];
    let input = client.attach_input_queue();
    client.track_presented_viewport().unwrap();
    input.pointer_at(1, 2, 1, 1).unwrap();
    input.key_at(1, 0xffe3, true).unwrap();
    client.flush_input().unwrap();
    let mut initial = [0; 14];
    server.read_exact(&mut initial).unwrap();
    assert_eq!(&initial[..6], &[5, 1, 0, 2, 0, 1]);

    input.pointer_at(1, 3, 0, 1).unwrap(); // This queued movement never reaches the server.
    client.select_display(1).unwrap();
    let mut change = [0; 24];
    server.read_exact(&mut change).unwrap();
    assert_eq!(&change[..8], &key_message(0xffe3, false));
    assert_eq!(&change[8..14], &[5, 0, 0, 2, 0, 1]); // release at the old coordinates
    assert_eq!(&change[14..], &[3, 0, 0, 4, 0, 0, 0, 4, 0, 2]);
    assert!(input.pointer_at(1, 1, 1, 1).is_err());

    let update = |x: u16| {
        let mut bytes = vec![0, 0, 0, 1];
        for component in [x, 0, 4, 2] {
            bytes.extend(component.to_be_bytes());
        }
        bytes.extend(ENCODING_RAW.to_be_bytes());
        bytes.resize(bytes.len() + 32, x as u8);
        bytes
    };
    let mut displayed = None;
    send(&mut server, &update(0));
    client
        .read_server_message(&mut |_, w, h| displayed = Some((w, h)), &mut |_| {})
        .unwrap();
    assert_eq!(
        displayed, None,
        "a late update from the old viewport is not a new picture"
    );
    send(&mut server, &update(4));
    client
        .read_server_message(&mut |_, w, h| displayed = Some((w, h)), &mut |_| {})
        .unwrap();
    assert_eq!(displayed, Some((4, 2)));

    input
        .pointer_at(client.viewport_revision(), 1, 1, 1)
        .unwrap();
    client.flush_input().unwrap();
    let mut pointer = [0; 6];
    server.read_exact(&mut pointer).unwrap();
    assert_eq!(pointer, [5, 1, 0, 5, 0, 1]);
}

#[test]
fn pointer_is_sent_before_a_partial_rectangle_finishes() {
    for (encoding, tail) in [
        (ENCODING_RAW, [0, 0, 0, 0]),
        (ENCODING_TIGHT, [0x80, 10, 20, 30]),
    ] {
        verify_paced_rectangle(encoding, tail);
    }
}

fn verify_paced_rectangle(encoding: i32, tail: [u8; 4]) {
    let (mut client, mut server) = loopback_client(10, 10);
    let input = client.attach_input_queue();
    // One 1×1 rectangle whose data arrives separately from its header.
    let mut message = vec![0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 1];
    message.extend_from_slice(&encoding.to_be_bytes());
    send(&mut server, &message);
    server
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    let peer = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(40));
        input.pointer(9, 7, 1).unwrap();
        let mut event = [0; 6];
        let result = server.read_exact(&mut event);
        send(&mut server, &tail);
        result.unwrap();
        assert_eq!(event, [5, 1, 0, 9, 0, 7]);
    });
    let mut frames = 0;
    assert!(
        client
            .poll_server_message(
                Duration::from_millis(10),
                &mut |_, _, _| frames += 1,
                &mut |_| {}
            )
            .unwrap()
    );
    peer.join().unwrap();
    assert_eq!(frames, 1);
}

#[test]
fn extended_desktop_uses_fixed_screen_records_and_reads_the_following_graphics() {
    let (mut client, mut server) = loopback_client(4, 2);
    let mut message = vec![0, 0, 0, 2, 0, 0, 0, 0, 0, 8, 0, 2];
    message.extend_from_slice(&PSEUDO_EXTENDED_DESKTOP_SIZE.to_be_bytes());
    message.extend_from_slice(&[2, 0, 0, 0]);
    for (id, x, flags) in [(17u32, 0u16, 0u32), (90, 4, 4)] {
        message.extend_from_slice(&id.to_be_bytes());
        for component in [x, 0, 4, 2] {
            message.extend_from_slice(&component.to_be_bytes());
        }
        message.extend_from_slice(&flags.to_be_bytes());
    }
    // Color the rightmost pixel of the expanded desktop.
    message.extend_from_slice(&[0, 7, 0, 0, 0, 1, 0, 1]);
    message.extend_from_slice(&ENCODING_RAW.to_be_bytes());
    message.extend_from_slice(&[21, 22, 23, 0]);
    send(&mut server, &message);
    client
        .read_server_message(
            &mut |_, width, height| assert_eq!((width, height), (8, 2)),
            &mut |_| {},
        )
        .unwrap();
    assert_eq!(client.displays()[1].id, 90);
    assert_eq!(client.displays()[1].x, 4);
    assert_eq!(client.displays()[1].flags, 4);
    assert_eq!(&client.copy_framebuffer_rgba()[28..32], &[23, 22, 21, 255]);
}

#[test]
fn full_viewport_grows_and_shrinks_with_desktop_size() {
    let (mut client, mut server) = loopback_client(3, 2);
    for (width, height) in [(6, 4), (2, 1)] {
        let mut message = vec![0, 0, 0, 1, 0, 0, 0, 0, 0, width, 0, height];
        message.extend_from_slice(&PSEUDO_DESKTOP_SIZE.to_be_bytes());
        send(&mut server, &message);
        client
            .read_server_message(
                &mut |_, _, _| panic!("layout-only update has no pixels"),
                &mut |_| {},
            )
            .unwrap();
        assert_eq!(
            (client.width(), client.height()),
            (u16::from(width), u16::from(height))
        );
        client.request_framebuffer_update(true).unwrap();
        let mut request = [0; 10];
        server.read_exact(&mut request).unwrap();
        assert_eq!(request, [3, 0, 0, 0, 0, 0, 0, width, 0, height]);
    }
}

#[test]
fn last_rect_leaves_the_next_server_message_unread() {
    let (mut client, mut server_end) = loopback_client(1, 1);
    client.update_requested_at = Some(Instant::now());
    let mut messages = vec![0, 0, 0xff, 0xff];
    messages.extend_from_slice(&[0; 8]);
    messages.extend_from_slice(&PSEUDO_LAST_RECT.to_be_bytes());
    messages.push(2); // Bell
    send(&mut server_end, &messages);
    drop(server_end);

    let mut unexpected_frame = |_: &[u8], _, _| panic!("unexpected framebuffer");
    client
        .read_server_message(&mut unexpected_frame, &mut |_| {})
        .unwrap();
    assert!(client.update_requested_at.is_none());
    client
        .read_server_message(&mut unexpected_frame, &mut |_| {})
        .unwrap();
}

#[test]
fn required_tls_only_selects_vencrypt() {
    let choose = |types: &[u8]| pick_security_type(types, VncAuthMode::Auto, None, None, true);
    assert_eq!(
        choose(&[SECURITY_NONE, SECURITY_VENCRYPT]).unwrap(),
        SECURITY_VENCRYPT
    );
    assert!(choose(&[SECURITY_NONE, SECURITY_VNC_AUTH]).is_err());
}

#[test]
fn raw_rect_oversized_rejected() {
    let (mut client, _server_end) = loopback_client(100, 100);
    let error = client
        .decode_rectangle(0, 0, 200, 200, ENCODING_RAW)
        .unwrap_err();
    assert!(error.to_string().contains("exceeds framebuffer"));
}

#[test]
fn zrle_length_bomb_rejected() {
    let (mut client, mut server_end) = loopback_client(64, 64);
    send(&mut server_end, &0x2000_0001u32.to_be_bytes());
    let error = client
        .decode_rectangle(0, 0, 64, 64, ENCODING_ZRLE)
        .unwrap_err();
    assert!(error.to_string().contains("exceeds limit"));
}

#[test]
fn rre_subrect_bomb_rejected() {
    let (mut client, mut server_end) = loopback_client(64, 64);
    let header = (MAX_RRE_SUBRECTS + 1) as u32;
    let mut bytes = header.to_be_bytes().to_vec();
    bytes.extend_from_slice(&[0, 0, 0, 0]);
    send(&mut server_end, &bytes);
    let error = client
        .decode_rectangle(0, 0, 64, 64, ENCODING_RRE)
        .unwrap_err();
    assert!(error.to_string().contains("exceeds limit"));
}

#[test]
fn cut_text_oversize_rejected() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    let mut header = [0u8; 7];
    header[3..7].copy_from_slice(&0x0500_0000u32.to_be_bytes());
    send(&mut server_end, &header);
    let error = client.read_server_cut_text().unwrap_err();
    assert!(error.to_string().contains("exceeds limit"));
}

#[test]
fn cursor_oversize_rejected() {
    let (mut client, _server_end) = loopback_client(4, 4);
    let error = client
        .decode_rectangle(0, 0, 65535, 65535, PSEUDO_CURSOR)
        .unwrap_err();
    assert!(error.to_string().contains("exceeds limit"));
}

#[test]
fn set_pixel_format_reallocates_framebuffer() {
    let (mut client, _server_end) = loopback_client(3, 2);
    let rgba16 = PixelFormat {
        bits_per_pixel: 16,
        ..PixelFormat::RGBA_32
    };
    client.set_pixel_format(rgba16).unwrap();
    assert_eq!(client.framebuffer.data.len(), 3 * 2 * 2);
    client.set_pixel_format(PixelFormat::RGBA_32).unwrap();
    assert_eq!(client.framebuffer.data.len(), 3 * 2 * 4);
}

#[test]
fn tight_minimal_rect_roundtrip() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    let mut tpixes = Vec::new();
    for index in 0..4u8 * 4 {
        tpixes.extend_from_slice(&[index, 0x40, 0x80]);
    }
    let mut encoder = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::default());
    encoder.write_all(&tpixes).unwrap();
    let compressed = encoder.finish().unwrap();
    let mut message = vec![0x00u8];
    message.push(compressed.len() as u8); // compact length, single byte
    message.extend_from_slice(&compressed);
    send(&mut server_end, &message);
    client.decode_rectangle(0, 0, 4, 4, ENCODING_TIGHT).unwrap();
    assert_eq!(&client.framebuffer.data[0..4], &[0x80, 0x40, 0, 0xFF]);
    assert_eq!(&client.framebuffer.data[4..8], &[0x80, 0x40, 1, 0xFF]);
}

#[test]
fn extended_clipboard_waits_for_the_server_to_announce_it() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    assert!(
        !client.extended_clipboard_enabled,
        "Nothing is sent or assumed unasked"
    );
    // The server's capabilities: ServerCutText with a negative length and the caps flag.
    let caps = (1u32 << 24 | 1).to_be_bytes();
    let mut message = vec![0u8; 3];
    message.extend_from_slice(&(-(caps.len() as i32)).to_be_bytes());
    message.extend_from_slice(&caps);
    send(&mut server_end, &message);
    assert!(client.read_server_cut_text().unwrap().is_none());
    assert!(client.extended_clipboard_enabled);
    // Our capabilities go back exactly once, as a ClientCutText (type 6).
    server_end
        .set_read_timeout(Some(std::time::Duration::from_secs(2)))
        .unwrap();
    let mut reply = [0u8; 1];
    server_end.read_exact(&mut reply).unwrap();
    assert_eq!(reply[0], 6);
}

fn no_frame(_: &[u8], _: u16, _: u16) {}
fn no_clipboard(_: ExtendedClipboardData) {}

#[test]
fn a_quiet_server_is_no_message_and_not_a_lost_session() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    let wait = Duration::from_millis(20);
    let started = Instant::now();
    let polled = client.poll_server_message(wait, &mut no_frame, &mut no_clipboard);
    assert!(!polled.unwrap(), "Nothing arrived, so nothing was read");
    assert!(
        started.elapsed() < Duration::from_secs(2),
        "The poll gives up after its short wait, not the 30 s message timeout"
    );
    // The session is still usable: the next message is read in full.
    send(&mut server_end, &[2]);
    let polled =
        client.poll_server_message(Duration::from_secs(2), &mut no_frame, &mut no_clipboard);
    assert!(polled.unwrap());
}

#[test]
fn a_message_that_started_is_read_to_the_end_past_the_short_wait() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    // ServerCutText "hi", with a pause after the type byte longer than the poll's wait.
    send(&mut server_end, &[3]);
    let writer = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(150));
        send(&mut server_end, &[0, 0, 0, 0, 0, 0, 2, b'h', b'i']);
        server_end
    });
    // A plain-text cut is not reported through on_clipboard, but it must be consumed whole.
    let polled =
        client.poll_server_message(Duration::from_millis(20), &mut no_frame, &mut no_clipboard);
    assert!(polled.unwrap());
    let mut server_end = writer.join().unwrap();
    send(&mut server_end, &[2]);
    let polled =
        client.poll_server_message(Duration::from_secs(2), &mut no_frame, &mut no_clipboard);
    assert!(
        polled.unwrap(),
        "The stream is still aligned on message boundaries"
    );
}

#[test]
fn an_unanswered_incremental_request_is_not_repeated() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    client.request_framebuffer_update(true).unwrap();
    client.request_framebuffer_update(true).unwrap();
    // Answer with an empty FramebufferUpdate; the next request goes out again.
    send(&mut server_end, &[0, 0, 0, 0]);
    assert!(
        client
            .poll_server_message(Duration::from_secs(2), &mut no_frame, &mut no_clipboard)
            .unwrap()
    );
    client.request_framebuffer_update(true).unwrap();
    server_end
        .set_read_timeout(Some(Duration::from_millis(300)))
        .unwrap();
    let mut received = Vec::new();
    let mut buffer = [0u8; 64];
    while let Ok(read) = server_end.read(&mut buffer) {
        if read == 0 {
            break;
        }
        received.extend_from_slice(&buffer[..read]);
    }
    assert_eq!(received.len(), 20, "Two requests of 10 bytes, not three");
}

#[test]
fn cursor_hotspot_is_clamped_to_cursor_bounds() {
    let (mut client, mut server_end) = loopback_client(4, 4);
    // 2x2 RGBA cursor: 16 pixel bytes followed by one mask byte per row.
    send(&mut server_end, &[0xffu8; 18]);
    client.decode_rectangle(9, 8, 2, 2, PSEUDO_CURSOR).unwrap();
    let cursor = client.cursor_state().unwrap();
    assert_eq!(cursor.hotspot_x, 1);
    assert_eq!(cursor.hotspot_y, 1);
}
