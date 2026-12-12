#!/usr/bin/env python3
"""The release gate accepts completed main pushes for exactly one revision."""
from pathlib import Path
import runpy

require_success = runpy.run_path(str(Path(__file__).with_name("check-release-ci.py")))["require_success"]
commit = "a" * 40
passed = dict(headSha=commit, headBranch="main", event="push", status="completed", conclusion="success")
require_success([passed], commit)
for runs in ([], [None], [passed, passed], [{}], [dict(passed, headSha="b" * 40)],
             [dict(passed, headBranch="develop")], [dict(passed, event="pull_request")],
             [dict(passed, status="in_progress")], [dict(passed, status="queued", conclusion=None)],
             [dict(passed, conclusion="failure")], [dict(passed, conclusion="cancelled")]):
    try:
        require_success(runs, commit)
    except ValueError:
        continue
    raise AssertionError(f"Expected CI rejection for {runs}")
