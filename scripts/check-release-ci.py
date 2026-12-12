#!/usr/bin/env python3
"""Require the latest main push CI run for the exact release commit."""
import json
import subprocess


def require_success(runs, commit):
    if not isinstance(runs, list) or len(runs) != 1 or not isinstance(runs[0], dict):
        raise ValueError("No unique CI result for this main commit")
    run = runs[0]
    if (run.get("headSha"), run.get("headBranch"), run.get("event")) != (commit, "main", "push"):
        raise ValueError("CI did not run on the requested main commit")
    if run.get("status") != "completed" or run.get("conclusion") != "success":
        raise ValueError("Wait for a successful CI run on this commit before releasing")


if __name__ == "__main__":
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    payload = subprocess.check_output([
        "gh", "run", "list", "--workflow", "ci.yml", "--branch", "main", "--event", "push",
        "--commit", sha, "--limit", "1", "--json", "headSha,headBranch,event,status,conclusion",
    ], text=True)
    try:
        require_success(json.loads(payload), sha)
    except ValueError as error:
        raise SystemExit(f"Release blocked for {sha}. {error}") from error
    print(f"Verified main CI for {sha}")
