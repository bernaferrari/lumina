# Round-2 audit constraints (LuminaFlex, post-fix HEAD 63dad92)

Repo: `/Users/bernardoferrari/Documents/kotlin/remote`. A previous audit+fix pass landed 61 confirmed fixes. Your job now: find what STILL keeps your dimension below 8.5/10.

## Bar definition
A dimension is ≥8.5 when: no known critical/major defects in shipped paths, the layer is tested where testable without physical devices, and docs/CI make no false claims about it. Findings that REQUIRE hardware (physical device labs, competitor latency bakeoffs, app-store signing) are OUT OF SCOPE — do not report them.

## Hard rules
1. READ-ONLY — no edits, no builds/tests/linters/formatters/git mutations.
2. Only report NEW or REMAINING issues. Anything already fixed at HEAD is not a finding — verify against current code before claiming.
3. Cite exact file:line evidence you personally read. No speculation, no style nits, no hypotheticals.
4. Severity honestly: `major` = user-visible breakage/security/real defect; `minor` = real but small. A finding must be actionable by a code change in this repo.
