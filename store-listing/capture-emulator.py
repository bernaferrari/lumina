"""Capture Lumina's store screens on a dedicated emulator, connected to a real Omarchy computer.

Needs adb, Python 3 and SSH access to the Omarchy computer (the one running the Lumina host).
Install the capture build first. It is the real app with its own application ID; on first start it
saves two fictional computers beside the real one:

    LUMINA_HOST=user@omarchy.example LUMINA_ADDRESS=100.64.0.7:4435 node store-listing/studio/recapture.cjs

builds and installs it, runs this tour for every device size and exports. Run alone:

    python3 store-listing/capture-emulator.py --host user@omarchy.example --address 100.64.0.7:4435 --fresh --forget

The script copies store-listing/host/ to ~/lumina-shots on the computer and runs arrange.sh there
(a fictional Python project, its tests, a local web page and notes on workspaces 1-3), pairs the
app with `lumina-host-agent share pair` when it isn't paired yet (the link goes straight from SSH
to adb), drives the app by its English labels at phone, 7-inch and 10-inch sizes, and saves
en-US/raw/<profile>/<scene>.png with a .nodes.json sidecar. Afterwards it closes those windows,
removes ~/lumina-shots and resets the emulator. --fresh clears the app first; --forget removes this
emulator's pairings from the computer at the end. --light-theme switches the computer to a light
Omarchy theme for two shots and always switches it back. Dismiss the computer's desktop notifications
before capturing, and look at every image for personal data before keeping it. The emulator plumbing is the studio's capture.py; never a personal phone.
"""
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path

listing = Path(__file__).resolve().parent
sys.path.insert(0, str(listing / 'studio'))
from capture import Device, parser  # noqa: E402

parser = parser(__doc__)
parser.add_argument('--host', required=True, help='SSH destination of the Omarchy computer, e.g. user@omarchy.local')
parser.add_argument('--address', required=True, help='host:port the emulator reaches the Lumina host on')
parser.add_argument('--keep-desktop', action='store_true', help='Leave the fictional desktop open afterwards')
parser.add_argument('--light-theme', default='Flexoki Light',
                    help='Omarchy theme for the "wears your theme" shots; the original comes back afterwards ("" skips them)')
parser.add_argument('--fresh', action='store_true', help="Clear the app's data first (seeds again and pairs again)")
parser.add_argument('--forget', action='store_true', help="Remove this emulator's pairing from the computer afterwards")
args = parser.parse_args()
package = 'com.lumina.app.storecapture'
# The app reaches the real computer, so the network stays on; English only, so taps go by label.
d = Device(args, package, 'com.lumina.android.MainActivity', tap_map=None, offline=False, animations=False, locale=False)
activity = d.component()


def ssh(command, capture=False):
    run = subprocess.run(['ssh', '-o', 'BatchMode=yes', args.host, command], capture_output=True, text=True, timeout=120)
    if run.returncode != 0:
        raise RuntimeError(f'ssh failed: {run.stderr.strip()}')
    return run.stdout if capture else None


def find(label, attempts=6, within=None):
    """The bounds of a node whose text or description matches `label`, optionally inside a box."""
    return d.find(label, within=within, attempts=attempts, pause=1.5)['b']


def present(label):
    return d.present(label)


def tap(label, wait=2.5, within=None):
    d.tap(label, wait, within=within, attempts=6, pause=1.5)


def back(wait=2):
    d.back(wait)


def capture(name):
    d.shot(name, settle=2, either=True)


def adb(*words, timeout=300):
    return d.adb(*words, timeout=timeout)


def app_files():
    return d.app_files()


def forget_pairings():
    """Remove every pairing this emulator made on the computer (they carry the emulator's model name)."""
    model = d.shell('getprop', 'ro.product.model').strip()
    devices = ssh('lumina-host-agent share devices', capture=True)
    for name, device in re.findall(r'^(.+?)\s+\(.*\)\n\s+id: (\S+)', devices, re.M):
        if name.strip() == model:
            ssh(f'lumina-host-agent share forget {shlex.quote(device)}')


def launch():
    adb('shell', 'am', 'force-stop', package)
    files = app_files()
    adb('shell', 'am', 'start', '-W', '-n', activity, timeout=300)
    if 'storecapture-seeded' not in files:
        # The first start saves the sample computers; start again on the seeded data.
        for _ in range(60):
            time.sleep(2)
            if 'storecapture-seeded' in app_files():
                break
        else:
            raise AssertionError('The capture build did not seed its sample computers')
        adb('shell', 'am', 'force-stop', package)
        adb('shell', 'am', 'start', '-W', '-n', activity, timeout=300)
    find('Computers', attempts=30)


def pair():
    """Pair with the real computer once; the pairing survives app restarts."""
    if present('Omarchy'):
        return
    link = ssh(f'lumina-host-agent share pair --plain --address {shlex.quote(args.address)}', capture=True).strip()
    assert link.startswith('lumina://'), 'The host did not return a pairing link'
    adb('shell', f"am start -a android.intent.action.VIEW -d '{link}' {package}")
    tap('Add and open', wait=15)
    find('Remote desktop video', attempts=40)
    back()
    adb('shell', 'am', 'force-stop', package)
    adb('shell', 'am', 'start', '-W', '-n', activity, timeout=300)


def connect():
    tap('Omarchy', wait=6)
    for _ in range(4):
        find('Remote desktop video|Reconnect', attempts=40)
        time.sleep(8)  # first frames, and the zoom settling
        if not present('Reconnect'):
            return
        tap('Reconnect', wait=6)  # a slow emulator can miss the first keyframe
    raise AssertionError('No picture from the computer')


def disconnect():
    if present('More'):
        tap('More')
        tap('Disconnect', wait=4)


def workspace(n):
    """Switch the computer's workspace from the app (the phone's header tile opens a picker)."""
    if present(f'Workspace {n}'):
        tap(f'Workspace {n}', wait=5)
    else:
        tap(r'.*, open windows', wait=4)
        tap(f'Workspace {n},.*', wait=5)
        if present('Close windows'):
            tap('Close windows', wait=3)


def lumina_keyboard():
    tap('Keyboard', wait=4)
    if present('Use Lumina’s keyboard'):
        tap('Use Lumina’s keyboard', wait=4)


def phone_scenes():
    tap(r'.*, open windows', wait=4)
    tap('Open forecast.py — trailhead.*', wait=6)
    capture('02-session')
    tap(r'.*, open windows', wait=4)
    capture('03-windows')
    tap('Open Trailhead — Cedar Ridge.*', wait=6)
    capture('04-browser')
    tap('Omarchy menu', wait=4)
    capture('05-menu')
    tap('Close menu')
    lumina_keyboard()
    capture('06-keyboard')
    tap('Hide keyboard|Close keyboard')
    tap(r'.*, open windows', wait=4)
    tap('Open forecast.py — trailhead.*', wait=6)
    lumina_keyboard()
    capture('07-editor-keyboard')
    tap('Hide keyboard|Close keyboard')


def tablet_scenes():
    workspace(2)
    if d.profile == 'tablet10':
        # The window list pinned beside the whole desktop.
        if not present('Close windows'):
            tap('Windows', wait=4, within=lambda b: b[1] < d.height * .1)
        if present('Pin Windows panel to left'):
            tap('Pin Windows panel to left', wait=5)
    elif present('Close windows'):
        tap('Close windows', wait=3)
    capture('02-session')
    if present('Close windows'):
        tap('Close windows', wait=3)
    workspace(1)
    capture('03-desktop')
    workspace(2)
    tap('Omarchy menu', wait=4, within=lambda b: b[1] < d.height * .1)
    capture('05-menu')
    tap('Close menu')
    lumina_keyboard()
    capture('06-keyboard')
    tap('Hide keyboard|Close keyboard')


def light_scenes():
    """The same session after the computer switches to a light Omarchy theme: Lumina follows it."""
    if not args.light_theme or d.profile == 'tablet7':
        return
    ssh(f'~/lumina-shots/theme.sh set {shlex.quote(args.light_theme)}')
    try:
        time.sleep(12)  # the host repaints, and the next companion snapshot carries the theme
        if d.profile == 'phone':
            tap(r'.*, open windows', wait=4)
            tap('Open Trailhead — Cedar Ridge.*', wait=6)
            lumina_keyboard()
            capture('10-light')
            tap('Hide keyboard|Close keyboard')
        else:
            workspace(2)
            if not present('Close windows'):
                tap('Windows', wait=4, within=lambda b: b[1] < d.height * .1)
            capture('09-light')
            if present('Close windows'):
                tap('Close windows', wait=3)
    finally:
        ssh('~/lumina-shots/theme.sh restore')
        time.sleep(8)


def show_fictional_pairing():
    """The Add computer sheet for a fictional computer (no host involved), with its identity shown."""
    fingerprint = 'q3pV0Wm8cXr2T6yLhN4aBdE7fGs9JkZ1uIoP5vR3wYk'
    link = f'lumina://pair?n=Studio%20Desk&a=192.168.1.40:4435&f={fingerprint}&c=capture-studio-desk&d=pixel-studio&p=view,input,clipboard'
    adb('shell', f"am start -a android.intent.action.VIEW -d '{link}' {package}")
    time.sleep(4)
    tap('Verify computer identity', wait=2)


# The fictional desktop on the real computer.
ssh('if [ -x ~/lumina-shots/cleanup.sh ]; then ~/lumina-shots/cleanup.sh; fi; rm -rf ~/lumina-shots && mkdir -p ~/lumina-shots')
subprocess.check_call(['scp', '-q', '-o', 'BatchMode=yes', '-r', *[str(p) for p in sorted((listing / 'host').iterdir())],
                      f'{args.host}:lumina-shots/'])
ssh('~/lumina-shots/arrange.sh')
try:
    with d:
        if args.fresh:
            adb('shell', 'pm', 'clear', package)
            forget_pairings()
        d.night(False)
        for profile in d.profiles():
            d.rotate(False)
            launch()
            pair()
            connect()
            if profile == 'phone':
                phone_scenes()
            else:
                tablet_scenes()
            light_scenes()
            disconnect()
            find('Computers', attempts=20)
            capture('01-home')  # after a session, so Home knows when the computer last connected
            show_fictional_pairing()
            capture('08-pair')
            back()
            if profile == 'phone':
                # The Omarchy themes Lumina can wear, for the README banner.
                tap('Settings')
                tap('Appearance')
                capture('09-themes')
                back()
                back()
finally:
    ssh('if [ -x ~/lumina-shots/theme.sh ]; then ~/lumina-shots/theme.sh restore; fi')
    if not args.keep_desktop:
        ssh('~/lumina-shots/cleanup.sh')
    if args.forget:
        forget_pairings()
