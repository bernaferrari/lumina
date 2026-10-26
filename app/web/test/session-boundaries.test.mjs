import { test } from "node:test";
import assert from "node:assert/strict";
import { createSessionCollab } from "../src/session-collab.js";
import { StreamCanvas } from "../src/canvas.js";
import { RemoteAudioPlayer } from "../src/audio.js";
import { createSessionAudio } from "../src/session-audio.js";
import { decodeControlMessage } from "../src/control.js";

function global(t, name, value) {
  const old = Object.getOwnPropertyDescriptor(globalThis, name);
  Object.defineProperty(globalThis, name, { configurable: true, value });
  t.after(() => old ? Object.defineProperty(globalThis, name, old) : delete globalThis[name]);
}

function canvas(rect = { left: 0, top: 0, width: 200, height: 100 }) {
  const stream = new StreamCanvas({ getContext: () => ({}), getBoundingClientRect: () => rect });
  stream.frameWidth = 1920;
  stream.frameHeight = 960;
  return stream;
}

test("disabling collaboration publishes an inactive cursor before disabling reports", async () => {
  for (const disable of [c => c.setCollabEnabled(false), c => c.toggleCollabEnabled(), c => { c.collabEnabled = false; }]) {
    const sent = [];
    const c = createSessionCollab({ getState: () => ({ transport: "relay", webrtc: {} }),
      getStream: () => ({ mapEventNormalized: () => ({ x: 0.5, y: 0.5 }) }),
      sendControlFrame: frame => { sent.push(frame); return true; } });
    c.setCollabEnabled(true);
    c.reportCollabCursor(50, 50, true);
    disable(c);
    assert.equal(sent.length, 2);
    assert.equal((await decodeControlMessage(sent[1])).active, false);
    c.reportCollabCursor(50, 50, true);
    assert.equal(sent.length, 2);
  }
});

test("right and bottom canvas edges map to valid remote pixels", () => {
  const stream = canvas();
  assert.deepEqual(stream.mapEvent(200, 100), { x: 1919, y: 959 });
  assert.deepEqual(stream.mapEvent(0, 0), { x: 0, y: 0 });
});

test("collapsed canvas and nonfinite pointer positions never produce NaN input", () => {
  assert.equal(canvas({ left: 0, top: 0, width: 0, height: 0 }).mapEventNormalized(0, 0), null);
  assert.equal(canvas().mapEventNormalized(NaN, 1), null);
  assert.equal(canvas().mapEventNormalized(1, Infinity), null);
});

function audioContext(t) {
  const contexts = [];
  class Context {
    constructor() { this.sampleRate = 44100; this.currentTime = 0; this.destination = {}; this.sources = []; contexts.push(this); }
    createGain() { return { connect() {} }; }
    createMediaStreamSource() { return { connect() {}, disconnect() {} }; }
    createScriptProcessor() { this.processor = { connect() {}, disconnect() {} }; return this.processor; }
    createBuffer(channels, frames, rate) {
      assert.ok(channels >= 1 && channels <= 8 && Number.isInteger(channels), "invalid channel count reached Web Audio");
      assert.ok(Number.isFinite(rate) && rate >= 8000, "invalid rate reached Web Audio");
      const planes = Array.from({ length: channels }, () => new Float32Array(frames));
      return { duration: frames / rate, getChannelData: channel => planes[channel] };
    }
    createBufferSource() {
      const source = { connect() {}, disconnect() {}, start(at) { this.at = at; }, stop() { this.stopped = true; } };
      this.sources.push(source);
      return source;
    }
    async close() { this.closed = true; }
  }
  global(t, "AudioContext", Context);
  return contexts;
}

function microphone(t) {
  const contexts = audioContext(t);
  const track = new EventTarget();
  let stops = 0;
  track.stop = () => { stops++; };
  global(t, "navigator", { mediaDevices: { getUserMedia: async () => ({ getTracks: () => [track] }) } });
  const sent = [];
  const audio = createSessionAudio({ remoteAudio: { stop() {} }, encodeControlAudioFrame: frame => frame,
    captureTransport: () => ({ isCurrent: () => true, send: frame => sent.push(frame) }),
    getEls: () => ({}), getState: () => ({ connected: true }) });
  audio.enableAudioSupport();
  t.after(() => audio.stopMicCapture());
  return { audio, contexts, sent, track, stops: () => stops };
}

test("microphone packets describe the actual capture sample rate", async t => {
  const f = microphone(t);
  await f.audio.toggleMicrophone();
  f.contexts[0].processor.onaudioprocess({ inputBuffer: { getChannelData: () => Float32Array.of(0.5) } });
  assert.equal(f.sent[0].sample_rate, 44100);
});

test("revoking an active microphone retires capture and clears the on state", async t => {
  const f = microphone(t);
  await f.audio.toggleMicrophone();
  f.track.dispatchEvent(new Event("ended"));
  assert.equal(f.audio.microphoneEnabled, false);
  assert.equal(f.contexts[0].closed, true);
  assert.equal(f.contexts[0].processor.onaudioprocess, null);
});

test("an audio burst cannot schedule seconds of delayed playback", t => {
  const contexts = audioContext(t);
  const player = new RemoteAudioPlayer();
  t.after(() => player.stop());
  for (let i = 0; i < 100; i++) player.playPcmInt16(new Int16Array(960), 48000, 2);
  assert.ok(player.nextStartTime - player.context.currentTime <= 0.25);
  const active = contexts.flatMap(c => c.sources).filter(s => !s.stopped);
  assert.ok(active.length <= 25, "scheduled source count stays bounded when the audio clock is stalled");
});

test("malformed PCM never reaches Web Audio or destroys the current player", t => {
  const contexts = audioContext(t);
  const player = new RemoteAudioPlayer();
  t.after(() => player.stop());
  player.playPcmInt16(new Int16Array(8), 48000, 2);
  const current = player.context;
  for (const [samples, rate, channels] of [
    [new Int16Array(8), 48000, 0], [new Int16Array(8), 48000, 1.5],
    [new Int16Array(8), NaN, 2], [new Int16Array(3), 48000, 2],
  ]) assert.doesNotThrow(() => player.playPcmInt16(samples, rate, channels));
  assert.doesNotThrow(() => player.playPcmBase64("!", 48000, 2));
  assert.doesNotThrow(() => player.playPcmBase64("AQ==", 48000, 2));
  assert.equal(player.context, current);
  assert.equal(contexts.length, 1);
  assert.equal(current.sources.length, 1);
});

test("retiring a stream removes its geometry before a new session can accept input", () => {
  const stream = canvas();
  assert.ok(stream.mapEventNormalized(100, 50));
  stream.dispose();
  assert.equal(stream.mapEventNormalized(100, 50), null);
  assert.equal(stream.frameWidth, 0);
  assert.equal(stream.frameHeight, 0);
});

test("late microphone revocation from an old capture cannot stop its replacement", async t => {
  const f = microphone(t);
  await f.audio.toggleMicrophone();
  await f.audio.toggleMicrophone();
  const replacement = new EventTarget();
  replacement.stop = () => {};
  navigator.mediaDevices.getUserMedia = async () => ({ getTracks: () => [replacement] });
  await f.audio.toggleMicrophone();
  f.track.dispatchEvent(new Event("ended"));
  assert.equal(f.audio.microphoneEnabled, true);
  assert.notEqual(f.contexts[1].closed, true);
});

test("binary and base64 PCM use the same playback path and release ended sources", t => {
  const contexts = audioContext(t);
  const player = new RemoteAudioPlayer();
  t.after(() => player.stop());
  player.playPcmInt16(Int16Array.of(-32768, 32767), 48000, 2);
  player.playPcmBase64("AID/fw==", 48000, 2);
  assert.equal(contexts.length, 1);
  assert.equal(player.sources.size, 2);
  const [first, second] = contexts[0].sources;
  assert.equal(second.at, first.buffer.duration);
  for (let channel = 0; channel < 2; channel++) {
    assert.deepEqual(second.buffer.getChannelData(channel), first.buffer.getChannelData(channel));
  }
  assert.equal(second.buffer.getChannelData(0)[0], -1);
  assert.equal(second.buffer.getChannelData(1)[0], 32767 / 32768);
  first.onended();
  assert.equal(player.sources.size, 1);
  player.stop();
  assert.equal(player.sources.size, 0);
  assert.equal(second.stopped, true);
});

test("normal letterboxing rejects border clicks and maps picture pixels", () => {
  const stream = canvas({ left: 10, top: 20, width: 200, height: 200 });
  assert.equal(stream.mapEvent(100, 40), null);
  assert.deepEqual(stream.mapEvent(10, 70), { x: 0, y: 0 });
  assert.deepEqual(stream.mapEvent(110, 120), { x: 960, y: 480 });
});
