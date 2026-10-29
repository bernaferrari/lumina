"""Capture Lumina's store screens on a dedicated emulator, connected to a real Omarchy computer.

Needs adb, Python 3 and SSH access to the Omarchy computer (the one running the Lumina host).
Install the capture build first. It is the real app with its own application ID; on first start it
saves two fictional computers beside the real one:

    ./gradlew :app:android:assembleStoreCapture
    adb -s emulator-5574 install -r app/android/build/outputs/apk/storeCapture/android-storeCapture.apk
    python3 store-listing/capture-emulator.py --serial emulator-5574 --host user@omarchy.example --address 100.64.0.7:4435 --fresh --forget

The script copies store-listing/host/ to ~/lumina-shots on the computer and runs arrange.sh there
(a fictional Python project, its tests, a local web page and notes on workspaces 1-3), pairs the
app with `lumina-host-agent share pair` when it isn't paired yet (the link goes straight from SSH
to adb), drives the app by its English labels at phone, 7-inch and 10-inch sizes, and saves
en-US/raw/<profile>/<scene>.png with a .nodes.json sidecar. Afterwards it closes those windows,
removes ~/lumina-shots and resets the emulator. --fresh clears the app first; --forget removes this
emulator's pairings from the computer at the end. --light-theme switches the computer to a light
Omarchy theme for two shots and always switches it back. Dismiss the computer's desktop notifications
before capturing, and look at every image for personal data before keeping it. Use your own AVD and port; never a personal phone.
"""
import argparse
import json
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
parser.add_argument('--serial', required=True, help='Dedicated emulator serial; never a physical phone')
parser.add_argument('--host', required=True, help='SSH destination of the Omarchy computer, e.g. user@omarchy.local')
parser.add_argument('--address', required=True, help='host:port the emulator reaches the Lumina host on')
parser.add_argument('--profile', choices=['phone', 'tablet7', 'tablet10', 'all'], default='all')
parser.add_argument('--only', help='Comma-separated scene names to capture (default: all)')
parser.add_argument('--keep-desktop', action='store_true', help='Leave the fictional desktop open afterwards')
parser.add_argument('--light-theme', default='Flexoki Light',
                    help='Omarchy theme for the "wears your theme" shots; the original comes back afterwards ("" skips them)')
parser.add_argument('--fresh', action='store_true', help="Clear the app's data first (seeds again and pairs again)")
parser.add_argument('--forget', action='store_true', help="Remove this emulator's pairing from the computer afterwards")
args = parser.parse_args()
assert args.serial.startswith('emulator-'), 'Use a dedicated emulator, not a personal device.'

listing = Path(__file__).resolve().parent
sys.path.insert(0, str(listing / 'studio'))
from uitree import write_sidecar  # noqa: E402

raw = listing / 'en-US' / 'raw'
package = 'com.lumina.app.storecapture'
activity = package + '/com.lumina.android.MainActivity'
only = set(args.only.split(',')) if args.only else None


def adb(*parts, timeout=180):
    return subprocess.check_output(['adb', '-s', args.serial, *parts], stderr=subprocess.STDOUT, timeout=timeout)


def shell(*parts):
    return adb('shell', *parts).decode()


def app_files():
    run = subprocess.run(['adb', '-s', args.serial, 'shell', 'run-as', package, 'ls', 'files'], capture_output=True, text=True)
    return run.stdout


def ssh(command, capture=False):
    run = subprocess.run(['ssh', '-o', 'BatchMode=yes', args.host, command], capture_output=True, text=True, timeout=120)
    if run.returncode != 0:
        raise RuntimeError(f'ssh failed: {run.stderr.strip()}')
    return run.stdout if capture else None


def broadcast(*extra):
    adb('shell', 'am', 'broadcast', '-a', 'com.android.systemui.demo', '--es', 'command', *extra)


last_xml = None


def dump():
    global last_xml
    for attempt in range(8):
        try:
            adb('shell', 'rm', '-f', '/sdcard/lumina-capture.xml')
            adb('shell', 'uiautomator', 'dump', '--compressed', '/sdcard/lumina-capture.xml')
            last_xml = shell('cat', '/sdcard/lumina-capture.xml')
            # A busy emulator can raise "isn't responding" over the app; keep waiting for it.
            wait = re.search(r'resource-id="android:id/aerr_wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', last_xml)
            if wait:
                x1, y1, x2, y2 = map(int, wait.groups())
                adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))
                time.sleep(3)
                continue
            if f'package="{package}"' in last_xml:
                return last_xml
        except subprocess.CalledProcessError:
            pass
        time.sleep(2)
    raise AssertionError('The Lumina capture build is not in the foreground')


def nodes():
    for match in re.finditer(r'<node [^>]*>', last_xml):
        node = match.group(0)
        text = re.search(r' text="([^"]*)"', node).group(1)
        desc = re.search(r' content-desc="([^"]*)"', node).group(1)
        bounds = tuple(map(int, re.findall(r'-?\d+', re.search(r'bounds="([^"]*)"', node).group(1))))
        yield text, desc, bounds


def find(label, attempts=6, within=None):
    """A node whose text or description matches `label` (a regular expression), optionally inside a box."""
    pattern = re.compile(label)
    for attempt in range(attempts):
        dump()
        for text, desc, b in nodes():
            if (pattern.fullmatch(text) or pattern.fullmatch(desc)) and (within is None or within(b)):
                return b
        time.sleep(1.5)
    raise AssertionError(f'No "{label}" on screen')


def present(label):
    try:
        find(label, attempts=1)
        return True
    except AssertionError:
        return False


def tap(label, wait=2.5, within=None):
    x1, y1, x2, y2 = find(label, within=within)
    adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))
    time.sleep(wait)


def back(wait=2):
    adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
    time.sleep(wait)


def capture(name):
    if only and name not in only:
        return
    time.sleep(2)
    xml = dump()
    png = adb('exec-out', 'screencap', '-p')
    png = png[png.index(b'\x89PNG\r\n\x1a\n'):]  # some emulators print a display warning first
    w, h = int.from_bytes(png[16:20], 'big'), int.from_bytes(png[20:24], 'big')
    assert (w, h) in ((width, height), (height, width)), (w, h)
    path = raw / profile / f'{name}.png'
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(png)
    write_sidecar(path, xml, w, h)
    print(path.relative_to(listing), flush=True)


def status_bar():
    broadcast('exit')
    for extra in [('enter',), ('clock', '--es', 'hhmm', '0941'),
                  ('battery', '--es', 'level', '100', '--es', 'plugged', 'false'),
                  ('notifications', '--es', 'visible', 'false'),
                  ('network', '--es', 'wifi', 'show', '--es', 'level', '4', '--es', 'fully', 'true',
                   '--es', 'mobile', 'hide', '--es', 'sims', '0', '--es', 'airplane', 'hide')]:
        broadcast(*extra)


def rotate(landscape):
    adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0')
    adb('shell', 'settings', 'put', 'system', 'user_rotation', '1' if landscape else '0')
    time.sleep(4)


def forget_pairings():
    """Remove every pairing this emulator made on the computer (they carry the emulator's model name)."""
    model = shell('getprop', 'ro.product.model').strip()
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
    if profile == 'tablet10':
        # The window list pinned beside the whole desktop.
        if not present('Close windows'):
            tap('Windows', wait=4, within=lambda b: b[1] < height * .1)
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
    tap('Omarchy menu', wait=4, within=lambda b: b[1] < height * .1)
    capture('05-menu')
    tap('Close menu')
    lumina_keyboard()
    capture('06-keyboard')
    tap('Hide keyboard|Close keyboard')


def light_scenes():
    """The same session after the computer switches to a light Omarchy theme: Lumina follows it."""
    if not args.light_theme or profile == 'tablet7':
        return
    ssh(f'~/lumina-shots/theme.sh set {shlex.quote(args.light_theme)}')
    try:
        time.sleep(12)  # the host repaints, and the next companion snapshot carries the theme
        if profile == 'phone':
            tap(r'.*, open windows', wait=4)
            tap('Open Trailhead — Cedar Ridge.*', wait=6)
            lumina_keyboard()
            capture('10-light')
            tap('Hide keyboard|Close keyboard')
        else:
            workspace(2)
            if not present('Close windows'):
                tap('Windows', wait=4, within=lambda b: b[1] < height * .1)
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


profiles = {name: (p['captureWidth'], p['captureHeight'], p['captureDensity'])
            for name, p in json.loads((listing / 'profiles.json').read_text()).items() if 'captureWidth' in p}
original = shell('wm', 'size') + shell('wm', 'density')
assert 'Override' not in original, 'Reset wm size/density first (an interrupted run leaves overrides).'
heads_up = shell('settings', 'get', 'global', 'heads_up_notifications_enabled').strip()
rotation = {key: shell('settings', 'get', 'system', key).strip() for key in ('accelerometer_rotation', 'user_rotation')}
scales = {key: shell('settings', 'get', 'global', key).strip()
          for key in ('animator_duration_scale', 'transition_animation_scale', 'window_animation_scale')}

# The fictional desktop on the real computer.
ssh('if [ -x ~/lumina-shots/cleanup.sh ]; then ~/lumina-shots/cleanup.sh; fi; rm -rf ~/lumina-shots && mkdir -p ~/lumina-shots')
subprocess.check_call(['scp', '-q', '-o', 'BatchMode=yes', '-r', *[str(p) for p in sorted((listing / 'host').iterdir())],
                       f'{args.host}:lumina-shots/'])
ssh('~/lumina-shots/arrange.sh')
if args.fresh:
    adb('shell', 'pm', 'clear', package)
    forget_pairings()

profile = None
width = height = 0
try:
    adb('shell', 'cmd', 'overlay', 'enable-exclusive', '--category', 'com.android.internal.systemui.navbar.gestural')
    adb('shell', 'settings', 'put', 'global', 'sysui_demo_allowed', '1')
    adb('shell', 'settings', 'put', 'global', 'heads_up_notifications_enabled', '0')
    adb('shell', 'cmd', 'uimode', 'night', 'no')
    for key in scales:
        adb('shell', 'settings', 'put', 'global', key, '0')
    for profile, (width, height, density) in profiles.items():
        if args.profile not in ('all', profile):
            continue
        rotate(False)
        adb('shell', 'wm', 'size', f'{width}x{height}')
        adb('shell', 'wm', 'density', str(density))
        time.sleep(3)
        status_bar()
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
    adb('shell', 'am', 'force-stop', package)
    adb('shell', 'wm', 'size', 'reset')
    adb('shell', 'wm', 'density', 'reset')
    broadcast('exit')
    adb('shell', 'settings', 'put', 'global', 'heads_up_notifications_enabled', heads_up if heads_up in ('0', '1') else '1')
    for key, value in rotation.items():
        adb('shell', 'settings', 'put', 'system', key, value if value not in ('', 'null') else ('1' if key == 'accelerometer_rotation' else '0'))
    for key, value in scales.items():
        adb('shell', 'settings', 'put', 'global', key, value if value not in ('', 'null') else '1')
    ssh('if [ -x ~/lumina-shots/theme.sh ]; then ~/lumina-shots/theme.sh restore; fi')
    if not args.keep_desktop:
        ssh('~/lumina-shots/cleanup.sh')
    if args.forget:
        forget_pairings()
