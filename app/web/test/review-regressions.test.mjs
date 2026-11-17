import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { hostKeyCode, shouldCaptureKey } from '../src/keyboard.js';
const source = fs.readFileSync(new URL('../src/app.js', import.meta.url), 'utf8');
test('pending clipboard paste keeps its initiating connection', async () => {
  let resolve, current = true;
  const sent = [];
  const context = vm.createContext({ state: { connected: true, watchOnly: false },
    sessionControl: { captureTransport: () => ({ sendInput: text => { if (current) sent.push(text); } }) },
    navigator: { clipboard: { readText: () => new Promise(done => { resolve = done; }) } },
    pasteText: text => text, setStatus() {}, sendInput: () => assert.fail('unowned send'),
  });
  vm.runInContext(source.slice(source.indexOf('function pasteLocalClipboard()'), source.indexOf('function handleGlobalKeydown')), context);
  context.pasteLocalClipboard();
  current = false;
  resolve('fixture clipboard');
  await Promise.resolve();
  assert.deepEqual(sent, []);
});
test('locally consumed shortcut is not forwarded by canvas', () => {
  const context = vm.createContext({ state: { connected: true, watchOnly: false }, hostKeyCode, shouldCaptureKey,
    held: { pressKey: () => assert.fail('forwarded consumed key') },
  });
  const start = source.indexOf('  const forwardKey = (event) => {');
  vm.runInContext(source.slice(start, source.indexOf('  els.canvas.addEventListener("keydown", forwardKey)', start)) + '\nglobalThis.forward = forwardKey;', context);
  context.forward({ defaultPrevented: true, code: 'F11', key: 'F11', type: 'keydown' });
});
test('VNC gateway authenticates before requesting its target', () => {
  const messages = [];
  const context = vm.createContext({ WebSocket: class { static CONNECTING = 0; constructor() { context.socket = this; } send(value) { messages.push(JSON.parse(value)); } } });
  const vnc = fs.readFileSync(new URL('../src/vnc.js', import.meta.url), 'utf8');
  vm.runInContext(vnc.slice(vnc.indexOf('class GatewaySocket'), vnc.indexOf('els.connectForm.addEventListener')) + '\nglobalThis.GatewaySocket = GatewaySocket;', context);
  const socket = new context.GatewaySocket('wss://fixture.invalid', 'host', 5900, 'fixture-token');
  const vendor = fs.readFileSync(new URL('../src/vendor/novnc-rfb-bundle.js', import.meta.url), 'utf8');
  const required = JSON.parse(vendor.match(/Hs=(\["send","close",[^\]]+\])/)[1]);
  const properties = [...Object.getOwnPropertyNames(socket), ...Object.getOwnPropertyNames(Object.getPrototypeOf(socket))];
  assert.deepEqual(required.filter(name => !properties.includes(name)), []);
  socket.open();
  socket.binaryType = 'blob';
  assert.equal(context.socket.binaryType, 'blob');
  socket.binaryType = 'arraybuffer';
  context.socket.protocol = 'binary';
  assert.equal(socket.protocol, 'binary');
  context.socket.onopen();
  assert.deepEqual(messages, [{ type: 'authenticate', token: 'fixture-token' }, { host: 'host', port: 5900 }]);
});
