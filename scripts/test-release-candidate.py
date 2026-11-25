#!/usr/bin/env python3
"""Check exact signed staging bytes with a disposable test key."""

import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from unittest import mock

spec = importlib.util.spec_from_file_location("publish_update", Path(__file__).with_name("publish-update.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
SOURCE = "b" * 40


class ReleaseCandidateTest(unittest.TestCase):
    def test_public_commit_lookup_uses_the_full_tag_ref(self):
        with mock.patch.object(release, "read_public_github", return_value=(SOURCE + "\n").encode()) as read:
            self.assertEqual(release.public_tag_commit("v0.1.1"), SOURCE)
            read.assert_called_once_with("commits/refs/tags/v0.1.1", "application/vnd.github.sha", 128)

    def test_release_packaging_builds_and_packages_the_selected_commit(self):
        with tempfile.TemporaryDirectory(prefix="lumina-source-test-") as directory:
            stage = Path(directory)
            checkout = stage / "checkout"
            checkout.mkdir()
            for path in ("scripts", "rust", "omarchy", "distribution/updates"):
                (checkout / path).mkdir(parents=True)
            shutil.copy2(release.ROOT / "scripts/native-source-identity.py", checkout / "scripts")
            (checkout / "rust/source.txt").write_text("selected source")
            (checkout / "omarchy/install.sh").write_text("selected installer")
            (checkout / "distribution/updates/update-public.pem").write_text("selected key")
            release.run("git", "-C", checkout, "init", "--quiet")
            release.run("git", "-C", checkout, "add", ".")
            release.run("git", "-C", checkout, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                        "-c", "commit.gpgsign=false", "commit", "--quiet", "--no-verify", "-m", "fixture")
            revision = release.run("git", "-C", checkout, "rev-parse", "HEAD").decode().strip()
            real_run = subprocess.run

            def build(command, **kwargs):
                if command[0] != "cargo":
                    return real_run(command, **kwargs)
                source = kwargs["cwd"]
                self.assertNotEqual(source, checkout / "rust")
                self.assertEqual((source / "source.txt").read_text(), "selected source")
                target = command[command.index("--target") + 1]
                build_dir = command[command.index("--target-dir") + 1]
                host = build_dir / target / "release/lumina-host-agent"
                host.parent.mkdir(parents=True)
                host.write_text("#!/bin/sh\nprintf 'lumina-host-agent 0.1.1\\n'\n")
                host.chmod(0o700)

            with (mock.patch.object(release, "ROOT", checkout),
                  mock.patch.object(release.platform, "system", return_value="Linux"),
                  mock.patch.object(release.platform, "machine", return_value="x86_64"),
                  mock.patch.object(release.subprocess, "run", side_effect=build)):
                with self.assertRaisesRegex(ValueError, "current clean checkout"):
                    release.build_host_candidate(stage, "0.1.1", "x86_64", SOURCE)
                archive = release.build_host_candidate(stage, "0.1.1", "x86_64", revision)
                (checkout / "rust/source.txt").write_text("uncommitted source")
                with self.assertRaisesRegex(ValueError, "require a clean Git checkout"):
                    release.build_host_candidate(stage, "0.1.1", "x86_64", revision)
            with tarfile.open(archive) as bundle:
                identity = json.load(bundle.extractfile("lumina-host/release.json"))
                self.assertEqual(identity["source_revision"], revision)
                self.assertEqual(bundle.extractfile("lumina-host/omarchy/install.sh").read(), b"selected installer")

    def test_repository_immutability_requires_an_enabled_response(self):
        with mock.patch.object(release, "run", return_value=b'{"enabled": true}') as call:
            release.verify_repository_immutability()
            self.assertIn("GET", call.call_args.args)
            call.return_value = b'{"enabled": false}'
            with self.assertRaisesRegex(ValueError, "must be enabled"):
                release.verify_repository_immutability()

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

            published = {"tag_name": "v0.1.1", "immutable": True, "draft": False, "prerelease": False}
            public_assets = {
                name: (root / name).read_bytes()
                for name in ("lumina-update.json", "lumina-update.json.sig", "appcast.xml", "appcast.xml.sig", archive.name)
            }

            def download(url, limit, target=None):
                payload = public_assets[url.rsplit("/", 1)[1]]
                self.assertLessEqual(len(payload), limit)
                if target is not None:
                    target.write_bytes(payload)
                    return b""
                return payload

            verifier = release.release_verifier()
            with (mock.patch.object(release, "latest_public_release", return_value=published),
                  mock.patch.object(release, "public_tag_commit", return_value=SOURCE) as tag_commit,
                  mock.patch.object(release, "release_verifier", return_value=verifier),
                  mock.patch.object(verifier, "download", side_effect=download)):
                release.verify_published(root, SOURCE, evidence)
                tag_commit.assert_called_once_with("v0.1.1")
                published["immutable"] = False
                with self.assertRaisesRegex(ValueError, "must be stable, immutable"):
                    release.verify_published(root, SOURCE, evidence)
                published["immutable"] = True
                tag_commit.return_value = "a" * 40
                with self.assertRaisesRegex(ValueError, "points to a different commit"):
                    release.verify_published(root, SOURCE, evidence)
                tag_commit.return_value = SOURCE
                public_assets[archive.name] = b"!" + public_assets[archive.name][1:]
                with self.assertRaisesRegex(ValueError, "differs from the accepted archive"):
                    release.verify_published(root, SOURCE, evidence)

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
