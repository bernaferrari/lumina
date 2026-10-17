# Local relay demo

`scripts/demo-relay.sh` runs the Rust relay and an independently paired native
host on macOS or Linux. It needs Cargo, Python 3, curl, and the platform's native
build dependencies. Linux uses the existing CPU host launcher and H.264 encoder;
macOS builds the native hardware capture feature. The build uses the lockfile
and defaults to two Cargo workers through the shared build environment.

```bash
./scripts/demo-relay.sh
```

Open the printed browser address and paste the contents of the printed private
`pairing.lumina` file into its computer field. The current native app can import
the same profile. Review the computer and its permissions before connecting.
The browser address contains no credentials. The invitation is private device
access, so keep its contents out of logs, screenshots, and public links.

The default host address is `127.0.0.1:4433`, and the relay uses
`http://127.0.0.1:8080`. This is a local development demo. It does not configure
public TLS, TURN, external network access, or an installed sharing service.

The demo binds the relay to loopback (`RELAY_BIND_IP=127.0.0.1`). The standalone
relay accepts the same override for an explicit IPv4 or IPv6 bind address and
rejects invalid values before opening its registry or listener. Without TLS
(`RELAY_TLS_CERT` + `RELAY_TLS_KEY`) the relay binds `127.0.0.1` by default and
refuses to start on a non-loopback address, because device passwords and
session tokens would cross the network unencrypted. With TLS it binds `0.0.0.0`
by default. Behind a TLS-terminating reverse proxy, opt into plain HTTP on the
private hop explicitly with `--insecure-http` or `RELAY_INSECURE_HTTP=1` (the
relay logs a warning), and list the proxy in `RELAY_TRUSTED_PROXIES` so rate
limits use the forwarded client address.

## Retained state and shutdown

Private state defaults to `$HOME/.lumina/developer-relay`. Set `LUMINA_DEMO_DIR`
to use a separate directory. The script retains the host identity, relay
registration, and independently enrolled device permission between runs. Relay
routing credentials and endpoint credentials are stored separately in private
files; they are never passed as command arguments or printed by the script.

Only one run may own a state directory at a time. Existing public files,
symlinks, incomplete identities, and invitations whose permission was revoked,
rotated, or reduced are rejected without replacing the retained identity or
trust. Restore the intended private state or choose a new demo directory after
such a failure. The script does not silently create another device permission.

“Ready” confirms that this run's host published its active listener and that
video has not failed. Capture may still be initializing until a viewer connects;
this message does not prove decoded video or network performance. Detailed host
output stays in the private `host.log` file.

Ctrl+C stops the demo's host, relay, and heartbeat, including the heartbeat's
current curl or sleep process. A host startup failure also stops those owned
processes. Retained private state remains available for the next run.

## Scoped regression test

```bash
python3 scripts/test-demo-relay.py
```

The test requires Node.js and OpenSSL in addition to Python and Bash. It runs
the actual demo script in disposable private directories, substitutes external
build/network/host commands, and validates invitations with the production web
pairing parser. It covers credential separation, retained permissions,
readiness, and owned process retirement. It does not exercise a real native
build, capture device, WebRTC session, or physical browser.
