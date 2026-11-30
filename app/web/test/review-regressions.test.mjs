import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { pasteLocalClipboard } from '../src/viewer-shortcuts.js';
import { forwardCanvasKey } from '../src/viewer-input.js';
import { GatewaySocket } from '../src/vnc-gateway.js';

test('pending clipboard paste keeps its initiating connection', async () => {
  let resolve, current = true;
  const sent = [];
  pasteLocalClipboard({
    state: { connected: true, watchOnly: false },
    sessionControl: { captureTransport: () => ({ sendInput: text => { if (current) sent.push(text); return true; } }) },
    clipboard: { readText: () => new Promise(done => { resolve = done; }) },
    setStatus() {},
  });
  current = false;
  resolve('fixture clipboard');
  await Promise.resolve();
  assert.deepEqual(sent, []);
});

test('locally consumed shortcut is not forwarded by canvas', () => {
  forwardCanvasKey(
    { defaultPrevented: true, code: 'F11', key: 'F11', type: 'keydown' },
    {
      state: { connected: true, watchOnly: false },
      held: { pressKey: () => assert.fail('forwarded consumed key'), releaseKey: () => assert.fail('forwarded consumed key') },
    },
  );
});
test('VNC gateway authenticates before requesting its target', (t) => {
  const messages = [];
  let underlying = null;
  class FakeWebSocket {
    constructor() {
      this.readyState = 0;
      underlying = this;
    }
    send(value) { messages.push(JSON.parse(value)); }
    close() { this.readyState = 3; }
  }
  class MockWebSocket {
    constructor() {
      return new FakeWebSocket();
    }
  }
  t.mock.method(globalThis, 'WebSocket', MockWebSocket);

  const socket = new GatewaySocket('wss://fixture.invalid', 'host', 5900, 'fixture-token');
  const vendor = fs.readFileSync(new URL('../src/vendor/novnc-rfb-bundle.js', import.meta.url), 'utf8');
  const required = JSON.parse(vendor.match(/Hs=(\["send","close",[^\]]+\])/)[1]);
  const properties = [...Object.getOwnPropertyNames(socket), ...Object.getOwnPropertyNames(Object.getPrototypeOf(socket))];
  assert.deepEqual(required.filter((name) => !properties.includes(name)), []);

  socket.open();
  socket.binaryType = 'blob';
  assert.equal(underlying.binaryType, 'blob');
  socket.binaryType = 'arraybuffer';
  underlying.protocol = 'binary';
  assert.equal(socket.protocol, 'binary');
  underlying.onopen();
  assert.deepEqual(messages, [{ type: 'authenticate', token: 'fixture-token' }, { host: 'host', port: 5900 }]);
  socket.close();
});
