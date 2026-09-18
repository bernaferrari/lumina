#!/usr/bin/env bash
# Read-only LAN/Tailscale and UDP-listener diagnostics for an installed host.
set -euo pipefail

ENDPOINT=""
JSON=0
PROBE=0
for arg in "$@"; do
  case "$arg" in
    --endpoint=*) ENDPOINT="${arg#*=}" ;;
    --json) JSON=1 ;;
    --probe) PROBE=1 ;;
    -h|--help)
      cat <<'EOF'
Usage: scripts/diagnose-omarchy-host.sh --endpoint=HOST:PORT [--json] [--probe]

Read-only checks for the host listener, local route, Tailscale daemon, and
firewall visibility. --probe opts into one bounded UDP reachability attempt.
No firewall rule is changed.
EOF
      exit 0
      ;;
    *) echo "Unknown option: $arg" >&2; exit 2 ;;
  esac
done
[[ -n "$ENDPOINT" ]] || { echo "--endpoint=HOST:PORT is required" >&2; exit 2; }

python3 - "$ENDPOINT" "$JSON" "$PROBE" <<'PY'
import ipaddress
import json
import os
import platform
import shutil
import socket
import subprocess
import sys

endpoint, json_output, probe = sys.argv[1:]
json_output = json_output == "1"
probe = probe == "1"


def result(name, status, summary, remedy=None):
    item = {"name": name, "status": status, "summary": summary}
    if remedy:
        item["remedy"] = remedy
    checks.append(item)


def command(argv, timeout=2):
    if not shutil.which(argv[0]):
        return None, "not-installed"
    try:
        completed = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as error:
        return None, str(error)
    return completed, None


def parse_endpoint(value):
    if value.startswith("["):
        close = value.find("]:")
        if close < 0:
            raise ValueError("IPv6 endpoints must use [address]:port notation")
        host, port_text = value[1:close], value[close + 2 :]
    else:
        if value.count(":") != 1:
            raise ValueError("use HOST:PORT or [IPv6]:PORT notation")
        host, port_text = value.rsplit(":", 1)
    if not host or not port_text.isdigit():
        raise ValueError("host and numeric port are required")
    port = int(port_text)
    if not 1 <= port <= 65535:
        raise ValueError("port must be between 1 and 65535")
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        address = None
    return host, port, address


checks = []
try:
    host, port, address = parse_endpoint(endpoint)
    result("endpoint", "pass", f"parsed {endpoint}")
except ValueError as error:
    result("endpoint", "fail", str(error), "Use --endpoint=HOST:PORT or --endpoint=[IPv6]:PORT.")
    payload = {"schema": "luminaflex.omarchy-diagnostics/v1", "endpoint": endpoint, "checks": checks}
    print(json.dumps(payload, indent=2) if json_output else "FAIL endpoint: " + str(error))
    raise SystemExit(1)

if address is not None and address.version == 6:
    route_command = ["ip", "-6", "route", "get", host]
elif address is not None:
    route_command = ["ip", "-4", "route", "get", host]
else:
    route_command = ["getent", "ahosts", host]
route, route_error = command(route_command)
if route is not None and route.returncode == 0:
    result("route", "pass", "local route lookup succeeded")
elif route_error == "not-installed":
    result("route", "warn", "route lookup tool is unavailable", "Install iproute2/getent or inspect the route manually.")
else:
    result("route", "warn", "local route lookup did not resolve", "Check the LAN route, Tailscale peer, or MagicDNS name.")

listener = None
if platform.system() == "Linux":
    listener, listener_error = command(["ss", "-H", "-lun"])
    if listener is not None and listener.returncode == 0:
        matching = [line for line in listener.stdout.splitlines() if f":{port} " in line or f":{port}\n" in line]
        if matching:
            result("udp_listener", "pass", f"a local UDP listener is visible on port {port}")
        else:
            result("udp_listener", "warn", f"no local UDP listener was found on port {port}", "Start lumina-host-agent and verify --bind/--port settings.")
    elif listener_error == "not-installed":
        result("udp_listener", "warn", "ss is unavailable", "Install iproute2 or inspect the service with systemctl --user status.")
    else:
        result("udp_listener", "warn", "could not inspect local UDP listeners", "Run ss -lun manually in the host session.")
elif platform.system() == "Darwin":
    listener, listener_error = command(["lsof", "-nP", f"-iUDP:{port}"])
    if listener is not None and listener.returncode == 0:
        result("udp_listener", "pass", f"a local UDP socket is visible on port {port}")
    else:
        result("udp_listener", "warn", f"no local UDP socket was confirmed on port {port}", "Start lumina-host-agent and inspect the bind address.")
else:
    result("udp_listener", "warn", "local listener inspection is unsupported on this platform")

tailscale, tailscale_error = command(["tailscale", "status", "--json"])
if tailscale is None and tailscale_error == "not-installed":
    result("tailscale", "info", "Tailscale is not installed; LAN diagnostics remain available")
elif tailscale is not None and tailscale.returncode == 0:
    try:
        state = json.loads(tailscale.stdout).get("BackendState", "unknown")
    except json.JSONDecodeError:
        state = "unparseable"
    if state == "Running":
        result("tailscale", "pass", "Tailscale daemon reports Running")
    else:
        result("tailscale", "warn", f"Tailscale daemon state is {state}", "Log in/start Tailscale and confirm the peer is allowed by tailnet policy.")
else:
    result("tailscale", "warn", "Tailscale status could not be read", "Check tailscaled and tailnet ACLs; the installer does not modify them.")

firewall_tools = []
for candidate in (("ufw", "status"), ("firewall-cmd", "--state"), ("nft", "list", "ruleset")):
    if shutil.which(candidate[0]):
        firewall_tools.append(candidate)
if firewall_tools:
    observed = []
    for candidate in firewall_tools:
        completed, error = command(list(candidate))
        if completed is not None:
            observed.append(candidate[0] + ("=ok" if completed.returncode == 0 else "=blocked-or-permission-denied"))
    result("firewall", "info", "available firewall tools: " + ", ".join(observed), "Allow the configured UDP listener port for the selected LAN/Tailscale interface; do not open unrelated ports.")
else:
    result("firewall", "warn", "no supported firewall inspection command was found", "Inspect the host firewall and allow the configured UDP port on the intended interface.")

if probe:
    try:
        sock = socket.socket(socket.AF_INET6 if address is not None and address.version == 6 else socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(2)
        sock.sendto(b"lumina-udp-diagnostic", (host, port))
        sock.close()
        result("udp_probe", "info", "a UDP datagram was sent; UDP has no delivery acknowledgement", "Confirm the host service logs or a companion reconnect before treating this as reachable.")
    except OSError as error:
        result("udp_probe", "warn", f"UDP probe could not send: {error}", "Check address family, route, firewall, and service bind settings.")
else:
    result("udp_probe", "info", "not run (read-only local checks only)", "Add --probe for one bounded UDP send; it does not change firewall rules.")

payload = {
    "schema": "luminaflex.omarchy-diagnostics/v1",
    "endpoint": endpoint,
    "host": host,
    "port": port,
    "checks": checks,
    "network_probe": probe,
}
if json_output:
    print(json.dumps(payload, indent=2, sort_keys=True))
else:
    print(f"LuminaFlex host diagnostics for {endpoint}")
    for check in checks:
        line = f"{check['status'].upper():5} {check['name']}: {check['summary']}"
        print(line)
        if check.get("remedy"):
            print(f"      remedy: {check['remedy']}")
PY
