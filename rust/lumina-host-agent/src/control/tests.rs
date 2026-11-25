mod desktop_idle_tests {
    use super::super::*;

    #[test]
    fn active_deliberate_skip_relayed_only_to_video_subscribers() {
        let now = 10_000u64;
        // Fresh deliberate skip + subscribed viewer: relay.
        assert!(should_relay_desktop_idle(true, now - 500, now));
        // Same fresh skip, but the viewer turned video off: never relay —
        // an unsubscribed session must not consume idle statements.
        assert!(!should_relay_desktop_idle(false, now - 500, now));
    }

    #[test]
    fn stale_or_absent_skip_stamp_never_relayed() {
        let now = 10_000u64;
        // The capture loop stopped skipping (encoding, failed, or dead):
        // past the freshness window the statement must go quiet, so the
        // viewer's health policy can fall back to Interrupted.
        assert!(!should_relay_desktop_idle(
            true,
            now - DESKTOP_IDLE_SIGNAL_FRESHNESS_MS - 1,
            now
        ));
        // Exactly at the window edge is still fresh.
        assert!(should_relay_desktop_idle(
            true,
            now - DESKTOP_IDLE_SIGNAL_FRESHNESS_MS,
            now
        ));
        // Never skipped (0) — e.g. companion-only host without a worker.
        assert!(!should_relay_desktop_idle(true, 0, now));
    }
}

mod lease_tests {
    use super::super::*;

    #[test]
    fn raw_input_requires_both_existing_permission_and_control_ownership() {
        assert!(raw_input_authorized(
            HostPermissions {
                view: true,
                input: true,
                clipboard: false,
                files: false,
                app_launch: false,
                theme: false,
                system: false,
                admin: false,
            },
            true,
        ));
        assert!(!raw_input_authorized(
            HostPermissions {
                view: true,
                input: true,
                clipboard: false,
                files: false,
                app_launch: false,
                theme: false,
                system: false,
                admin: false,
            },
            false,
        ));
        assert!(!raw_input_authorized(
            HostPermissions {
                view: true,
                input: false,
                clipboard: true,
                files: true,
                app_launch: false,
                theme: false,
                system: false,
                admin: false,
            },
            true,
        ));
    }

    #[test]
    fn input_failure_is_emitted_as_one_actionable_host_event() {
        let mut input = input_injection::InputInjector::failed(
            input_injection::InputFailureReason::QueueOverflow,
        );
        let message = take_input_failure_message(&mut input).expect("failure event");
        assert_eq!(message.kind, lumina_core::control::MSG_CHAT);
        let chat = message.parse_chat().expect("chat payload");
        assert!(chat.from_host);
        assert_eq!(
            chat.text,
            "input_failed code=queue_overflow recoverable=true message=Remote input stopped: the host input queue overflowed. Reconnect to resume control."
        );
        assert!(take_input_failure_message(&mut input).is_none());
    }
}

mod permission_tests {
    use super::super::*;

    fn all() -> HostPermissions {
        HostPermissions {
            view: true,
            input: true,
            clipboard: true,
            files: true,
            app_launch: true,
            theme: true,
            system: true,
            admin: true,
        }
    }

    fn none() -> HostPermissions {
        HostPermissions {
            view: false,
            input: false,
            clipboard: false,
            files: false,
            app_launch: false,
            theme: false,
            system: false,
            admin: false,
        }
    }

    fn scopes(values: &[&str]) -> Vec<String> {
        values.iter().map(|value| (*value).to_owned()).collect()
    }

    #[test]
    fn legacy_scopes_do_not_gain_new_privileged_permissions() {
        let permissions = effective_permissions(
            &all(),
            &scopes(&["view", "input", "clipboard", "file_transfer"]),
            &all(),
        );
        assert!(permissions.view);
        assert!(permissions.input);
        assert!(permissions.clipboard);
        assert!(permissions.files);
        assert!(!permissions.app_launch);
        assert!(!permissions.theme);
        assert!(!permissions.system);
        assert!(!permissions.admin);
    }

    #[test]
    fn privileged_scopes_are_independently_mapped() {
        let permissions = effective_permissions(
            &all(),
            &scopes(&["view", "app_launch", "theme", "system", "admin"]),
            &all(),
        );
        assert!(permissions.view);
        assert!(!permissions.input);
        assert!(!permissions.files);
        assert!(permissions.app_launch);
        assert!(permissions.theme);
        assert!(permissions.system);
        assert!(permissions.admin);
    }

    #[test]
    fn watch_only_host_denies_input_despite_device_scope() {
        // Host started with --watch-only; the paired device was granted
        // [view, input]. The intersection must keep input denied.
        let mut host = all();
        host.input = false;
        let permissions = effective_permissions(&host, &scopes(&["view", "input"]), &all());
        assert!(permissions.view);
        assert!(!permissions.input);
    }

    #[test]
    fn view_only_device_denies_input_on_broad_host() {
        // Broad host policy, but the device was only paired for viewing.
        let permissions = effective_permissions(&all(), &scopes(&["view"]), &all());
        assert!(permissions.view);
        assert!(!permissions.input);
        assert!(!permissions.clipboard);
        assert!(!permissions.files);
    }

    #[test]
    fn broad_host_and_device_grant_full_permissions() {
        let permissions = effective_permissions(
            &all(),
            &scopes(&[
                "view",
                "input",
                "clipboard",
                "file_transfer",
                "app_launch",
                "theme",
                "system",
                "admin",
            ]),
            &all(),
        );
        assert_eq!(permissions, all());
    }

    #[test]
    fn capability_constraint_narrows_the_intersection() {
        // The third input must be able to revoke what both host and device
        // granted (runtime capability availability).
        let mut available = all();
        available.input = false;
        available.view = false;
        let permissions = effective_permissions(&all(), &scopes(&["view", "input"]), &available);
        assert!(!permissions.view);
        assert!(!permissions.input);
    }

    #[test]
    fn host_admin_flag_bounds_device_admin_scope() {
        // Default CLI flags leave admin off; an enrolled admin scope must
        // not promote the session (the pre-fix escalation path).
        let mut host = all();
        host.admin = false;
        let permissions = effective_permissions(&host, &scopes(&["view", "admin"]), &all());
        assert!(permissions.view);
        assert!(!permissions.admin);
    }

    #[test]
    fn no_scope_grants_nothing_even_on_an_all_host() {
        assert_eq!(effective_permissions(&all(), &scopes(&[]), &all()), none());
    }
}
