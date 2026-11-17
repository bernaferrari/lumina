#!/usr/bin/env node
// Run from a client outside the relay network with Node 24 and Chromium.
// Use an existing test device and supply its owner token in the environment.
import { spawn } from "node:child_process";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

const { RELAY_URL, TURN_PROBE_DEVICE_ID, TURN_PROBE_DEVICE_TOKEN, CHROMIUM = "chromium" } = process.env;
if (!RELAY_URL || !TURN_PROBE_DEVICE_ID || !TURN_PROBE_DEVICE_TOKEN) {
  throw new Error("Set RELAY_URL, TURN_PROBE_DEVICE_ID and TURN_PROBE_DEVICE_TOKEN for a test device.");
}

async function measureMedia(server) {
  const offerer = new RTCPeerConnection({ iceServers: [server], iceTransportPolicy: "relay" });
  const answerer = new RTCPeerConnection({ iceServers: [server], iceTransportPolicy: "relay" });
  const canvas = document.createElement("canvas");
  canvas.width = 160;
  canvas.height = 90;
  const paint = canvas.getContext("2d");
  const video = document.createElement("video");
  video.muted = true;
  video.autoplay = true;
  video.playsInline = true;
  document.body.append(video);
  const presented = new Promise(resolve => video.requestVideoFrameCallback(resolve));
  answerer.ontrack = ({ streams }) => { video.srcObject = streams[0]; };
  const stream = canvas.captureStream(10);
  offerer.addTrack(stream.getVideoTracks()[0], stream);
  let frame = 0;
  const animate = setInterval(() => {
    paint.fillStyle = frame++ % 2 ? "red" : "blue";
    paint.fillRect(0, 0, canvas.width, canvas.height);
  }, 100);
  let timeout;
  let stage = "gathering offer";
  const gather = async (peer, description) => {
    await peer.setLocalDescription(description);
    if (peer.iceGatheringState !== "complete") {
      await new Promise(resolve => peer.addEventListener("icegatheringstatechange", function check() {
        if (peer.iceGatheringState !== "complete") return;
        peer.removeEventListener("icegatheringstatechange", check);
        resolve();
      }));
    }
    const { type, sdp } = peer.localDescription;
    if (!sdp.includes(" typ relay")) throw new Error("TURN allocation returned no relay candidate.");
    return { type, sdp };
  };
  try {
    return await Promise.race([
      (async () => {
        await answerer.setRemoteDescription(await gather(offerer, await offerer.createOffer()));
        stage = "gathering answer";
        await offerer.setRemoteDescription(await gather(answerer, await answerer.createAnswer()));
        stage = "waiting for video";
        await presented;
        const stats = await answerer.getStats();
        const transport = [...stats.values()].find(report => report.type === "transport" && report.selectedCandidatePairId);
        const pair = stats.get(transport?.selectedCandidatePairId);
        return stats.get(pair?.localCandidateId)?.candidateType === "relay"
          && stats.get(pair?.remoteCandidateId)?.candidateType === "relay";
      })(),
      new Promise((_, reject) => {
        timeout = setTimeout(() => reject(new Error("No video arrived over TURN within 25 seconds.")), 25_000);
      }),
    ]);
  } catch (error) {
    return error.message === "TURN allocation returned no relay candidate." ? "no relay candidate" :
      error.message === "No video arrived over TURN within 25 seconds." ?
        `timed out ${stage}, ICE ${offerer.iceConnectionState}/${answerer.iceConnectionState}` : error.name;
  } finally {
    clearTimeout(timeout);
    clearInterval(animate);
    stream.getTracks().forEach(track => track.stop());
    offerer.close();
    answerer.close();
    video.remove();
  }
}

const bootstrap = new URL("/v1/bootstrap", RELAY_URL);
bootstrap.searchParams.set("device_id", TURN_PROBE_DEVICE_ID);
const response = await fetch(bootstrap, {
  headers: { Authorization: `Bearer ${TURN_PROBE_DEVICE_TOKEN}` },
  redirect: "error",
  signal: AbortSignal.timeout(10_000),
});
if (!response.ok) throw new Error(`Authenticated relay bootstrap returned HTTP ${response.status}.`);
const { iceServers } = await response.json();
const turns = (iceServers ?? []).flatMap(({ urls, username, credential }) =>
  (Array.isArray(urls) ? urls : [urls])
    .filter(url => typeof url === "string" && /^turns?:/.test(url) && username && credential)
    .map(url => ({ urls: url, username, credential })));
if (!turns.length) throw new Error("The relay supplied no authenticated TURN URLs.");

const profile = await mkdtemp(join(tmpdir(), "lumina-turn-probe-"));
const browserEnvironment = { ...process.env };
delete browserEnvironment.TURN_PROBE_DEVICE_TOKEN;
const browser = spawn(CHROMIUM, [
  "--headless", "--remote-debugging-port=0", `--user-data-dir=${profile}`,
  "--no-first-run", "--disable-background-networking", "about:blank",
], { stdio: "ignore", env: browserEnvironment });
let launchError;
browser.once("error", error => { launchError = error; });
let websocket;
try {
  let port;
  for (let i = 0; i < 100 && !port && !launchError && browser.exitCode === null; i++) {
    port = (await readFile(join(profile, "DevToolsActivePort"), "utf8").catch(() => "")).split("\n")[0];
    if (!port) await delay(100);
  }
  if (!port) throw new Error("Chromium did not start. Set CHROMIUM to the executable path.");
  const pages = await (await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(3000) })).json();
  websocket = new WebSocket(pages.find(page => page.type === "page").webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    const signal = AbortSignal.timeout(5000);
    signal.addEventListener("abort", () => reject(signal.reason));
    websocket.addEventListener("open", resolve, { once: true });
    websocket.addEventListener("error", reject, { once: true });
  });
  for (const [index, server] of turns.entries()) {
    const id = index + 1;
    const result = await new Promise((resolve, reject) => {
      const signal = AbortSignal.timeout(30_000);
      signal.addEventListener("abort", () => reject(signal.reason));
      websocket.addEventListener("message", event => {
        const message = JSON.parse(event.data);
        if (message.id === id) resolve(message.result?.result?.value ?? message.result?.exceptionDetails?.exception?.className);
      }, { signal });
      websocket.send(JSON.stringify({
        id, method: "Runtime.evaluate", params: {
          expression: `(${measureMedia})(${JSON.stringify(server)})`,
          awaitPromise: true, returnByValue: true,
        },
      }));
    });
    if (result !== true) throw new Error(`No decoded video on a relay-to-relay path for advertised URL #${id}${result ? ` (${result})` : ""}.`);
    console.log(`TURN URL #${id} carried video over a relay-to-relay candidate pair.`);
  }
} finally {
  websocket?.close();
  if (browser.pid && browser.exitCode === null) {
    const closed = new Promise(resolve => browser.once("exit", resolve));
    browser.kill();
    await Promise.race([closed, delay(2000)]);
    if (browser.exitCode === null && browser.signalCode === null) {
      browser.kill("SIGKILL");
      await Promise.race([closed, delay(2000)]);
    }
  }
  await rm(profile, { recursive: true, force: true, maxRetries: 3 });
}
