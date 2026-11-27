// Lumina's store screens on the capture emulator, connected to a real Omarchy computer. Needs SSH access to the computer
// running the Lumina host. The capture build is the real app with its own application ID; on first start it saves two
// fictional computers beside the real one.
//
//   LUMINA_HOST=user@omarchy.example LUMINA_ADDRESS=100.64.0.7:4435 npx screenshot-studio recapture
//
// builds and installs it, runs this for every device size, and exports. Alone:
//
//   npx screenshot-studio tour --host user@omarchy.example --address 100.64.0.7:4435 --fresh --forget
//
// The tour copies store-listing/host/ to ~/lumina-shots on the computer and runs arrange.sh there (a fictional Python
// project, its tests, a local web page and notes on workspaces 1-3), pairs the app with `lumina-host-agent share pair`
// when it isn't paired yet (the link goes straight from SSH to adb), drives the app by its English labels at phone,
// 7-inch and 10-inch sizes, and saves en-US/raw/<profile>/<scene>.png. Afterwards it closes those windows and removes
// ~/lumina-shots. Options: --fresh clears the app first; --forget removes this emulator's pairings from the computer at
// the end; --light-theme "Flexoki Light" is the Omarchy theme for the two "wears your theme" shots ("" skips them; the
// original theme always comes back); --keep-desktop leaves the fictional desktop open. Dismiss the computer's desktop
// notifications before capturing, and look at every image for personal data before keeping it.
import type {Tour, TourDevice} from 'screenshot-studio';
import {spawnSync} from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const listing = path.dirname(fileURLToPath(import.meta.url));
const app = 'com.lumina.app.storecapture';

const options = (d: TourDevice) => {
  const {host, address, lightTheme = 'Flexoki Light', fresh = false, forget = false, keepDesktop = false} = d.options as {host?: string; address?: string; lightTheme?: string; fresh?: boolean; forget?: boolean; keepDesktop?: boolean};
  if (!host || !address) throw new Error('Lumina captures need the computer: --host user@omarchy.example --address 100.64.0.7:4435 (or LUMINA_HOST and LUMINA_ADDRESS with recapture)');
  return {host, address, lightTheme, fresh, forget, keepDesktop};
};
const quote = (text: unknown) => `'${String(text).replace(/'/g, `'\\''`)}'`;
function ssh(d: TourDevice, command: string) {
  const run = spawnSync('ssh', ['-o', 'BatchMode=yes', options(d).host, command], {encoding: 'utf8', timeout: 120_000});
  if (run.status !== 0) throw new Error(`ssh failed: ${(run.stderr || '').trim()}`);
  return run.stdout;
}

// The app shows the computer's live picture, so screens never fully settle: each action waits its few seconds, and the
// slower steps (pairing, opening a window on the computer) give the picture time to arrive.
const capture = (d: TourDevice, name: string) => d.shot(name, {settle: 2000});

/** Remove every pairing this emulator made on the computer (they carry the emulator's model name). */
function forgetPairings(d: TourDevice) {
  const model = d.shell('getprop', 'ro.product.model').trim();
  for (const [, name, id] of ssh(d, 'lumina-host-agent share devices').matchAll(/^(.+?)\s+\(.*\)\n\s+id: (\S+)/gm))
    if (name.trim() === model) ssh(d, `lumina-host-agent share forget ${quote(id)}`);
}

async function launch(d: TourDevice) {
  const seeded = d.appFiles().includes('storecapture-seeded');
  await d.launch();
  if (!seeded) {
    // The first start saves the sample computers; start again on the seeded data.
    await d.waitUntil(() => d.appFiles().includes('storecapture-seeded'), {timeout: 120_000, message: 'The capture build did not seed its sample computers'});
    await d.launch();
  }
  await d.waitFor('Computers', {timeout: 45_000});
}

/** Pair with the real computer once; the pairing survives app restarts. */
async function pair(d: TourDevice) {
  if (await d.isVisible('Omarchy')) return;
  const link = ssh(d, `lumina-host-agent share pair --plain --address ${quote(options(d).address)}`).trim();
  if (!link.startsWith('lumina://')) throw new Error('The host did not return a pairing link');
  d.shell(`am start -a android.intent.action.VIEW -d '${link}' ${app}`);
  await d.tap('Add and open', {wait: 11_000});
  await d.waitFor('Remote desktop video', {timeout: 60_000});
  await d.back();
  await d.launch();
}

async function connect(d: TourDevice) {
  await d.tap('Omarchy', {wait: 2000});
  for (let i = 0; i < 4; i++) {
    await d.waitFor('Remote desktop video|Reconnect', {timeout: 60_000});
    await d.sleep(8000);  // first frames, and the zoom settling
    if (!(await d.isVisible('Reconnect'))) return;
    await d.tap('Reconnect', {wait: 2000});  // a slow emulator can miss the first keyframe
  }
  throw new Error('No picture from the computer');
}

async function disconnect(d: TourDevice) {
  if (await d.isVisible('More')) { await d.tap('More'); await d.tap('Disconnect'); }
}

/** Switch the computer's workspace from the app (the phone's header tile opens a picker). */
async function workspace(d: TourDevice, n: number) {
  if (await d.isVisible(`Workspace ${n}`)) return d.tap(`Workspace ${n}`);
  await d.tap('.*, open windows');
  await d.tap(`Workspace ${n},.*`);
  await closeWindows(d);
}

async function closeWindows(d: TourDevice) { if (await d.isVisible('Close windows')) await d.tap('Close windows'); }

async function luminaKeyboard(d: TourDevice) {
  await d.tap('Keyboard');
  if (await d.isVisible('Use Lumina’s keyboard')) await d.tap('Use Lumina’s keyboard');
}
const hideKeyboard = (d: TourDevice) => d.tap('Hide keyboard|Close keyboard');

async function phoneScenes(d: TourDevice) {
  await d.tap('.*, open windows');
  await d.tap('Open forecast.py — trailhead.*', {wait: 2000});
  await capture(d, '02-session');
  await d.tap('.*, open windows');
  await capture(d, '03-windows');
  await d.tap('Open Trailhead — Cedar Ridge.*', {wait: 2000});
  await capture(d, '04-browser');
  await d.tap('Omarchy menu');
  await capture(d, '05-menu');
  await d.tap('Close menu');
  await luminaKeyboard(d);
  await capture(d, '06-keyboard');
  await hideKeyboard(d);
  await d.tap('.*, open windows');
  await d.tap('Open forecast.py — trailhead.*', {wait: 2000});
  await luminaKeyboard(d);
  await capture(d, '07-editor-keyboard');
  await hideKeyboard(d);
}

async function tabletScenes(d: TourDevice) {
  await workspace(d, 2);
  if (d.profile === 'tablet10') {
    // The window list pinned beside the whole desktop.
    if (!(await d.isVisible('Close windows'))) await d.tap('Windows', {above: .1});
    if (await d.isVisible('Pin Windows panel to left')) await d.tap('Pin Windows panel to left');
  } else await closeWindows(d);
  await capture(d, '02-session');
  await closeWindows(d);
  await workspace(d, 1);
  await capture(d, '03-desktop');
  await workspace(d, 2);
  await d.tap('Omarchy menu', {above: .1});
  await capture(d, '05-menu');
  await d.tap('Close menu');
  await luminaKeyboard(d);
  await capture(d, '06-keyboard');
  await hideKeyboard(d);
}

/** The same session after the computer switches to a light Omarchy theme: Lumina follows it. */
async function lightScenes(d: TourDevice) {
  const {lightTheme} = options(d);
  if (!lightTheme || d.profile === 'tablet7') return;
  ssh(d, `~/lumina-shots/theme.sh set ${quote(lightTheme)}`);
  try {
    await d.sleep(12_000);  // the host repaints, and the next companion snapshot carries the theme
    if (d.profile === 'phone') {
      await d.tap('.*, open windows');
      await d.tap('Open Trailhead — Cedar Ridge.*', {wait: 2000});
      await luminaKeyboard(d);
      await capture(d, '10-light');
      await hideKeyboard(d);
    } else {
      await workspace(d, 2);
      if (!(await d.isVisible('Close windows'))) await d.tap('Windows', {above: .1});
      await capture(d, '09-light');
      await closeWindows(d);
    }
  } finally {
    ssh(d, '~/lumina-shots/theme.sh restore');
    await d.sleep(8000);
  }
}

/** The Add computer sheet for a fictional computer (no host involved), with its identity shown. */
async function showFictionalPairing(d: TourDevice) {
  const fingerprint = 'q3pV0Wm8cXr2T6yLhN4aBdE7fGs9JkZ1uIoP5vR3wYk';
  const link = `lumina://pair?n=Studio%20Desk&a=192.168.1.40:4435&f=${fingerprint}&c=capture-studio-desk&d=pixel-studio&p=view,input,clipboard`;
  d.shell(`am start -a android.intent.action.VIEW -d '${link}' ${app}`);
  await d.tap('Verify computer identity');
}

export default {
  app,
  activity: 'com.lumina.android.MainActivity',
  offline: false,      // the app reaches the real computer
  appLocale: false,    // English only, so taps go by label
  tapMap: false,
  animations: false,
  async setup(d) {
    const {host, fresh} = options(d);
    // The fictional desktop on the real computer.
    ssh(d, 'if [ -x ~/lumina-shots/cleanup.sh ]; then ~/lumina-shots/cleanup.sh; fi; rm -rf ~/lumina-shots && mkdir -p ~/lumina-shots');
    const files = fs.readdirSync(path.join(listing, 'host')).sort().map(name => path.join(listing, 'host', name));
    const copy = spawnSync('scp', ['-q', '-o', 'BatchMode=yes', '-r', ...files, `${host}:lumina-shots/`], {stdio: 'inherit'});
    if (copy.status !== 0) throw new Error('Copying the fictional desktop to the computer failed');
    ssh(d, '~/lumina-shots/arrange.sh');
    if (fresh) { d.shell('pm', 'clear', app); forgetPairings(d); }
    await d.night(false);
  },
  async run(d) {
    await launch(d);
    await pair(d);
    await connect(d);
    await (d.profile === 'phone' ? phoneScenes(d) : tabletScenes(d));
    await lightScenes(d);
    await disconnect(d);
    await d.waitFor('Computers', {timeout: 30_000});
    await capture(d, '01-home');  // after a session, so Home knows when the computer last connected
    await showFictionalPairing(d);
    await capture(d, '08-pair');
    await d.back();
    if (d.profile === 'phone') {
      // The Omarchy themes Lumina can wear, for the README banner.
      await d.tap('Settings');
      await d.tap('Appearance');
      await capture(d, '09-themes');
      await d.back();
      await d.back();
    }
  },
  teardown(d) {
    const {keepDesktop, forget} = options(d);
    ssh(d, 'if [ -x ~/lumina-shots/theme.sh ]; then ~/lumina-shots/theme.sh restore; fi');
    if (!keepDesktop) ssh(d, '~/lumina-shots/cleanup.sh');
    if (forget) forgetPairings(d);
  },
} satisfies Tour;
