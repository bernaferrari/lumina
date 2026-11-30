use super::*;

fn ip(text: &str) -> IpAddr {
    text.parse().unwrap()
}

/// A distinct commitment per call, as real requests have.
fn commitment(seed: u64) -> [u8; 32] {
    let mut out = [0u8; 32];
    out[..8].copy_from_slice(&seed.to_be_bytes());
    out[31] = 1;
    out
}

fn question(id: &str, expires_ms: u64) -> PendingQuestion {
    PendingQuestion {
        id: id.into(),
        name: "Phone".into(),
        from: "10.0.0.2".into(),
        code: "123 456".into(),
        expires_ms,
    }
}

#[test]
fn each_choice_grants_exactly_its_scopes_and_never_companion_access() {
    assert!(Grant::Decline.scopes().is_empty());
    assert_eq!(Grant::View.scopes(), vec!["view"]);
    assert_eq!(
        Grant::ControlWithFiles.scopes(),
        vec!["view", "input", "clipboard", "file_transfer"]
    );
    // Even a host that would allow everything only hands out what was chosen.
    let ceiling: Vec<String> = [
        "view",
        "input",
        "clipboard",
        "file_transfer",
        "app_launch",
        "theme",
        "system",
        "tunnel",
    ]
    .map(String::from)
    .to_vec();
    for grant in [
        Grant::Decline,
        Grant::View,
        Grant::Control,
        Grant::ControlWithFiles,
    ] {
        let scopes = granted_scopes(&ceiling, grant);
        assert_eq!(scopes, grant.scopes());
        for companion in ["app_launch", "theme", "system", "tunnel"] {
            assert!(!scopes.iter().any(|scope| scope == companion));
        }
    }
    // A host ceiling without files can't be widened by the owner's choice.
    let no_files: Vec<String> = ["view", "input", "clipboard"].map(String::from).to_vec();
    assert_eq!(
        granted_scopes(&no_files, Grant::ControlWithFiles),
        vec!["view", "input", "clipboard"]
    );
}

#[test]
fn only_known_words_answer() {
    assert_eq!(Grant::parse("decline"), Some(Grant::Decline));
    assert_eq!(Grant::parse("view"), Some(Grant::View));
    assert_eq!(Grant::parse("control"), Some(Grant::Control));
    assert_eq!(Grant::parse("allow"), Some(Grant::Control));
    assert_eq!(Grant::parse("files"), Some(Grant::ControlWithFiles));
    for word in ["", "yes", "Allow", "ok", "all"] {
        assert_eq!(Grant::parse(word), None, "{word}");
    }
}

#[test]
fn every_system_prompt_defaults_to_decline() {
    let question = question("abc123", u64::MAX);
    // notify-send lists Decline first and names no default action, so clicking the toast
    // itself (or a stray Enter on it) answers nothing.
    let args = notify_send_args(&question);
    let actions: Vec<_> = args
        .iter()
        .filter(|arg| arg.starts_with("--action="))
        .collect();
    assert_eq!(actions[0], "--action=decline=Decline");
    assert!(
        !actions
            .iter()
            .any(|action| action.starts_with("--action=default"))
    );
    assert!(args.iter().any(|arg| arg.contains("123 456")));
    assert!(args.iter().any(|arg| arg.contains("not verified")));
    // The macOS list preselects Decline, and its cancel button is Decline too.
    let script = macos_script(&question);
    assert!(script.contains("default items {\"Decline\"}"), "{script}");
    assert!(
        script.contains("cancel button name \"Decline\""),
        "{script}"
    );
    assert!(
        script.starts_with("choose from list {\"Decline\","),
        "{script}"
    );
    assert!(!script.contains("display dialog"));
    assert_eq!(parse_prompt_output("false\n"), Some(Grant::Decline));
    assert_eq!(parse_prompt_output("Decline\n"), Some(Grant::Decline));
    assert_eq!(parse_prompt_output("View only\n"), Some(Grant::View));
    assert_eq!(parse_prompt_output("control\n"), Some(Grant::Control));
    assert_eq!(parse_prompt_output("Full control\n"), Some(Grant::Control));
    // A closed toast or anything unexpected is no answer, never an approval.
    for said in ["", "\n", "1", "Allow control", "button returned:Allow"] {
        assert_eq!(parse_prompt_output(said), None, "{said}");
    }
}

#[test]
fn the_name_is_marked_as_the_devices_own_claim() {
    assert_eq!(prompt_title("Phone"), "“Phone” wants to connect");
    let body = prompt_body(&question("abc", 0));
    assert!(body.contains("Name sent by the device, not verified."));
    assert!(body.contains("From 10.0.0.2."));
    assert!(body.contains("Security code: 123 456"));
}

#[test]
fn names_cannot_break_out_of_prompts() {
    assert_eq!(
        clean("Phone\" & do shell script \"x"),
        Some("Phone  do shell script x".into())
    );
    assert_eq!(clean("\n"), None);
    // Direction overrides and invisible characters can't disguise the name.
    assert_eq!(
        clean("Phone\u{202E}deifirev\u{200B}”"),
        Some("Phonedeifirev".into())
    );
}

#[tokio::test]
async fn dismissal_finishes_before_the_next_request_can_be_admitted() {
    let path = std::env::temp_dir().join(format!("lumina-prompt-dismiss-{}", std::process::id()));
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
fn a_noisy_device_holds_one_slot_and_others_still_get_through() {
    let mut gate = Gate::default();
    let now = Instant::now();
    let noisy = gate
        .admit(now, ip("10.0.0.66"), "Noisy", &commitment(1))
        .unwrap();
    // Asking again, from the same address or under another name, doesn't take more.
    assert!(
        gate.admit(now, ip("10.0.0.66"), "Noisy 2", &commitment(2))
            .is_err()
    );
    // The device the owner expects is not crowded out.
    let expected = gate
        .admit(now, ip("10.0.0.2"), "Bernardo's phone", &commitment(3))
        .unwrap();
    let third = gate
        .admit(now, ip("10.0.0.3"), "Tablet", &commitment(4))
        .unwrap();
    // A fourth concurrent prompt waits.
    assert!(
        gate.admit(now, ip("10.0.0.4"), "Laptop", &commitment(5))
            .is_err()
    );
    gate.finish(noisy, now, false);
    gate.admit(now, ip("10.0.0.4"), "Laptop", &commitment(6))
        .unwrap();
    gate.finish(expected, now, false);
    gate.finish(third, now, false);
}

#[test]
fn one_claimed_name_holds_one_slot_whatever_its_address() {
    let mut gate = Gate::default();
    let now = Instant::now();
    gate.admit(now, ip("10.0.0.2"), "iPhone", &commitment(1))
        .unwrap();
    assert!(
        gate.admit(now, ip("10.0.0.3"), "IPHONE", &commitment(2))
            .is_err()
    );
}

#[test]
fn an_ipv6_prefix_is_one_source() {
    let mut gate = Gate::default();
    let now = Instant::now();
    gate.admit(now, ip("2001:db8::1"), "A", &commitment(1))
        .unwrap();
    assert!(
        gate.admit(now, ip("2001:db8::2"), "B", &commitment(2))
            .is_err()
    );
    gate.admit(now, ip("2001:db8:0:1::1"), "C", &commitment(3))
        .unwrap();
    assert_eq!(source_key(ip("::ffff:10.0.0.2")), ip("10.0.0.2"));
}

#[test]
fn per_requester_budgets_do_not_spend_anyone_elses() {
    let mut gate = Gate::default();
    let start = Instant::now();
    let mut seed = 0;
    let mut next = || {
        seed += 1;
        commitment(seed)
    };
    for _ in 0..MAX_PER_SOURCE_PER_MINUTE {
        let ticket = gate
            .admit(start, ip("10.0.0.66"), "Noisy", &next())
            .unwrap();
        gate.finish(ticket, start, false);
    }
    assert!(
        gate.admit(start, ip("10.0.0.66"), "Renamed", &next())
            .is_err()
    );
    // Same name from elsewhere is also out of budget.
    assert!(
        gate.admit(start, ip("10.0.0.67"), "noisy", &next())
            .is_err()
    );
    // Everyone else still has theirs.
    let ticket = gate.admit(start, ip("10.0.0.2"), "Phone", &next()).unwrap();
    gate.finish(ticket, start, false);
    // A minute later the noisy device may ask again.
    let later = start + Duration::from_secs(61);
    gate.admit(later, ip("10.0.0.66"), "Noisy", &next())
        .unwrap();
}

#[test]
fn the_overall_rate_stays_bounded() {
    let mut gate = Gate::default();
    let now = Instant::now();
    for index in 0..MAX_PER_MINUTE {
        let ticket = gate
            .admit(
                now,
                ip(&format!("10.0.1.{index}")),
                &format!("Device {index}"),
                &commitment(index as u64),
            )
            .unwrap();
        gate.finish(ticket, now, false);
    }
    assert!(
        gate.admit(now, ip("10.0.2.1"), "Late", &commitment(999))
            .is_err()
    );
}

#[test]
fn a_replayed_commitment_is_refused() {
    let mut gate = Gate::default();
    let now = Instant::now();
    let ticket = gate
        .admit(now, ip("10.0.0.2"), "Phone", &commitment(7))
        .unwrap();
    gate.finish(ticket, now, false);
    assert_eq!(
        gate.admit(now, ip("10.0.0.3"), "Other", &commitment(7)),
        Err("That request was already used. Ask again.")
    );
}

#[test]
fn a_declined_device_cools_down() {
    let mut gate = Gate::default();
    let now = Instant::now();
    let ticket = gate
        .admit(now, ip("10.0.0.2"), "Phone", &commitment(1))
        .unwrap();
    gate.finish(ticket, now, true);
    assert!(
        gate.admit(now, ip("10.0.0.2"), "Phone", &commitment(2))
            .is_err()
    );
    gate.admit(now, ip("10.0.0.3"), "Tablet", &commitment(3))
        .unwrap();
    let later = now + DECLINED_COOL_DOWN + Duration::from_secs(1);
    gate.admit(later, ip("10.0.0.2"), "Phone", &commitment(4))
        .unwrap();
}

#[test]
fn questions_are_listed_oldest_first_and_answers_stay_in_the_sharing_folder() {
    let sharing = std::env::temp_dir().join(format!("lumina-questions-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&sharing);
    std::fs::create_dir_all(&sharing).unwrap();
    let now = crate::now_millis();
    for (id, expires) in [
        ("later", now + 50_000),
        ("first", now + 10_000),
        ("gone", now - 1),
    ] {
        std::fs::write(
            question_path(&sharing, id),
            serde_json::to_vec(&question(id, expires)).unwrap(),
        )
        .unwrap();
    }
    std::fs::write(
        sharing.join("access-question-bad.json"),
        serde_json::to_vec(&question("../escape", now + 10_000)).unwrap(),
    )
    .unwrap();
    let ids: Vec<_> = pending_questions(&sharing)
        .into_iter()
        .map(|question| question.id)
        .collect();
    assert_eq!(ids, vec!["first", "later"]);
    assert_eq!(pending_question(&sharing).unwrap().id, "first");
    write_answer(&sharing, "first", Grant::View).unwrap();
    let answer: Answer =
        serde_json::from_slice(&std::fs::read(answer_path(&sharing, "first")).unwrap()).unwrap();
    assert_eq!(answer.grant, Grant::View);
    assert!(write_answer(&sharing, "../escape", Grant::Control).is_err());
    assert!(write_answer(&sharing, "", Grant::Control).is_err());
    std::fs::remove_dir_all(&sharing).unwrap();
}

#[test]
fn question_ids_are_bounded_alphanumeric_and_fallible_api() {
    let id = question_id().unwrap();
    assert_eq!(id.len(), 16);
    assert!(id.bytes().all(|byte| byte.is_ascii_alphanumeric()));
    assert!(valid_id(&id));
}
