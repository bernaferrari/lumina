#!/usr/bin/env python3
"""Execute the relay demo with private fake processes; no live/network/build claim."""
import base64
import json
import os
from pathlib import Path
import shutil
import signal
import stat
import subprocess
import tempfile
import time
import unittest


SCRIPTS = Path(__file__).resolve().parent
ROUTE_PASSWORD = "SPEC_ROUTE_PASSWORD_ONLY"
OWNER_TOKEN = "SPEC_OWNER_TOKEN_ONLY"
ENDPOINT_KEY = "e" * 64
STUB = r'''#!/usr/bin/env python3
import base64, json, os, pathlib, sys, time
name=pathlib.Path(sys.argv[0]).name
args=sys.argv[1:]
def log(**extra):
 with open(os.environ['DEMO_SPEC_LOG'],'a') as output: output.write(json.dumps(dict(program=name,arguments=args,pid=os.getpid(),**extra))+'\n')
log()
if name=='git': print('fixture-source-head')
elif name=='uname': print(os.environ.get('DEMO_SPEC_PLATFORM','Darwin'))
elif name=='sleep':
 time.sleep(30 if args==['25'] else 0.01)
elif name=='cargo': pass
elif name=='curl':
 target=next(x for x in args if x.startswith('http'))
 request=None
 if '--data-binary' in args:
  file=pathlib.Path(args[args.index('--data-binary')+1][1:]); request=json.loads(file.read_text())
  assert file.stat().st_mode & 0o077 == 0
 if target.endswith('/health'):
  if os.environ.get('DEMO_SPEC_RELAY_EXIT'): time.sleep(0.1)
  response={'ok':True}
 elif target.endswith('/register'):
  response={'deviceId':'123456789','token':'SPEC_OWNER_TOKEN_ONLY','password':'' if request and request.get('deviceId') else 'SPEC_ROUTE_PASSWORD_ONLY'}
  if os.environ.get('DEMO_SPEC_CHANGED_ROUTE'): response['deviceId']='987654321'
  if os.environ.get('DEMO_SPEC_BAD_RESPONSE'): response=['SPEC_ROUTE_PASSWORD_ONLY']
 else:
  if os.environ.get('DEMO_SPEC_BLOCK_HEARTBEAT')=='curl': time.sleep(30)
  response={}
 if '--output' in args: pathlib.Path(args[args.index('--output')+1]).write_text(json.dumps(response))
 else: print(json.dumps(response))
elif name.startswith('lumina-relay'):
 assert pathlib.Path(os.environ['RELAY_DB_FILE']).parent == pathlib.Path(os.environ['LUMINA_DEMO_DIR'])
 assert os.environ.get('RELAY_STATE_KEY') is None
 assert os.environ['RELAY_BIND_IP'] == '127.0.0.1'
 if os.environ.get('DEMO_SPEC_RELAY_EXIT'): sys.exit(1)
 time.sleep(30)
elif name.startswith('lumina-cpu-launch'):
 os.execv(args[0],args)
elif name.startswith('lumina-host-agent'):
 def value(flag): return args[args.index(flag)+1]
 if '--check-pairing' in args:
  profile=json.loads(base64.urlsafe_b64decode(pathlib.Path(value('--check-pairing')).read_text().strip().split('data=')[1]+'==='))
  trust=json.loads(pathlib.Path(value('--trust-store')).read_text()); device=trust['devices'][profile['deviceId']]
  assert device['credential']==profile['credential'] and device['status']=='active'
 elif '--export-pairing' in args:
  identity=pathlib.Path(value('--identity-dir')); identity.mkdir()
  certificate=pathlib.Path(os.environ['DEMO_SPEC_CERT']).read_bytes()
  (identity/'host-cert.der').write_bytes(certificate)
  (identity/'host-key.der').write_bytes(b'fixture-private-key')
  profile={'version':1,'name':'Fixture demo','address':value('--advertise-address'),'certificate':base64.b64encode(certificate).decode(),
   'credential':'e'*64,'deviceId':value('--pairing-device-id'),'deviceName':value('--pairing-device-name'),
   'permissions':['view','input','clipboard','file_transfer'],'relayDeviceId':value('--relay-device-id'),
   'relayUrl':value('--relay'),'relayRoutingPassword':pathlib.Path(value('--relay-routing-password-file')).read_text().strip()}
  device={'device_id':'demo-viewer','display_name':'Demo viewer','credential':profile['credential'],'scopes':profile['permissions'],
   'credential_version':1,'status':'active','created_at_ms':1,'updated_at_ms':1,'revoked_at_ms':None}
  pathlib.Path(value('--trust-store')).write_text(json.dumps({'schema':1,'revision':1,'host_certificate_b64':profile['certificate'],
   'devices':{'demo-viewer':device,'unrelated':dict(device,device_id='unrelated',display_name='Retained viewer')}}))
  pathlib.Path(value('--export-pairing')).write_text('lumina://host?data='+base64.urlsafe_b64encode(json.dumps(profile).encode()).decode().rstrip('=')+'\n')
  print(profile['credential']) # Production command output is kept in its private log.
 else:
  print('SPEC_OWNER_TOKEN_ONLY')
  if os.environ.get('DEMO_SPEC_HOST_EXIT'): sys.exit(1)
  if '--sharing-state' in args:
   state={'pid':os.getpid(),'port':int(value('--bind').rsplit(':',1)[1]),'serviceRunning':True,'controlReady':True,
    'videoState':os.environ.get('DEMO_SPEC_VIDEO_STATE','initializing')}
   if os.environ.get('DEMO_SPEC_STALE_HOST_STATE'): state['pid']=os.getpid()+100000
   # Mirror the real host's atomic publication so the readiness probe
   # cannot observe a just-created, still empty JSON file.
   destination=pathlib.Path(value('--sharing-state'))
   pending=destination.with_suffix('.tmp')
   pending.write_text(json.dumps(state))
   pending.replace(destination)
  # Keep the listener alive until the test observes the actual script's ready
  # output. Short fake lifetimes race Python startup under concurrent builds.
  deadline=time.monotonic()+30
  while not pathlib.Path(os.environ['DEMO_SPEC_HOST_STOP']).exists() and time.monotonic()<deadline: time.sleep(0.01)
'''


class RelayDemoTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory(prefix="lumina-relay-demo-spec-")
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.state = self.root / "private-state"
        scripts = self.root / "scripts"
        scripts.mkdir()
        for name in ("demo-relay.sh", "demo-relay-state.py", "native-build-env.sh", "native-build-jobs.sh", "native-source-identity.py"):
            shutil.copy2(SCRIPTS / name, scripts / name)
        (self.root / "gradle.properties").write_text("lumina.version=0.1.0\nlumina.nativeAbi=fixture\n")
        binaries = self.root / "rust/target/release"
        binaries.mkdir(parents=True)
        stage = self.root / "build/native-cpu"
        stage.mkdir(parents=True)
        for directory, names in ((binaries, ("lumina-host-agent", "lumina-relay")), (stage, ("lumina-host-agent", "lumina-cpu-launch"))):
            for name in names:
                file = directory / name
                file.write_text(STUB)
                file.chmod(0o700)
        # Only the delegated CPU build command is stubbed; the demo's Linux
        # command selection and actual launcher execution remain exercised.
        build = scripts / "build-native-cpu-host.sh"
        build.write_text('#!/bin/bash\nprintf "cpu-build-called\\n" > "$LUMINA_DEMO_DIR/cpu-build-spec"\n')
        build.chmod(0o700)
        commands = self.root / "commands"
        commands.mkdir()
        for name in ("git", "uname", "cargo", "curl", "sleep"):
            file = commands / name
            file.write_text(STUB)
            file.chmod(0o700)
        # Public certificate fixture, generated independently of any real host.
        certificate = self.root / "fixture-cert.der"
        key = self.root / "fixture-key.pem"
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", str(key)], check=True, capture_output=True)
        subprocess.run(["openssl", "req", "-new", "-x509", "-key", str(key), "-subj", "/CN=demo-fixture", "-days", "1", "-outform", "DER", "-out", str(certificate)], check=True, capture_output=True)
        self.log = self.root / "commands.jsonl"
        self.environment = dict(os.environ, PATH=f"{commands}:{os.environ['PATH']}", LUMINA_DEMO_DIR=str(self.state),
                                DEMO_SPEC_LOG=str(self.log), DEMO_SPEC_CERT=str(certificate), RELAY_STATE_KEY="unrelated-inherited-key")
        for option in ("HOST_BIND", "RELAY_URL", "RELAY_PORT", "RELAY_BIND_IP", "LUMINA_BUILD_JOBS", "LUMINA_CPU_STAGE"):
            self.environment.pop(option, None)

    def run_demo(self, **options):
        run = self.root / f"run-{time.monotonic_ns()}"
        run.mkdir(mode=0o700)
        with (run / "stdout").open("wb") as output, (run / "stderr").open("wb") as error:
            process = subprocess.Popen(["bash", str(self.root / "scripts/demo-relay.sh")], cwd=self.root,
                                       env=dict(self.environment, DEMO_SPEC_HOST_STOP=str(run / "retire-host"), **options),
                                       stdout=output, stderr=error, start_new_session=True)
            deadline = time.monotonic() + 15
            while process.poll() is None and time.monotonic() < deadline:
                if b"Relay demo ready." in (run / "stdout").read_bytes():
                    (run / "retire-host").touch(mode=0o600)
                time.sleep(0.01)
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                self.fail("The isolated demo did not start or retire within its bounded fixture deadline")
        stdout, stderr = (run / "stdout").read_bytes(), (run / "stderr").read_bytes()
        for secret in (ROUTE_PASSWORD, OWNER_TOKEN, ENDPOINT_KEY):
            self.assertNotIn(secret.encode(), stdout + stderr)
        return process.returncode, stdout.decode(), stderr.decode()

    def calls(self, name=None):
        rows = [json.loads(line) for line in self.log.read_text().splitlines()] if self.log.exists() else []
        return [row for row in rows if (name is None or row["program"] == name)
                and "--check-pairing" not in row["arguments"]]

    def test_fresh_private_independent_pairing_and_locked_two_job_builds(self):
        code, output, error = self.run_demo()
        self.assertEqual(code, 0, error)
        self.assertIn("Browser: http://127.0.0.1:8080/", output)
        self.assertNotIn("?", output)
        builds = self.calls("cargo")
        self.assertEqual(len(builds), 2)
        for build in builds:
            self.assertIn("--locked", build["arguments"])
            self.assertEqual(build["arguments"][build["arguments"].index("-j") + 1], "2")
        hosts = self.calls("lumina-host-agent")
        self.assertEqual(len(hosts), 2)
        self.assertIn("--pairing-device-id", hosts[0]["arguments"])
        self.assertIn("--require-pairing", hosts[1]["arguments"])
        for row in self.calls():
            arguments = " ".join(row["arguments"])
            for secret in (ROUTE_PASSWORD, OWNER_TOKEN, ENDPOINT_KEY):
                self.assertNotIn(secret, arguments)
            self.assertNotIn("--relay-device-token ", arguments)
            self.assertNotIn("--device-password", arguments)
        self.assertEqual(stat.S_IMODE(self.state.stat().st_mode), 0o700)
        for file in self.state.rglob("*"):
            self.assertEqual(stat.S_IMODE(file.stat().st_mode), 0o700 if file.is_dir() else 0o600)
        profile = (self.state / "pairing.lumina").read_text().strip()
        # Exercise the current production web pairing parser, not a duplicate.
        module = (SCRIPTS.parent / "app/web/src/pairing.js").as_uri()
        script = f"import fs from 'node:fs'; import {{parseEndpointPairing}} from {json.dumps(module)}; const p=parseEndpointPairing(fs.readFileSync(process.argv[1],'utf8').trim()); if(p.deviceId!=='123456789'||p.credential===p.routingPassword)process.exit(1);"
        subprocess.run(["node", "--input-type=module", "-e", script, str(self.state / "pairing.lumina")], check=True, capture_output=True)
        self.assertTrue(profile.startswith("lumina://host?data="))
        for relay in self.calls("lumina-relay"):
            with self.assertRaises(ProcessLookupError):
                os.kill(relay["pid"], 0)

    def test_second_run_preserves_identity_trust_and_grant(self):
        self.assertEqual(self.run_demo()[0], 0)
        protected = ("identity/host-cert.der", "identity/host-key.der", "device-trust.json", "pairing.lumina", "relay-token", "relay-routing-password")
        original = {name: (self.state / name).read_bytes() for name in protected}
        unrelated = self.state / "my-notes.txt"
        unrelated.write_text("retain me")
        unrelated.chmod(0o600)
        self.assertEqual(self.run_demo()[0], 0)
        self.assertEqual(original, {name: (self.state / name).read_bytes() for name in protected})
        self.assertEqual(unrelated.read_text(), "retain me")
        exports = [row for row in self.calls("lumina-host-agent") if "--export-pairing" in row["arguments"]]
        self.assertEqual(len(exports), 1)
        request = json.loads((self.state / "registration-request.json").read_text())
        self.assertEqual(request["token"], OWNER_TOKEN)

    def test_revoked_rotated_or_reduced_grant_is_not_reported_ready(self):
        self.assertEqual(self.run_demo()[0], 0)
        trust = self.state / "device-trust.json"
        original = json.loads(trust.read_text())
        for change in ({"status": "revoked", "revoked_at_ms": 2}, {"credential": "r" * 64}, {"scopes": ["view"]}):
            with self.subTest(change=next(iter(change))):
                document = json.loads(json.dumps(original))
                document["devices"]["demo-viewer"].update(change)
                trust.write_text(json.dumps(document))
                retained = trust.read_bytes()
                code, output, _ = self.run_demo()
                self.assertNotEqual(code, 0)
                self.assertNotIn("Relay demo ready", output)
                self.assertEqual(trust.read_bytes(), retained)
                self.assertEqual(len(self.calls("cargo")), 2)
                self.assertEqual(len(self.calls("lumina-host-agent")), 2)

    def test_heartbeat_retires_its_current_curl_and_sleep(self):
        for operation in ("curl", "sleep"):
            with self.subTest(operation=operation):
                code, _, error = self.run_demo(DEMO_SPEC_BLOCK_HEARTBEAT=operation)
                self.assertEqual(code, 0, error)
                owned = [row for row in self.calls() if
                         (row["program"] == "curl" and "/v1/devices/heartbeat" in " ".join(row["arguments"])) or
                         (row["program"] == "sleep" and row["arguments"] == ["25"])]
                self.assertTrue(owned)
                for child in owned:
                    with self.assertRaises(ProcessLookupError):
                        os.kill(child["pid"], 0)

    def test_ready_requires_the_current_host_and_a_working_video_service(self):
        for options in ({"DEMO_SPEC_HOST_EXIT": "1"}, {"DEMO_SPEC_VIDEO_STATE": "failed"}, {"DEMO_SPEC_STALE_HOST_STATE": "1"}):
            with self.subTest(condition=next(iter(options))):
                code, output, _ = self.run_demo(**options)
                self.assertNotEqual(code, 0)
                self.assertNotIn("Relay demo ready", output)
        code, output, error = self.run_demo()
        self.assertEqual(code, 0, error)
        self.assertIn("Relay demo ready", output)
        self.assertIn("Video starts when a viewer connects", output)

    def test_changed_registration_retains_credentials_and_does_not_start_host(self):
        self.assertEqual(self.run_demo()[0], 0)
        original = (self.state / "relay-token").read_bytes()
        self.assertNotEqual(self.run_demo(DEMO_SPEC_CHANGED_ROUTE="1")[0], 0)
        self.assertEqual((self.state / "relay-token").read_bytes(), original)
        self.assertEqual(len(self.calls("lumina-host-agent")), 2)

    def test_malformed_registration_is_safe_and_never_starts_host(self):
        code, _, error = self.run_demo(DEMO_SPEC_BAD_RESPONSE="1")
        self.assertNotEqual(code, 0)
        self.assertNotIn("Traceback", error)
        self.assertEqual(self.calls("lumina-host-agent"), [])
        self.assertFalse((self.state / "identity").exists())

    def test_public_or_symlink_state_is_rejected_without_overwrite(self):
        self.state.mkdir(mode=0o755)
        # The test runner may itself have a private umask; make the deliberate
        # public-file failure independent of that inherited process setting.
        self.state.chmod(0o755)
        self.assertNotEqual(self.run_demo()[0], 0)
        self.assertEqual(stat.S_IMODE(self.state.stat().st_mode), 0o755)
        self.assertEqual(self.calls("cargo"), [])
        self.state.chmod(0o700)
        outside = self.root / "outside"
        outside.write_text("retain outside")
        (self.state / "relay-token").symlink_to(outside)
        self.assertNotEqual(self.run_demo()[0], 0)
        self.assertEqual(outside.read_text(), "retain outside")

    def test_incomplete_retained_identity_is_not_regenerated(self):
        identity = self.state / "identity"
        identity.mkdir(parents=True, mode=0o700)
        self.state.chmod(0o700)
        retained = identity / "host-cert.der"
        retained.write_bytes(b"incomplete retained identity")
        retained.chmod(0o600)
        self.assertNotEqual(self.run_demo()[0], 0)
        self.assertEqual(retained.read_bytes(), b"incomplete retained identity")
        self.assertEqual(self.calls("cargo"), [])

    def test_bad_url_and_invalid_job_limit_fail_before_build(self):
        self.assertNotEqual(self.run_demo(RELAY_URL="http://127.0.0.1:8080/?password=SPEC_ROUTE_PASSWORD_ONLY")[0], 0)
        self.assertNotEqual(self.run_demo(LUMINA_BUILD_JOBS="0")[0], 0)
        self.assertEqual(self.calls("cargo"), [])

    def test_linux_uses_existing_cpu_launcher_and_same_private_auth(self):
        self.assertEqual(self.run_demo(DEMO_SPEC_PLATFORM="Linux")[0], 0)
        self.assertTrue((self.state / "cpu-build-spec").exists())
        self.assertEqual(len(self.calls("cargo")), 1)
        hosts = self.calls("lumina-host-agent")
        self.assertEqual(len(self.calls("lumina-cpu-launch")), 2)
        self.assertTrue(all("--codec" in row["arguments"] and "h264" in row["arguments"] and "cpu" in row["arguments"] for row in hosts))

    def test_failed_owned_relay_cannot_register_against_another_health_endpoint(self):
        code, _, _ = self.run_demo(DEMO_SPEC_RELAY_EXIT="1")
        self.assertNotEqual(code, 0)
        self.assertFalse(any("/v1/devices/register" in " ".join(row["arguments"]) for row in self.calls("curl")))
        self.assertEqual(self.calls("lumina-host-agent"), [])

    def test_concurrent_run_cannot_mutate_active_private_state(self):
        process = subprocess.Popen(["bash", str(self.root / "scripts/demo-relay.sh")], cwd=self.root,
                                   env=dict(self.environment, DEMO_SPEC_HOST_STOP=str(self.root / "held-host")),
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        try:
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                if any("--bind" in row["arguments"] for row in self.calls("lumina-host-agent")):
                    break
                if process.poll() is not None:
                    self.fail("The private fixture demo exited before host startup")
                time.sleep(0.01)
            else:
                self.fail("The private fixture host did not start")
            invitation = (self.state / "pairing.lumina").read_bytes()
            code, _, error = self.run_demo()
            self.assertNotEqual(code, 0)
            self.assertIn("already in use", error)
            self.assertEqual((self.state / "pairing.lumina").read_bytes(), invitation)
            self.assertEqual(len(self.calls("cargo")), 2)
        finally:
            os.killpg(process.pid, signal.SIGTERM)
            process.communicate(timeout=3)


if __name__ == "__main__":
    unittest.main()
