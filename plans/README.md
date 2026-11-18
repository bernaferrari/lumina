# Project review follow-up

- [Original review, November 8, 2026](PROJECT_REVIEW_2026-11-08.md): 27 findings and screen-by-screen recommendations.
- [Implemented changes and remaining Linux acceptance](FIXES_AND_LINUX_ACCEPTANCE.md): one row per finding, commands, hardware scenarios, and verification log.
- [November 14 follow-up audit](PROJECT_GAPS_2026-11-14.md): audit findings and the baseline for the November 14 fixes.
- [November 15 follow-up audit](PROJECT_GAPS_2026-11-15.md) lists 43 findings, proposed fixes, and device checks.

The [November 15 Omarchy run](FIXES_AND_LINUX_ACCEPTANCE.md#november-15-omarchy-run) records completed Linux checks. Physical input and display acceptance, off-site forced TURN, and full-duration responsiveness and stability still need candidate results.

## November 17 release audit

The [current audit](PROJECT_GAPS_2026-11-17.md) reviews `6f7991d0`. It includes source findings, the local verification results, the remaining device checks, and the proposed first-release scope.

| Plan | Work | Depends on | Status |
| --- | --- | --- | --- |
| [001](001-restore-release-checks.md) | Restore the local release checks | None | Open |
| [002](002-native-session-ownership.md) | Bind native viewer operations to a connection | 001 for release acceptance | Open |
| [003](003-browser-recovery-and-transfers.md) | Preserve browser files across recovery | 001 for release acceptance | Open |
| [004](004-android-sharing.md) | Fix Android hosting consent and control | 001 for release acceptance | Open |
| [005](005-qualify-and-promote-release.md) | Qualify and promote the exact release candidate | 001 and the fixes for every included capability | Open |
