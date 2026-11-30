//! "Ask to connect": a device that isn't paired asks, the person at this computer answers.
//!
//! Like AnyDesk's accept prompt, without a password to read out. Before anything reaches
//! the screen the device and this computer run a commit-then-reveal exchange
//! (`lumina_transport::access`) that yields a six-digit security code bound to both TLS
//! sessions and fresh nonces from both sides; the owner compares it with the device's
//! screen. Every prompt defaults to Decline, and the owner picks what an approval grants:
//! view only, full control (view, input, clipboard), or full control with files. Nothing
//! else (apps, theme, system, tunnels) can be granted from here.
//!
//! A few prompts can wait at once, each requester (source address, claimed device name)
//! holds at most one of them and has its own per-minute budget, so one noisy device can't
//! crowd out the one the owner is expecting. A device someone declined cools down briefly.
use std::collections::{HashMap, VecDeque};
use std::future::Future;
use std::net::{IpAddr, SocketAddr};
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use lumina_core::control::{AccessDecisionPayload, ControlMessage, MSG_ACCESS_DECISION};
use lumina_core::error::Result;
use lumina_crypto::access_sas::format_security_code;
use lumina_transport::access::{ExchangeFailure, parse_ask};
use lumina_transport::handshake::HandshakeIo;
use lumina_transport::quic::ControlStream;
use parking_lot::Mutex;
use tracing::{info, warn};

/// How long the question stays on the screen.
pub const ANSWER_WINDOW: Duration = Duration::from_secs(60);
/// Prompts that can wait for the owner at the same time.
const MAX_PENDING: usize = 3;
/// All requests per minute, from everyone.
const MAX_PER_MINUTE: usize = 12;
/// Requests per minute from one source address (an IPv6 /64 counts as one source).
const MAX_PER_SOURCE_PER_MINUTE: usize = 3;
/// Requests per minute under one claimed device name.
const MAX_PER_NAME_PER_MINUTE: usize = 3;
const DECLINED_COOL_DOWN: Duration = Duration::from_secs(30);
/// Commitments remembered so a replayed ask is refused outright.
const REMEMBERED_COMMITMENTS: usize = 256;
const COMMITMENT_MEMORY: Duration = Duration::from_secs(10 * 60);

struct Settings {
    trust_store: PathBuf,
    certificate: Vec<u8>,
    host_name: String,
    /// The most an approval can ever grant on this host.
    scopes: Vec<String>,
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
    // Questions left behind by a previous run can never be answered.
    if let Some(sharing) = sharing_dir() {
        for question in list_question_files(&sharing) {
            let _ = std::fs::remove_file(question);
        }
    }
}

/// What the owner can choose. Decline comes first and is the default everywhere.
#[derive(serde::Serialize, serde::Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum Grant {
    Decline,
    View,
    Control,
    ControlWithFiles,
}

impl Grant {
    /// The words `share answer` and the prompts use.
    pub fn parse(word: &str) -> Option<Self> {
        match word.trim() {
            "decline" => Some(Self::Decline),
            "view" => Some(Self::View),
            "control" | "allow" => Some(Self::Control),
            "control_with_files" | "files" => Some(Self::ControlWithFiles),
            _ => None,
        }
    }

    /// Never app launch, theme, system or tunnels: those need a pairing link or settings.
    pub fn scopes(self) -> Vec<String> {
        let scopes: &[&str] = match self {
            Self::Decline => &[],
            Self::View => &["view"],
            Self::Control => &["view", "input", "clipboard"],
            Self::ControlWithFiles => &["view", "input", "clipboard", "file_transfer"],
        };
        scopes.iter().map(|scope| (*scope).to_owned()).collect()
    }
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

/// One source: an IPv4 address, or an IPv6 /64 (one host usually owns the whole prefix).
fn source_key(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V4(_) => ip,
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => IpAddr::V4(v4),
            None => {
                let mut segments = v6.segments();
                segments[4..].fill(0);
                IpAddr::V6(segments.into())
            }
        },
    }
}

struct Holder {
    ticket: u64,
    source: IpAddr,
    name: String,
}

/// Who may put a question on screen right now.
#[derive(Default)]
struct Gate {
    next_ticket: u64,
    pending: Vec<Holder>,
    recent: VecDeque<(Instant, IpAddr, String)>,
    declined: HashMap<IpAddr, Instant>,
    commitments: VecDeque<(Instant, [u8; 32])>,
}

impl Gate {
    fn admit(
        &mut self,
        now: Instant,
        remote: IpAddr,
        name: &str,
        commitment: &[u8; 32],
    ) -> std::result::Result<u64, &'static str> {
        let source = source_key(remote);
        let name = name.to_lowercase();
        let minute = Duration::from_secs(60);
        self.recent
            .retain(|(at, _, _)| now.duration_since(*at) < minute);
        self.declined
            .retain(|_, at| now.duration_since(*at) < DECLINED_COOL_DOWN);
        self.commitments
            .retain(|(at, _)| now.duration_since(*at) < COMMITMENT_MEMORY);
        if self
            .commitments
            .iter()
            .any(|(_, seen)| lumina_crypto::access_sas::constant_time_eq(seen, commitment))
        {
            return Err("That request was already used. Ask again.");
        }
        if self.declined.contains_key(&source) {
            return Err("Declined on that computer. Try again later.");
        }
        if self.pending.iter().any(|held| held.source == source) {
            return Err("This device is already asking. Wait for that answer first.");
        }
        if self.pending.iter().any(|held| held.name == name) {
            return Err("A device with that name is already asking. Try again in a minute.");
        }
        if self.pending.len() >= MAX_PENDING {
            return Err("Other devices are asking right now. Try again in a minute.");
        }
        let from_source = self
            .recent
            .iter()
            .filter(|(_, at, _)| *at == source)
            .count();
        let under_name = self.recent.iter().filter(|(_, _, n)| *n == name).count();
        if from_source >= MAX_PER_SOURCE_PER_MINUTE || under_name >= MAX_PER_NAME_PER_MINUTE {
            return Err("Too many requests from this device. Try again in a minute.");
        }
        if self.recent.len() >= MAX_PER_MINUTE {
            return Err("Too many requests. Try again in a minute.");
        }
        if self.commitments.len() >= REMEMBERED_COMMITMENTS {
            self.commitments.pop_front();
        }
        self.commitments.push_back((now, *commitment));
        self.recent.push_back((now, source, name.clone()));
        self.next_ticket += 1;
        let ticket = self.next_ticket;
        self.pending.push(Holder {
            ticket,
            source,
            name,
        });
        Ok(ticket)
    }

    fn finish(&mut self, ticket: u64, now: Instant, declined: bool) {
        let Some(index) = self.pending.iter().position(|held| held.ticket == ticket) else {
            return;
        };
        let held = self.pending.remove(index);
        if declined {
            self.declined.insert(held.source, now);
        }
    }
}

/// A held prompt slot; released (and the outcome recorded) when dropped.
struct Slot {
    ticket: u64,
    declined: bool,
}

impl Slot {
    fn admit(
        remote: IpAddr,
        name: &str,
        commitment: &[u8; 32],
    ) -> std::result::Result<Self, &'static str> {
        let mut guard = GATE.lock();
        let ticket = guard.get_or_insert_with(Gate::default).admit(
            Instant::now(),
            remote,
            name,
            commitment,
        )?;
        Ok(Self {
            ticket,
            declined: false,
        })
    }
}

impl Drop for Slot {
    fn drop(&mut self) {
        if let Some(gate) = GATE.lock().as_mut() {
            gate.finish(self.ticket, Instant::now(), self.declined);
        }
    }
}

/// Answer one access request on this control stream, then return; the device reconnects
/// with its new credential if it was let in.
pub async fn handle(
    control: &mut ControlStream,
    message: ControlMessage,
    remote: SocketAddr,
    channel_binding: [u8; 32],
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
    let ask = match parse_ask(&message) {
        Ok(ask) => ask,
        Err(why) => return reply(control, &refuse(settings.host_name.clone(), why)).await,
    };
    let name = clean(&ask.device_name).unwrap_or_else(|| "Unnamed device".to_owned());
    let mut slot = match Slot::admit(remote.ip(), &name, &ask.commitment) {
        Ok(slot) => slot,
        Err(why) => return reply(control, &refuse(settings.host_name.clone(), why)).await,
    };
    let code = match ask
        .verify(control, &settings.certificate, &channel_binding)
        .await
    {
        Ok(code) => format_security_code(&code),
        Err(failure) => {
            if matches!(failure, ExchangeFailure::Mismatch) {
                warn!(
                    "a request from {} didn't open its commitment; refusing it",
                    remote.ip()
                );
                slot.declined = true;
            }
            return match failure.message() {
                Some(why) => reply(control, &refuse(settings.host_name.clone(), why)).await,
                None => Ok(()),
            };
        }
    };
    info!(
        "a device calling itself {name} at {} asks to connect",
        remote.ip()
    );
    let question_id = match question_id() {
        Ok(id) => id,
        Err(error) => {
            warn!("couldn't allocate an access-question id: {error}");
            return reply(
                control,
                &refuse(
                    settings.host_name.clone(),
                    "This computer couldn't show the request. Try again.",
                ),
            )
            .await;
        }
    };
    let question = PendingQuestion {
        id: question_id,
        name: name.clone(),
        from: remote.ip().to_string(),
        code,
        expires_ms: crate::now_millis() + ANSWER_WINDOW.as_millis() as u64,
    };
    // The device can withdraw the question (or vanish); then it leaves the screen at once.
    let mut withdrew = false;
    let answer = tokio::select! {
        answer = ask_person(&question) => answer,
        _ = control.recv_message() => {
            withdrew = true;
            None
        }
    };
    // Killing notify-send only ends its waiter: it does not dismiss the toast. One name
    // holds at most one slot, so dismissing by title cannot hit another request.
    dismiss_prompt(&question.name).await;
    if let Some(sharing) = sharing_dir() {
        let _ = std::fs::remove_file(question_path(&sharing, &question.id));
        let _ = std::fs::remove_file(answer_path(&sharing, &question.id));
    }
    slot.declined = answer == Some(Grant::Decline);
    drop(slot);
    if withdrew {
        info!("{name} withdrew its request");
        return Ok(());
    }
    let decision = match answer {
        Some(grant) if grant != Grant::Decline => {
            let trust_store = settings.trust_store.clone();
            let certificate = settings.certificate.clone();
            let scopes = settings.scopes.clone();
            let host_name = settings.host_name.clone();
            let enroll_name = name.clone();
            let enrolled = tokio::task::spawn_blocking(move || {
                let owned = Settings {
                    trust_store,
                    certificate,
                    host_name,
                    scopes,
                };
                enroll(&owned, &enroll_name, grant)
            })
            .await
            .map_err(anyhow::Error::from)
            .and_then(|result| result);
            match enrolled {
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

/// The approved scopes, within what this host allows at all.
fn granted_scopes(ceiling: &[String], grant: Grant) -> Vec<String> {
    let approved = grant.scopes();
    ceiling
        .iter()
        .filter(|scope| approved.contains(scope))
        .cloned()
        .collect()
}

fn enroll(
    settings: &Settings,
    name: &str,
    grant: Grant,
) -> anyhow::Result<(String, String, Vec<String>)> {
    let scopes = granted_scopes(&settings.scopes, grant);
    anyhow::ensure!(!scopes.is_empty(), "nothing to grant");
    let credential = crate::pairing_cli::generate_device_credential()?;
    let device_id = format!(
        "viewer-{}",
        crate::pairing_cli::generate_device_credential()?.replace(['/', '+', '='], "")
    );
    let mut store = crate::trust_store::DeviceTrustStore::load_or_migrate(
        &settings.trust_store,
        &settings.certificate,
        None,
    )?;
    store.enroll(&device_id, name, &credential, &scopes)?;
    crate::device_activity::name_device(&settings.trust_store, &device_id, name);
    Ok((device_id, credential, scopes))
}

/// Printable, single line, bounded, and safe inside a notification or an AppleScript
/// string. Invisible and direction-changing characters go too, so a name cannot pose as
/// prompt text it isn't.
fn clean(raw: &str) -> Option<String> {
    let name: String = raw
        .chars()
        .filter(|c| {
            !c.is_control()
                && !matches!(
                    c,
                    '"' | '\\'
                        | '<'
                        | '>'
                        | '&'
                        | '“'
                        | '”'
                        | '\u{061C}'
                        | '\u{200B}'..='\u{200F}'
                        | '\u{202A}'..='\u{202E}'
                        | '\u{2060}'..='\u{206F}'
                        | '\u{FEFF}'
                )
        })
        .take(48)
        .collect::<String>()
        .trim()
        .to_owned();
    (!name.is_empty()).then_some(name)
}

/// A question waiting for an answer, for the Lumina panel and `share answer`.
/// `name` is what the device said about itself; nothing has verified it.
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
    pub grant: Grant,
}

const QUESTION_PREFIX: &str = "access-question-";
const ANSWER_PREFIX: &str = "access-answer-";

/// Ids are 16 random alphanumerics; anything else never becomes part of a path.
fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 32 && id.bytes().all(|b| b.is_ascii_alphanumeric())
}

fn question_id() -> anyhow::Result<String> {
    for _ in 0..8 {
        let id: String = crate::pairing_cli::generate_device_credential()?
            .chars()
            .filter(char::is_ascii_alphanumeric)
            .take(16)
            .collect();
        if id.len() == 16 {
            return Ok(id);
        }
    }
    anyhow::bail!("could not allocate an access-question id")
}

/// Next to the trust store's folder: `<sharing>/access-question-<id>.json`.
pub fn question_path(sharing: &Path, id: &str) -> PathBuf {
    debug_assert!(valid_id(id));
    sharing.join(format!("{QUESTION_PREFIX}{id}.json"))
}

/// `<sharing>/access-answer-<id>.json`, written by `share answer`.
pub fn answer_path(sharing: &Path, id: &str) -> PathBuf {
    debug_assert!(valid_id(id));
    sharing.join(format!("{ANSWER_PREFIX}{id}.json"))
}

fn list_question_files(sharing: &Path) -> Vec<PathBuf> {
    let Ok(entries) = std::fs::read_dir(sharing) else {
        return Vec::new();
    };
    entries
        .filter_map(|entry| entry.ok())
        .map(|entry| entry.path())
        .filter(|path| {
            path.file_name()
                .and_then(|name| name.to_str())
                .is_some_and(|name| {
                    (name.starts_with(QUESTION_PREFIX) || name.starts_with(ANSWER_PREFIX))
                        && name.ends_with(".json")
                })
        })
        .collect()
}

/// Questions on screen right now, oldest first (the one the panel shows).
pub fn pending_questions(sharing: &Path) -> Vec<PendingQuestion> {
    let now = crate::now_millis();
    let mut questions: Vec<PendingQuestion> = list_question_files(sharing)
        .into_iter()
        .filter(|path| {
            path.file_name()
                .and_then(|name| name.to_str())
                .is_some_and(|name| name.starts_with(QUESTION_PREFIX))
        })
        .filter_map(|path| serde_json::from_slice(&std::fs::read(path).ok()?).ok())
        .filter(|question: &PendingQuestion| valid_id(&question.id) && question.expires_ms > now)
        .collect();
    questions.sort_by_key(|question| question.expires_ms);
    questions.truncate(MAX_PENDING);
    questions
}

/// The question the panel shows first, if any.
pub fn pending_question(sharing: &Path) -> Option<PendingQuestion> {
    pending_questions(sharing).into_iter().next()
}

/// Writes the owner's answer for one question.
pub fn write_answer(sharing: &Path, id: &str, grant: Grant) -> anyhow::Result<()> {
    anyhow::ensure!(valid_id(id), "That request id isn't valid.");
    std::fs::write(
        answer_path(sharing, id),
        serde_json::to_vec(&Answer {
            id: id.to_owned(),
            grant,
        })?,
    )?;
    Ok(())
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

/// Some(grant) once someone answered, None when nobody did in time.
/// Every way to answer races: the Lumina panel (and `share answer`), and the system prompt.
async fn ask_person(question: &PendingQuestion) -> Option<Grant> {
    let sharing = sharing_dir()?;
    let question_file = question_path(&sharing, &question.id);
    let answer_file = answer_path(&sharing, &question.id);
    let _ = std::fs::remove_file(&answer_file);
    std::fs::write(&question_file, serde_json::to_vec(question).ok()?).ok()?;
    let panel_opened = open_panel().await;
    let poll = async {
        loop {
            tokio::time::sleep(Duration::from_millis(250)).await;
            if let Some(answer) = std::fs::read(&answer_file)
                .ok()
                .and_then(|bytes| serde_json::from_slice::<Answer>(&bytes).ok())
                .filter(|answer| answer.id == question.id)
            {
                return answer.grant;
            }
        }
    };
    let prompt = async {
        // The panel already presents the choices with the security code.
        // A second toast would cover it and ask the same question twice.
        if panel_opened {
            return std::future::pending().await;
        }
        match system_prompt(question).await {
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
    let _ = std::fs::remove_file(&question_file);
    let _ = std::fs::remove_file(&answer_file);
    result
}

/// Omarchy: open Lumina's bar panel, where the question shows with its choices.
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
        let title = prompt_title(name);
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

/// The device named itself; quoting marks the name as its claim, not a verified fact.
fn prompt_title(name: &str) -> String {
    format!("“{name}” wants to connect")
}

fn prompt_body(question: &PendingQuestion) -> String {
    format!(
        "Name sent by the device, not verified. From {}.\nSecurity code: {}\nAllow only if your device shows the same code.",
        question.from, question.code
    )
}

/// The choices in every system prompt, Decline first. (key, label)
const CHOICES: [(&str, &str); 4] = [
    ("decline", "Decline"),
    ("view", "View only"),
    ("control", "Full control"),
    ("control_with_files", "Full control + files"),
];

#[cfg_attr(not(any(target_os = "linux", test)), allow(dead_code))]
fn notify_send_args(question: &PendingQuestion) -> Vec<String> {
    let mut args = vec![
        "--app-name=Lumina".to_owned(),
        // Critical notifications never expire in Omarchy and are restored
        // indefinitely on shell restart. The panel owns the full answer
        // window; its toast is a normal, bounded reminder.
        "--urgency=normal".to_owned(),
        "--transient".to_owned(),
        format!("--expire-time={}", ANSWER_WINDOW.as_millis()),
        "--wait".to_owned(),
    ];
    // No action is named "default": clicking the toast itself answers nothing.
    args.extend(
        CHOICES
            .iter()
            .map(|(key, label)| format!("--action={key}={label}")),
    );
    args.push(prompt_title(&question.name));
    args.push(prompt_body(question));
    args
}

/// A list rather than buttons: AppleScript dialogs hold three buttons and there are four
/// choices. Decline is preselected, and Return or Cancel both decline.
#[cfg_attr(not(any(target_os = "macos", test)), allow(dead_code))]
fn macos_script(question: &PendingQuestion) -> String {
    let items = CHOICES
        .iter()
        .map(|(_, label)| format!("\"{label}\""))
        .collect::<Vec<_>>()
        .join(", ");
    format!(
        "choose from list {{{items}}} with title \"{}\" with prompt \"{}\" default items {{\"Decline\"}} OK button name \"Choose\" cancel button name \"Decline\"",
        prompt_title(&question.name),
        prompt_body(question).replace('\n', "\" & return & \""),
    )
}

/// What a prompt printed, as an answer. Anything unrecognised is no answer at all.
fn parse_prompt_output(said: &str) -> Option<Grant> {
    let said = said.trim();
    // `choose from list` prints `false` for its cancel button, which is Decline.
    if said == "false" {
        return Some(Grant::Decline);
    }
    CHOICES
        .iter()
        .find(|(key, label)| said == *key || said == *label)
        .and_then(|(key, _)| Grant::parse(key))
}

async fn system_prompt(question: &PendingQuestion) -> Option<Grant> {
    #[cfg(target_os = "linux")]
    let command = {
        let mut command = tokio::process::Command::new("notify-send");
        command.args(notify_send_args(question));
        command
    };
    #[cfg(target_os = "macos")]
    let command = {
        let mut command = tokio::process::Command::new("osascript");
        command.args(["-e", &macos_script(question)]);
        command
    };
    #[cfg(not(any(target_os = "linux", target_os = "macos")))]
    {
        let _ = question;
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
        parse_prompt_output(&String::from_utf8_lossy(&output.stdout))
    }
}

#[cfg(test)]
#[path = "access_request_tests.rs"]
mod tests;
