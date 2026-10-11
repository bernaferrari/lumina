//! "Ask to connect": a device that isn't paired asks, the person at this computer answers.
//!
//! Like AnyDesk's accept prompt, without a password to read out. One question at a time,
//! a bounded number per minute, and a short cool-down for a device someone declined, so a
//! stranger on the network can't bury the screen in prompts. Allowing pairs the device for
//! good, exactly as a pairing link would.
use std::collections::{HashMap, VecDeque};
use std::future::Future;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use lumina_core::control::{
    AccessDecisionPayload, AccessRequestPayload, ControlMessage, MSG_ACCESS_DECISION,
};
use lumina_core::error::Result;
use lumina_transport::handshake::HandshakeIo;
use lumina_transport::quic::ControlStream;
use parking_lot::Mutex;
use tracing::{info, warn};

/// How long the question stays on the screen.
pub const ANSWER_WINDOW: Duration = Duration::from_secs(60);
const MAX_PER_MINUTE: usize = 4;
const DECLINED_COOL_DOWN: Duration = Duration::from_secs(30);

struct Settings {
    trust_store: PathBuf,
    certificate: Vec<u8>,
    host_name: String,
    scopes: Vec<String>,
}

#[derive(Default)]
struct Gate {
    asking: bool,
    recent: VecDeque<Instant>,
    declined: HashMap<IpAddr, Instant>,
}

static SETTINGS: OnceLock<Settings> = OnceLock::new();
static GATE: Mutex<Option<Gate>> = Mutex::new(None);

/// Turn the feature on for this host; without it requests are politely refused.
pub fn configure(
    trust_store: PathBuf,
    certificate: Vec<u8>,
    host_name: String,
    scopes: Vec<String>,
) {
    let _ = SETTINGS.set(Settings {
        trust_store,
        certificate,
        host_name,
        scopes,
    });
}

/// Replays the message read to tell an access request from a handshake.
pub struct Peeked<'a> {
    pub first: Option<ControlMessage>,
    pub inner: &'a mut ControlStream,
}

impl HandshakeIo for Peeked<'_> {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        self.inner.send_msg(message)
    }

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        match self.first.take() {
            Some(message) => Box::pin(async move { Ok(message) }),
            None => self.inner.recv_msg(),
        }
    }

    fn enable_control_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) -> Result<()> {
        self.inner.enable_control_crypto(send_key, recv_key)
    }
}

enum Admission {
    Ask,
    Refuse(&'static str),
}

fn admit(remote: IpAddr) -> Admission {
    let mut guard = GATE.lock();
    let gate = guard.get_or_insert_with(Gate::default);
    let now = Instant::now();
    gate.recent
        .retain(|at| now.duration_since(*at) < Duration::from_secs(60));
    gate.declined
        .retain(|_, at| now.duration_since(*at) < DECLINED_COOL_DOWN);
    if gate.asking {
        return Admission::Refuse("Someone else is asking right now. Try again in a minute.");
    }
    if gate.declined.contains_key(&remote) {
        return Admission::Refuse("Declined on that computer. Try again later.");
    }
    if gate.recent.len() >= MAX_PER_MINUTE {
        return Admission::Refuse("Too many requests. Try again in a minute.");
    }
    gate.recent.push_back(now);
    gate.asking = true;
    Admission::Ask
}

fn finished(remote: IpAddr, declined: bool) {
    let mut guard = GATE.lock();
    let gate = guard.get_or_insert_with(Gate::default);
    gate.asking = false;
    if declined {
        gate.declined.insert(remote, Instant::now());
    }
}

/// Answer one access request on this control stream, then return; the device reconnects
/// with its new credential if it was let in.
pub async fn handle(
    control: &mut ControlStream,
    message: ControlMessage,
    remote: SocketAddr,
    verification_hex: &str,
) -> Result<()> {
    let refuse = |host_name: String, message: &str| AccessDecisionPayload {
        granted: false,
        credential: None,
        device_id: None,
        scopes: Vec::new(),
        host_name,
        message: Some(message.to_owned()),
    };
    let Some(settings) = SETTINGS.get() else {
        return reply(
            control,
            &refuse(
                String::new(),
                "This computer doesn't take requests. Pair with its code instead.",
            ),
        )
        .await;
    };
    let request: AccessRequestPayload = match serde_json::from_slice(&message.payload) {
        Ok(request) => request,
        Err(_) => {
            return reply(
                control,
                &refuse(settings.host_name.clone(), "That request couldn't be read."),
            )
            .await
        }
    };
    let name = clean(&request.device_name).unwrap_or_else(|| "A device".to_owned());
    if let Admission::Refuse(why) = admit(remote.ip()) {
        return reply(control, &refuse(settings.host_name.clone(), why)).await;
    }
    info!("{name} at {} asks to connect", remote.ip());
    let code = verification_hex[..16]
        .to_uppercase()
        .as_bytes()
        .chunks(4)
        .map(|chunk| std::str::from_utf8(chunk).unwrap())
        .collect::<Vec<_>>()
        .join(" ");
    // The device can withdraw the question (or vanish); then it leaves the screen at once.
    let mut withdrew = false;
    let answer = tokio::select! {
        answer = ask_person(&name, remote.ip(), &code) => answer,
        _ = control.recv_message() => {
            withdrew = true;
            None
        }
    };
    // Killing notify-send only ends its waiter: it does not dismiss the toast.
    // Keep admission closed until the old prompt has gone, so cleanup cannot
    // accidentally dismiss a subsequent request from a device with the same name.
    dismiss_prompt(&name).await;
    if let Some(sharing) = sharing_dir() {
        let _ = std::fs::remove_file(question_path(&sharing));
        let _ = std::fs::remove_file(answer_path(&sharing));
    }
    finished(remote.ip(), answer.as_ref().is_some_and(Vec::is_empty));
    if withdrew {
        info!("{name} withdrew its request");
        return Ok(());
    }
    let decision = match answer {
        Some(ref approved_scopes) if !approved_scopes.is_empty() => {
            match enroll(settings, &name, approved_scopes) {
                Ok((device_id, credential, scopes)) => AccessDecisionPayload {
                    granted: true,
                    credential: Some(credential),
                    device_id: Some(device_id),
                    scopes,
                    host_name: settings.host_name.clone(),
                    message: None,
                },
                Err(error) => {
                    warn!("couldn't pair {name}: {error}");
                    refuse(
                        settings.host_name.clone(),
                        "Allowed, but this computer couldn't save the pairing.",
                    )
                }
            }
        }
        Some(_) => refuse(
            settings.host_name.clone(),
            &format!("Declined on {}.", settings.host_name),
        ),
        None => refuse(
            settings.host_name.clone(),
            &format!(
                "Not allowed on {}. Nobody answered, or the question was closed.",
                settings.host_name
            ),
        ),
    };
    reply(control, &decision).await
}

async fn reply(control: &mut ControlStream, decision: &AccessDecisionPayload) -> Result<()> {
    let payload = serde_json::to_vec(decision)
        .map_err(|error| lumina_core::error::LuminaError::Transport(error.to_string()))?;
    control
        .send_message(&ControlMessage {
            kind: MSG_ACCESS_DECISION,
            payload,
        })
        .await?;
    // Let the answer reach the device before the session unwinds and closes the stream.
    tokio::time::sleep(Duration::from_millis(300)).await;
    Ok(())
}

fn enroll(
    settings: &Settings,
    name: &str,
    approved: &[String],
) -> anyhow::Result<(String, String, Vec<String>)> {
    let credential = crate::generate_device_credential()?;
    let device_id = format!(
        "viewer-{}",
        crate::generate_device_credential()?.replace(['/', '+', '='], "")
    );
    let mut store = crate::trust_store::DeviceTrustStore::load_or_migrate(
        &settings.trust_store,
        &settings.certificate,
        None,
    )?;
    let scopes: Vec<_> = settings
        .scopes
        .iter()
        .filter(|scope| approved.contains(scope))
        .cloned()
        .collect();
    store.enroll(&device_id, name, &credential, &scopes)?;
    crate::device_activity::name_device(&settings.trust_store, &device_id, name);
    Ok((device_id, credential, scopes))
}

/// Printable, single line, bounded, and safe inside a notification or an AppleScript string.
fn clean(raw: &str) -> Option<String> {
    let name: String = raw
        .chars()
        .filter(|c| !c.is_control() && !matches!(c, '"' | '\\' | '<' | '>' | '&'))
        .take(48)
        .collect::<String>()
        .trim()
        .to_owned();
    (!name.is_empty()).then_some(name)
}

/// The question waiting for an answer, for the Lumina panel and `share answer`.
#[derive(serde::Serialize, serde::Deserialize, Clone, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PendingQuestion {
    pub id: String,
    pub name: String,
    pub from: String,
    pub code: String,
    pub expires_ms: u64,
}

#[derive(serde::Serialize, serde::Deserialize)]
pub struct Answer {
    pub id: String,
    pub allow: bool,
    #[serde(default)]
    pub view_only: bool,
}

/// Next to the trust store's folder: `<sharing>/access-question.json` and `access-answer.json`.
pub fn question_path(sharing: &std::path::Path) -> PathBuf {
    sharing.join("access-question.json")
}

pub fn answer_path(sharing: &std::path::Path) -> PathBuf {
    sharing.join("access-answer.json")
}

/// The question on screen right now, if it hasn't expired.
pub fn pending_question(sharing: &std::path::Path) -> Option<PendingQuestion> {
    let question: PendingQuestion =
        serde_json::from_slice(&std::fs::read(question_path(sharing)).ok()?).ok()?;
    (question.expires_ms > crate::now_millis()).then_some(question)
}

fn sharing_dir() -> Option<PathBuf> {
    // identity/device-trust.json → the sharing folder that holds identity/.
    SETTINGS
        .get()?
        .trust_store
        .parent()?
        .parent()
        .map(PathBuf::from)
}

/// Some(true) allowed, Some(false) declined, None when nobody answered in time.
/// Every way to answer races: the Lumina panel (and `share answer`), and the system prompt.
fn approval_scopes(allow: bool, view_only: bool) -> Vec<String> {
    if !allow {
        return Vec::new();
    }
    if view_only {
        return vec!["view".into()];
    }
    ["view", "input", "clipboard"]
        .into_iter()
        .map(String::from)
        .collect()
}

async fn ask_person(name: &str, from: IpAddr, code: &str) -> Option<Vec<String>> {
    let sharing = sharing_dir()?;
    let id = crate::generate_device_credential()
        .ok()?
        .chars()
        .filter(char::is_ascii_alphanumeric)
        .take(16)
        .collect::<String>();
    let question = PendingQuestion {
        id: id.clone(),
        name: name.to_owned(),
        from: from.to_string(),
        code: code.to_owned(),
        expires_ms: crate::now_millis() + ANSWER_WINDOW.as_millis() as u64,
    };
    let _ = std::fs::remove_file(answer_path(&sharing));
    std::fs::write(question_path(&sharing), serde_json::to_vec(&question).ok()?).ok()?;
    let panel_opened = open_panel().await;
    let poll = async {
        loop {
            tokio::time::sleep(Duration::from_millis(250)).await;
            if let Some(answer) = std::fs::read(answer_path(&sharing))
                .ok()
                .and_then(|bytes| serde_json::from_slice::<Answer>(&bytes).ok())
                .filter(|answer| answer.id == id)
            {
                return approval_scopes(answer.allow, answer.view_only);
            }
        }
    };
    let prompt = async {
        // The panel already presents Allow/Decline with the verification code.
        // A second toast would cover it and ask the same question twice.
        if panel_opened {
            return std::future::pending().await;
        }
        match system_prompt(name, code).await {
            Some(answer) => answer,
            // A closed or buttonless notification isn't an answer; the panel may still give one.
            None => std::future::pending().await,
        }
    };
    let result = tokio::time::timeout(ANSWER_WINDOW, async {
        tokio::select! {
            answer = poll => answer,
            answer = prompt => answer,
        }
    })
    .await
    .ok();
    let _ = std::fs::remove_file(question_path(&sharing));
    let _ = std::fs::remove_file(answer_path(&sharing));
    result
}

/// Omarchy: open Lumina's bar panel, where the question shows with Allow and Decline.
async fn open_panel() -> bool {
    #[cfg(target_os = "linux")]
    {
        let shell = std::path::Path::new("/usr/share/omarchy/shell");
        if shell.is_dir() {
            let mut command = tokio::process::Command::new("/usr/share/omarchy/bin/omarchy-shell");
            command
                .env("OMARCHY_PATH", "/usr/share/omarchy")
                .env("OMARCHY_SHELL_IPC_TIMEOUT", "1s")
                .args(["lumina", "ask"]);
            return run_shell_command(command).await;
        }
    }
    false
}

/// The supported Omarchy shell persists popups across restarts. Explicitly
/// dismiss this request on answer, withdrawal and expiry, using its public IPC.
/// The shell helper also recovers WAYLAND_DISPLAY for systemd-launched hosts.
async fn dismiss_prompt(name: &str) {
    #[cfg(target_os = "linux")]
    {
        let title = format!("{name} wants to connect");
        let mut command = tokio::process::Command::new("/usr/share/omarchy/bin/omarchy-shell");
        command
            .env("OMARCHY_PATH", "/usr/share/omarchy")
            .env("OMARCHY_SHELL_IPC_TIMEOUT", "1s")
            .args(["notifications", "dismiss", &title]);
        let _ = run_shell_command(command).await;
    }
    #[cfg(not(target_os = "linux"))]
    let _ = name;
}

#[cfg(any(target_os = "linux", test))]
async fn run_shell_command(mut command: tokio::process::Command) -> bool {
    // A missing or wedged desktop shell must not stall the access decision.
    command
        .kill_on_drop(true)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    matches!(
        tokio::time::timeout(Duration::from_secs(2), command.status()).await,
        Ok(Ok(status)) if status.success()
    )
}

async fn system_prompt(name: &str, code: &str) -> Option<Vec<String>> {
    let title = format!("{name} wants to connect");
    let body = format!("Code: {code}\nAllow only if it matches your device.");
    #[cfg(target_os = "linux")]
    let command = {
        let mut command = tokio::process::Command::new("notify-send");
        command.args([
            "--app-name=Lumina",
            // Critical notifications never expire in Omarchy and are restored
            // indefinitely on shell restart. The panel owns the full answer
            // window; its toast is a normal, bounded reminder.
            "--urgency=normal",
            "--transient",
            &format!("--expire-time={}", ANSWER_WINDOW.as_millis()),
            "--wait",
            "--action=view=View only",
            "--action=allow=Allow control",
            "--action=deny=Decline",
            &title,
            &body,
        ]);
        command
    };
    #[cfg(target_os = "macos")]
    let command = {
        let script = format!(
            "display dialog \"{body}\" with title \"{title}\" buttons {{\"Decline\", \"View only\", \"Allow control\"}} default button \"Decline\" giving up after {}",
            ANSWER_WINDOW.as_secs()
        );
        let mut command = tokio::process::Command::new("osascript");
        command.args(["-e", &script]);
        command
    };
    #[cfg(not(any(target_os = "linux", target_os = "macos")))]
    {
        let _ = (title, body);
        return None;
    }
    #[cfg(any(target_os = "linux", target_os = "macos"))]
    {
        let mut command = command;
        command
            .kill_on_drop(true)
            .stdin(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        let output = command.output().await.ok()?;
        let said = String::from_utf8_lossy(&output.stdout);
        if said.contains("view") || said.contains("button returned:View only") {
            return Some(approval_scopes(true, true));
        }
        if said.contains("allow") || said.contains("button returned:Allow") {
            Some(approval_scopes(true, false))
        } else if said.contains("deny") || said.contains("button returned:Decline") {
            Some(Vec::new())
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn approval_grants_only_the_selected_control_permissions() {
        assert!(approval_scopes(false, false).is_empty());
        assert_eq!(approval_scopes(true, true), vec!["view"]);
        assert_eq!(
            approval_scopes(true, false),
            vec!["view", "input", "clipboard"]
        );
    }

    #[test]
    fn names_cannot_break_out_of_prompts() {
        assert_eq!(
            clean("Phone\" & do shell script \"x"),
            Some("Phone  do shell script x".into())
        );
        assert_eq!(clean("\n"), None);
    }

    #[tokio::test]
    async fn dismissal_finishes_before_the_next_request_can_be_admitted() {
        let path =
            std::env::temp_dir().join(format!("lumina-prompt-dismiss-{}", std::process::id()));
        let mut command = tokio::process::Command::new("sh");
        command.args(["-c", "sleep 0.05; printf dismissed > \"$1\"", "test"]);
        command.arg(&path);
        assert!(run_shell_command(command).await);
        assert_eq!(std::fs::read(&path).unwrap(), b"dismissed");
        std::fs::remove_file(path).unwrap();
    }

    #[tokio::test]
    async fn an_unresponsive_shell_cannot_hold_up_the_access_decision() {
        let mut command = tokio::process::Command::new("sh");
        command.args(["-c", "exec sleep 30"]);
        let start = tokio::time::Instant::now();
        assert!(!run_shell_command(command).await);
        assert!(start.elapsed() < Duration::from_secs(3));
    }

    #[test]
    fn one_question_at_a_time_and_cool_down_after_decline() {
        *GATE.lock() = None;
        let a: IpAddr = "10.0.0.2".parse().unwrap();
        let b: IpAddr = "10.0.0.3".parse().unwrap();
        assert!(matches!(admit(a), Admission::Ask));
        assert!(matches!(admit(b), Admission::Refuse(_)));
        finished(a, true);
        assert!(matches!(admit(a), Admission::Refuse(_)));
        assert!(matches!(admit(b), Admission::Ask));
        finished(b, false);
    }
}
