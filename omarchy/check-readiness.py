#!/usr/bin/env python3
"""Turn the host's read-only prerequisite report into an honest install result."""
import json
import subprocess
import sys


def main():
    try:
        result = subprocess.run([sys.argv[1], 'doctor', '--json'], capture_output=True, text=True, timeout=20)
        report = json.loads(result.stdout)
        checks = report['checks']
        if report.get('schema_version') != 1 or not isinstance(checks, list) or not checks:
            raise ValueError('unsupported prerequisite report')
        if any(not isinstance(check, dict) or check.get('status') not in ('present', 'unverified', 'blocked') for check in checks):
            raise ValueError('invalid prerequisite report')
    except (ValueError, KeyError, OSError, subprocess.TimeoutExpired):
        print('Installed. Setup could not be checked. Run lumina-host-agent doctor in your desktop session.')
        return 2
    blocked = [check for check in checks if check['status'] == 'blocked']
    if any(check.get('id') == 'uinput_access' for check in blocked):
        print('Installed. Keyboard and mouse control need permission.')
        print('Run: lumina-omarchy setup-input')
        print('This asks for administrator approval and allows your user to create virtual input devices.')
        print('Then log out and back in, and run: lumina-omarchy check')
    if blocked:
        input_blocked = any(check.get('id') == 'uinput_access' for check in blocked)
        remaining = [check for check in blocked if not (input_blocked and check.get('id') in ('uinput_access', 'input_backend'))]
        if remaining:
            print('Installed. Some desktop prerequisites still need attention:')
            for check in remaining:
                print('  ' + str(check.get('detail', check.get('id', 'Unknown prerequisite'))))
            print('Run: lumina-host-agent doctor (from your logged-in desktop session)')
        return 2
    if result.returncode != 0:
        print('Installed. Setup could not be confirmed. Run lumina-host-agent doctor in your desktop session.')
        return 2
    print('Prerequisite checks passed. Check the screen, keyboard and mouse in your first remote session.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
