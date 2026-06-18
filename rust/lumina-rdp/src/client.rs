use std::io::{ErrorKind, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;

use ironrdp::connector::{self, ClientConnector, ConnectionResult, Credentials};
use ironrdp::graphics::image_processing::PixelFormat;
use ironrdp::pdu::gcc::KeyboardType;
use ironrdp::pdu::input::fast_path::{FastPathInputEvent, KeyboardFlags};
use ironrdp::pdu::input::mouse::PointerFlags;
use ironrdp::pdu::input::MousePdu;
use ironrdp::pdu::rdp::capability_sets::MajorPlatformType;
use ironrdp::pdu::rdp::client_info::{CompressionType, PerformanceFlags, TimezoneInfo};
use ironrdp::session::image::DecodedImage;
use ironrdp::session::{ActiveStage, ActiveStageOutput};
use ironrdp_blocking::Framed;
use lumina_core::error::{LuminaError, Result};
use sspi::network_client::reqwest_network_client::ReqwestNetworkClient;
use tracing::debug;

use crate::tls::{self, TlsStream};

pub struct RdpConnectOptions {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
    pub domain: Option<String>,
    pub width: u16,
    pub height: u16,
}

pub struct RdpClient {
    framed: Framed<TlsStream>,
    active_stage: ActiveStage,
    image: DecodedImage,
    desktop_name: String,
}

impl RdpClient {
    pub fn connect(options: &RdpConnectOptions) -> Result<Self> {
        let connector_config = build_config(options)?;
        let (connection_result, framed) =
            connect_session(connector_config, options.host.clone(), options.port)
                .map_err(|error| LuminaError::Other(error.to_string()))?;

        let mut image = DecodedImage::new(
            PixelFormat::RgbA32,
            connection_result.desktop_size.width,
            connection_result.desktop_size.height,
        );
        let active_stage = ActiveStage::new(connection_result);
        let desktop_name = options.host.clone();

        let mut client = Self {
            framed,
            active_stage,
            image,
            desktop_name,
        };
        client.drain_updates(false)?;
        Ok(client)
    }

    pub fn width(&self) -> u16 {
        self.image.width()
    }

    pub fn height(&self) -> u16 {
        self.image.height()
    }

    pub fn desktop_name(&self) -> &str {
        &self.desktop_name
    }

    pub fn copy_framebuffer_rgba(&self) -> Vec<u8> {
        self.image.data().to_vec()
    }

    pub fn poll_updates(&mut self) -> Result<bool> {
        self.drain_updates(true)
    }

    fn drain_updates(&mut self, non_blocking: bool) -> Result<bool> {
        let mut updated = false;
        loop {
            let (action, payload) = match self.framed.read_pdu() {
                Ok(pair) => pair,
                Err(error) if non_blocking && error.kind() == ErrorKind::WouldBlock => break,
                Err(error) => {
                    return Err(LuminaError::Transport(error.to_string()));
                }
            };

            let outputs = self
                .active_stage
                .process(&mut self.image, action, &payload)
                .map_err(|error| LuminaError::Other(error.to_string()))?;

            updated = true;
            for output in outputs {
                match output {
                    ActiveStageOutput::ResponseFrame(frame) => {
                        self.framed
                            .write_all(&frame)
                            .map_err(|error| LuminaError::Transport(error.to_string()))?;
                    }
                    ActiveStageOutput::Terminate(_) => {
                        return Err(LuminaError::Other("RDP session terminated".into()));
                    }
                    _ => {}
                }
            }
        }
        Ok(updated)
    }

    pub fn send_pointer_event(&mut self, x: u16, y: u16, button_mask: u8) -> Result<()> {
        let mut flags = PointerFlags::MOVE;
        if button_mask & 1 != 0 {
            flags |= PointerFlags::DOWN | PointerFlags::LEFT_BUTTON;
        }
        if button_mask & 2 != 0 {
            flags |= PointerFlags::DOWN | PointerFlags::RIGHT_BUTTON;
        }
        if button_mask & 4 != 0 {
            flags |= PointerFlags::DOWN | PointerFlags::MIDDLE_BUTTON_OR_WHEEL;
        }
        let event = FastPathInputEvent::MouseEvent(MousePdu {
            flags,
            number_of_wheel_rotation_units: 0,
            x_position: x,
            y_position: y,
        });
        self.send_fast_path(&[event])
    }

    pub fn send_key_event(&mut self, key_code: u32, pressed: bool) -> Result<()> {
        let flags = if pressed {
            KeyboardFlags::empty()
        } else {
            KeyboardFlags::RELEASE
        };
        let event = FastPathInputEvent::KeyboardEvent(flags, key_code as u8);
        self.send_fast_path(&[event])
    }

    fn send_fast_path(&mut self, events: &[FastPathInputEvent]) -> Result<()> {
        let outputs = self
            .active_stage
            .process_fastpath_input(&mut self.image, events)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        for output in outputs {
            if let ActiveStageOutput::ResponseFrame(frame) = output {
                self.framed
                    .write_all(&frame)
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
        }
        Ok(())
    }
}

fn build_config(options: &RdpConnectOptions) -> Result<connector::Config> {
    Ok(connector::Config {
        credentials: Credentials::UsernamePassword {
            username: options.username.clone(),
            password: options.password.clone(),
        },
        domain: options.domain.clone(),
        enable_tls: false,
        enable_credssp: true,
        keyboard_type: KeyboardType::IbmEnhanced,
        keyboard_subtype: 0,
        keyboard_layout: 0,
        keyboard_functional_keys_count: 12,
        ime_file_name: String::new(),
        dig_product_id: String::new(),
        desktop_size: connector::DesktopSize {
            width: options.width,
            height: options.height,
        },
        bitmap: None,
        client_build: 0,
        client_name: "LuminaFlex".to_owned(),
        client_dir: "C:\\Windows\\System32\\mstscax.dll".to_owned(),
        #[cfg(windows)]
        platform: MajorPlatformType::WINDOWS,
        #[cfg(target_os = "macos")]
        platform: MajorPlatformType::MACINTOSH,
        #[cfg(target_os = "linux")]
        platform: MajorPlatformType::UNIX,
        #[cfg(not(any(windows, target_os = "macos", target_os = "linux")))]
        platform: MajorPlatformType::UNIX,
        enable_server_pointer: false,
        request_data: None,
        autologon: false,
        enable_audio_playback: false,
        compression_type: Some(CompressionType::Rdp61),
        pointer_software_rendering: true,
        multitransport_flags: None,
        performance_flags: PerformanceFlags::default(),
        desktop_scale_factor: 0,
        hardware_id: None,
        license_cache: None,
        timezone_info: TimezoneInfo::default(),
        alternate_shell: String::new(),
        work_dir: String::new(),
    })
}

type UpgradedFramed = Framed<TlsStream>;

fn connect_session(
    config: connector::Config,
    server_name: String,
    port: u16,
) -> anyhow::Result<(ConnectionResult, UpgradedFramed)> {
    let server_addr = lookup_addr(&server_name, port)?;
    debug!(%server_addr, "RDP target resolved");

    let tcp_stream = TcpStream::connect(server_addr)?;
    tcp_stream.set_read_timeout(Some(Duration::from_millis(50)))?;
    let client_addr = tcp_stream.local_addr()?;

    let mut framed = Framed::new(tcp_stream);
    let mut connector = ClientConnector::new(config, client_addr);
    let should_upgrade = ironrdp_blocking::connect_begin(&mut framed, &mut connector)?;
    let initial_stream = framed.into_inner_no_leftover();
    let (upgraded_stream, server_public_key) = tls::upgrade(initial_stream, server_name.clone())?;
    let upgraded = ironrdp_blocking::mark_as_upgraded(should_upgrade, &mut connector);
    let mut upgraded_framed = Framed::new(upgraded_stream);
    let mut network_client = ReqwestNetworkClient;
    let connection_result = ironrdp_blocking::connect_finalize(
        upgraded,
        connector,
        &mut upgraded_framed,
        &mut network_client,
        server_name.into(),
        server_public_key,
        None,
    )?;
    Ok((connection_result, upgraded_framed))
}

fn lookup_addr(hostname: &str, port: u16) -> anyhow::Result<std::net::SocketAddr> {
    (hostname, port)
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| anyhow::anyhow!("socket address not found"))
}