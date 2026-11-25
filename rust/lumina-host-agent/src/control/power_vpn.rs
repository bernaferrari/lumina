use lumina_core::control::ControlMessage;
use lumina_core::error::Result;
use tracing::{info, warn};

use crate::audit;
use crate::control_transport::{ControlTransport, SendNow};
use crate::power_action::{self, RemotePowerAction};

use super::DispatchContext;
use super::companion_outbound;

pub(super) async fn handle_power_action<T: ControlTransport>(
    message: &ControlMessage,
    context: &DispatchContext<'_>,
    transport: &mut T,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    let session_id = context.session_id;
    match message.parse_power_action() {
        Ok(payload) => match RemotePowerAction::parse(&payload.action) {
            Some(action) => {
                if !context.allow_power_actions {
                    warn!(
                        "power action {} requested but power actions are disabled",
                        action.as_str()
                    );
                    audit::record_power_action(
                        session_id,
                        action.as_str(),
                        false,
                        "denied: power actions disabled",
                    );
                    companion_outbound.enqueue_message(ControlMessage::chat(
                        format!(
                            "Power action '{}' denied — remote power actions are disabled on the host.",
                            action.as_str()
                        ),
                        true,
                    ))?;
                } else {
                    info!("viewer requested power action: {}", action.as_str());
                    // Send the confirmation before executing reboot/shutdown,
                    // which terminate the process before a later send could land.
                    let outcome = execute_confirmed_power_action(
                        transport,
                        action,
                        power_action::execute_remote,
                    )
                    .await?;
                    match outcome {
                        Ok(()) => {
                            audit::record_power_action(
                                session_id,
                                action.as_str(),
                                true,
                                "executed",
                            );
                        }
                        Err(error) => {
                            warn!("power action {} failed: {error}", action.as_str());
                            audit::record_power_action(session_id, action.as_str(), false, &error);
                            companion_outbound.enqueue_message(ControlMessage::chat(
                                format!("Power action '{}' failed: {error}", action.as_str()),
                                true,
                            ))?;
                        }
                    }
                }
            }
            None => warn!("unknown power action requested: {}", payload.action),
        },
        Err(error) => warn!("invalid power action payload: {error}"),
    }
    Ok(())
}

/// A failed confirmation must never reach the operating-system executor.
/// The injected function keeps this safety boundary testable without rebooting
/// or locking the machine running the authenticated QUIC regression.
pub(super) async fn execute_confirmed_power_action<S, F>(
    stream: &mut S,
    action: RemotePowerAction,
    execute: F,
) -> Result<std::result::Result<(), String>>
where
    S: SendNow + ?Sized,
    F: FnOnce(RemotePowerAction) -> std::result::Result<(), String> + Send + 'static,
{
    stream
        .send_now(&ControlMessage::chat(
            format!("Executing remote {}…", action.as_str()),
            true,
        ))
        .await?;
    Ok(
        match tokio::task::spawn_blocking(move || execute(action)).await {
            Ok(outcome) => outcome,
            Err(error) => Err(format!("power action task failed: {error}")),
        },
    )
}

pub(super) async fn start_vpn<T: ControlTransport>(
    message: &ControlMessage,
    context: &DispatchContext<'_>,
    transport: &mut T,
    vpn: &mut Option<crate::vpn_tunnel::VpnHandle>,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    let session_id = context.session_id;
    match message.parse_vpn_config() {
        Ok(config) => {
            if !context.enable_vpn {
                warn!("VPN start requested for {session_id} but --enable-vpn is not set");
                audit::record_connection_rejected(session_id, "vpn_disabled");
                companion_outbound.enqueue_message(ControlMessage::chat(
                    "VPN tunneling is disabled on this host (requires --enable-vpn).",
                    true,
                ))?;
            } else {
                #[cfg(feature = "vpn")]
                if let Some(connection) = transport.vpn_connection() {
                    match crate::vpn_tunnel::start_vpn(connection, config.clone(), session_id).await
                    {
                        Some(handle) => {
                            *vpn = Some(handle);
                            info!("VPN tunnel started for {session_id} on {}", config.subnet);
                            companion_outbound.enqueue_message(ControlMessage::chat(
                                format!("VPN tunnel up on {} (mtu {}).", config.subnet, config.mtu),
                                true,
                            ))?;
                        }
                        None => {
                            companion_outbound.enqueue_message(ControlMessage::chat(
                                "VPN tunnel could not be created — the host needs root/admin privileges and the vpn feature.",
                                true,
                            ))?;
                        }
                    }
                } else {
                    companion_outbound.enqueue_message(ControlMessage::chat(
                        "VPN tunneling is not available on this connection type.",
                        true,
                    ))?;
                }
                #[cfg(not(feature = "vpn"))]
                {
                    let _ = (&config, &vpn, &transport);
                    warn!(
                        "VPN start requested for {session_id} but the vpn feature is not compiled in"
                    );
                    companion_outbound.enqueue_message(ControlMessage::chat(
                        "VPN tunneling is not available in this host build.",
                        true,
                    ))?;
                }
            }
        }
        Err(error) => warn!("invalid VPN config payload: {error}"),
    }
    Ok(())
}

pub(super) fn stop_vpn(vpn: &mut Option<crate::vpn_tunnel::VpnHandle>, session_id: &str) {
    if let Some(handle) = vpn.take() {
        handle.stop();
        info!("VPN tunnel torn down for {session_id}");
    }
}
