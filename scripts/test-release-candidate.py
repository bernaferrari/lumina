#!/usr/bin/env python3
"""Check exact signed staging bytes with a disposable test key."""

import importlib.util
import json
from pathlib import Path
import tarfile
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("publish_update", Path(__file__).with_name("publish-update.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
SOURCE = "b" * 40


class ReleaseCandidateTest(unittest.TestCase):
    def test_exact_archive_and_acceptance_are_required(self):
        previous_key = release.PUBLIC_KEY
        self.addCleanup(setattr, release, "PUBLIC_KEY", previous_key)
        with tempfile.TemporaryDirectory(prefix="lumina-candidate-test-") as directory:
            root = Path(directory)
            key = root / "fixture-key.pem"
            release.run("openssl", "genpkey", "-algorithm", "ED25519", "-out", key)
            release.PUBLIC_KEY = root / "fixture-public.pem"
            release.PUBLIC_KEY.write_bytes(release.public_bytes(key))
            payload = root / "lumina-host"
            (payload / "bin").mkdir(parents=True)
            binary = payload / "bin/lumina-host-agent"
            binary.write_bytes(b"release package fixture")
            binary.chmod(0o700)
            (payload / "release.json").write_text(json.dumps({
                "version": "0.1.1", "architecture": "x86_64", "source_revision": SOURCE,
            }))
            archive = root / "lumina-host-linux-x86_64-0.1.1.tar.gz"
            with tarfile.open(archive, "w:gz") as bundle:
                bundle.add(payload, arcname=payload.name)
            release.release_assets(root, "0.1.1", key, [archive])
            result = {"sha256": release.sha(archive), **dict.fromkeys(release.ACCEPTANCE_CASES, "passed")}
            evidence = root / "acceptance.json"
            record = {
                "schema": "lumina.release-acceptance/v1",
                "source_revision": SOURCE,
                "manifest_sha256": release.sha(root / "lumina-update.json"),
                "results": {"linux-x86_64": result},
            }
            evidence.write_text(json.dumps(record))
            release.verify_candidate(root, SOURCE, evidence)
            with self.assertRaisesRegex(ValueError, "source commit"):
                release.verify_candidate(root, "a" * 40, evidence)
            result["update_retry"] = "not_run"
            evidence.write_text(json.dumps(record))
            with self.assertRaisesRegex(ValueError, "missing passing acceptance"):
                release.verify_candidate(root, SOURCE, evidence)
            result["update_retry"] = "passed"
            evidence.write_text(json.dumps(record))
            with archive.open("ab") as changed:
                changed.write(b"replacement archive bytes")
            with self.assertRaisesRegex(ValueError, "does not match the signed bytes"):
                release.verify_candidate(root, SOURCE, evidence)


if __name__ == "__main__":
    unittest.main()
