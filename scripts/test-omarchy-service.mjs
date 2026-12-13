import { readFileSync } from "node:fs";
import vm from "node:vm";
import assert from "node:assert/strict";

const source = readFileSync(new URL("../omarchy/plugin/Service.qml", import.meta.url), "utf8");
function service() {
  const model = {
    rows: [], get count() { return this.rows.length; }, get(i) { return this.rows[i]; },
    insert(i, value) { this.rows.splice(i, 0, value); },
    remove(i, n = 1) { this.rows.splice(i, n); },
    move(from, to) { this.rows.splice(to, 0, this.rows.splice(from, 1)[0]); },
    setProperty(i, key, value) { this.rows[i][key] = value; },
  };
  const c = vm.createContext({
    installed: true, port: 4433, fingerprint: "", tailscaleIp: "", lanIp: "", _addressesKnown: false, statusError: "", pairingError: "", asking: null, devices: [], pairedDevicesModel: model,
    _answeredQuestionId: "", _answerQuestion: null, actionStatus: "", lastError: "",
    _desired: -1, serviceActive: false, forgettingId: "", agent: "lumina-host-agent", actionProcess: { running: false },
    running: false, pairingVisible: false, pairLink: "", pairRows: [], pairing: false,
    _pairGeneration: 0, _pairRequestGeneration: -1, _pairRequestedAtMs: 0, _pairExpiresAtMs: 0, _pairValidUntilMs: 0,
    _pairOutput: "", _pairError: "", answerPending: false,
    updateState: { state: "available", message: "Ready" }, updateProcess: { running: false },
    statusProcess: { running: false }, addressProcess: { running: false }, devicesProcess: { running: false },
    _updateActionBusy: false, _updateRequested: false,
    pairProcess: { running: false }, pluginBin: "/plugin/bin", clock: { now: Date.now() }, later: [],
    JSON, Number, String, Array, Math,
  });
  c.root = c;
  c.Date = { now: () => c.clock.now };
  c.Qt = { callLater: fn => c.later.push(fn) };
  const active = source.match(/readonly property bool active: (.+)/)[1];
  Object.defineProperty(c, "active", { get: () => vm.runInContext(active, c) });
  const summary = source.match(/readonly property string summary: \{([\s\S]*?)\n  \}/)[1];
  Object.defineProperty(c, "summary", { get: () => vm.runInContext(`(function(){${summary}})()`, c) });
  for (const name of ["statusUnavailable", "refresh", "refreshStatus", "parseDevices", "answer", "forget", "lastUsedLabel", "parseStatus", "parseAddresses", "renewForRouteChange", "setNearby", "runAction", "runUpdate", "update", "finishUpdate",
    "copy", "start", "stop", "toggleSharing", "pair", "ensurePairing", "expirePairing", "finishPairing", "parsePair", "clearPairing"] ) {
    const match = source.match(new RegExp(`  function ${name}\\(([^)]*)\\) \\{\\n([\\s\\S]*?)\\n  \\}`));
    assert.ok(match, name);
    vm.runInContext(`function ${name}(${match[1]}) {${match[2]}\n}`, c);
  }
  return c;
}

let failures = 0;
function test(name, run) {
  try { run(); console.log(`PASS: ${name}`); }
  catch (e) { failures++; console.error(`FAIL: ${name}: ${e.message}`); }
}
test("nearby discovery follows the host and cannot interrupt a viewer or pending request", () => {
  const c = service();
  c.parseStatus('{"running":true,"nearbyEnabled":true,"nearbyReady":true,"viewers":1}');
  assert.equal(c.nearbyReady, true);
  c.setNearby(false);
  assert.equal(c.actionProcess.running, false);
  c.parseStatus('{"running":true,"asking":{"id":"phone"}}');
  c.setNearby(false);
  assert.equal(c.actionProcess.running, false);
  c.parseStatus('{"running":true,"nearbyEnabled":true,"nearbyReady":false}');
  assert.equal(c.nearbyReady, false);
  c.setNearby(false);
  assert.equal(c.nearbyEnabled, false);
  assert.equal(c.actionProcess.command.join(" "), "env LUMINA_AGENT=lumina-host-agent lumina-omarchy nearby off");
});

test("status loss invalidates invitations and recovery renews the open panel", () => {
  const c = service();
  c.parseStatus('{"running":true}');
  assert.equal(c.summary, "Ready for a connection");
  c.pairingVisible = true;
  c.pairLink = "old";
  c.statusUnavailable("Timed out");
  assert.equal(c.summary, "Status unavailable");
  assert.equal(c.pairLink, "");
  c.ensurePairing();
  c.setNearby(false);
  assert.equal(c.pairProcess.running, false);
  assert.equal(c.actionProcess.running, false);
  c.parseStatus('{"running":true}');
  assert.equal(c.summary, "Ready for a connection");
  assert.equal(c.pairProcess.running, true);
});

test("a partial status cannot turn a running share off or hide an action failure", () => {
  const c = service();
  c.parseStatus('{"running":true,"port":4435}');
  c.lastError = "Could not start nearby discovery";
  for (const text of ["", "{}", "null", '{"running":"false"}', '{"running":false,"port":65536}']) {
    c.parseStatus(text);
    assert.equal(c.running, true);
    assert.equal(c.port, 4435);
    assert.ok(c.statusError);
  }
  c.parseStatus('{"running":true,"port":4435}');
  assert.equal(c.statusError, "");
  assert.match(c.lastError, /nearby discovery/);
});

test("network transitions refresh the visible QR exactly once and discard stale completions", () => {
  const c = service();
  c.running = true; c.pairingVisible = true;
  c.parseAddresses("lan\t192.168.0.2");
  c.pair();
  c.parseAddresses("lan\t192.168.0.3");
  c.pairProcess.running = false;
  c.finishPairing(0, "link\told", "");
  c.later.splice(0).forEach(fn => fn());
  assert.equal(c.pairLink, "");
  assert.equal(c.pairProcess.running, true);
  c.pairProcess.running = false;
  c.finishPairing(0, "link\tfresh", "");
  c.parseAddresses("lan\t192.168.0.3");
  assert.equal(c.pairLink, "fresh");
  assert.equal(c.pairProcess.running, false);
  c.parseAddresses("lan\t192.168.0.3\ntailscale\t100.107.85.3");
  assert.equal(c.pairLink, "");
  assert.equal(c.pairProcess.running, true);
});

test("an external sharing restart retires the old port and QR", () => {
  const c = service();
  c.parseStatus('{"running":true,"port":4433}');
  c.pairingVisible = true; c.pairLink = "old";
  c.parseStatus('{"running":true,"port":4435}');
  assert.equal(c.port, 4435);
  assert.equal(c.pairLink, "");
  assert.equal(c.pairProcess.running, true);
});

test("a starting listener has no copyable address", () => {
  const c = service(); c.serviceActive = true; c.pairingVisible = true; c.clipboard = { running: false };
  c.copy("100.107.85.3:4433");
  assert.equal(c.clipboard.running, false);
});

test("a starting service can be stopped before capture is ready", () => {
  const c = service();
  c.parseStatus('{"running":false,"serviceActive":true}');
  assert.equal(c.active, true);
  c.pairingVisible = true;
  c.ensurePairing();
  assert.equal(c.pairProcess.running, false);
  c.toggleSharing();
  assert.equal(c.actionProcess.command.join(" "), "lumina-host-agent share stop");
});

test("a busy sharing action cannot claim that a rejected opposite toggle succeeded", () => {
  const c = service();
  c.toggleSharing();
  assert.equal(c._desired, 1);
  assert.equal(c.actionProcess.command.join(" "), "lumina-host-agent share start");
  c.toggleSharing();
  assert.equal(c._desired, 1, "rejected stop must not display sharing as off");
  c.parseStatus('{"running":true}');
  assert.equal(c.active, true);
  assert.equal(c._desired, -1);
  c.actionProcess.running = false;
  c.toggleSharing();
  assert.equal(c._desired, 0);
  c.toggleSharing();
  assert.equal(c._desired, 0, "rejected start must not display sharing as on");
});

test("answered question stays dismissed through stale status", () => {
  const c = service();
  const question = { id: "one", name: "iPad", code: "123 456" };
  c.asking = question;
  c.answer("control");
  c.parseStatus(JSON.stringify({ running: true, asking: question }));
  assert.equal(c.asking, null);
  c.parseStatus(JSON.stringify({ running: true, asking: { ...question, id: "two" }, askingCount: 2 }));
  assert.equal(c.asking.id, "two");
  assert.equal(c.askingCount, 2);
});
test("busy action does not lose the visible request", () => {
  const c = service(); c.actionProcess.running = true;
  c.asking = { id: "one", name: "iPad" }; c.answer("control");
  assert.equal(c.asking?.id, "one");
});
test("each choice maps to an accepted host CLI argument", () => {
  for (const grant of ["decline", "view", "control", "control_with_files"]) {
    const c = service(); c.asking = { id: "one", name: "iPad" };
    c.answer(grant);
    assert.equal(c.actionProcess.command.join(" "),
      `lumina-host-agent share answer ${grant === "control_with_files" ? "files" : grant} --request-id one`);
  }
});
test("anything but a known choice answers nothing", () => {
  for (const grant of [true, false, undefined, "allow", "yes", "files", ""]) {
    const c = service(); c.asking = { id: "one", name: "iPad" };
    c.answer(grant);
    assert.equal(c.actionProcess.running, false, String(grant));
    assert.equal(c.asking.id, "one");
  }
});
test("unchanged device refresh preserves identity", () => {
  const c = service(); const payload = JSON.stringify([{ id: "one", name: "iPad" }]);
  c.parseDevices(payload); const devices = c.devices;
  c.parseDevices(payload); assert.equal(c.devices, devices);
});
test("forget preserves remaining rendered rows", () => {
  const c = service();
  c.parseDevices(JSON.stringify([{ id: "one", name: "iPad" }, { id: "two", name: "Mac" }]));
  const survivor = c.pairedDevicesModel.get(1);
  assert.ok(survivor);
  c.parseDevices(JSON.stringify([{ id: "two", name: "Mac" }]));
  assert.equal(c.pairedDevicesModel.count, 1);
  assert.equal(c.pairedDevicesModel.get(0), survivor);
});
test("forget shows progress in its own row, without a panel status row", () => {
  const c = service(); c.forget("one");
  assert.equal(c.forgettingId, "one");
  assert.equal(c.actionStatus, "");
  c.parseDevices('[{"id":"two","name":"Mac"}]');
  assert.equal(c.forgettingId, "");
});
test("busy action cannot replace the device being forgotten", () => {
  const c = service(); c.forgettingId = "one"; c.actionProcess.running = true;
  c.forget("two"); assert.equal(c.forgettingId, "one");
});
test("malformed refresh preserves the current device list", () => {
  const c = service(); c.parseDevices('[{"id":"one","name":"iPad"}]');
  const devices = c.devices;
  c.forgettingId = "one";
  for (const bad of ['invalid', '', '[{"id":"two"},null]', '[{"id":"two"},{"id":"two"}]', '[{}]']) {
    c.parseDevices(bad);
    assert.equal(c.devices, devices);
    assert.equal(c.pairedDevicesModel.count, 1);
    assert.equal(c.pairedDevicesModel.get(0).deviceId, "one");
    assert.equal(c.forgettingId, "one");
    assert.ok(c.devicesError);
  }
  c.parseDevices("[]");
  assert.equal(c.devicesError, "");
  assert.equal(c.forgettingId, "");
});
test("unknown last use has honest copy", () => {
  assert.equal(service().lastUsedLabel({}), "Last use unavailable");
});
test("device refresh distinguishes never connected from missing or malformed activity", () => {
  const c = service();
  c.parseDevices(JSON.stringify([
    { id: "never", name: "Never", lastUsedMs: null },
    { id: "missing", name: "Missing" },
    { id: "invalid", name: "Invalid", lastUsedMs: "bad" },
  ]));
  assert.equal(c.lastUsedLabel(c.pairedDevicesModel.get(0)), "Hasn’t connected yet");
  assert.equal(c.lastUsedLabel(c.pairedDevicesModel.get(1)), "Last use unavailable");
  assert.equal(c.lastUsedLabel(c.pairedDevicesModel.get(2)), "Last use unavailable");
});

test("starting sharing waits for actual readiness before making the first invitation", () => {
  const c = service(); c.pairingVisible = true; c._desired = 1;
  c.ensurePairing(); assert.equal(c.pairProcess.running, false);
  c.parseStatus('{"running":true}'); c.ensurePairing();
  assert.equal(c.pairProcess.running, true); assert.equal(c.pairing, true);
  assert.match(source, /onRunningChanged:\s*ensurePairing\(\)/);
});
test("late invitation completion after closing cannot restore its credential or show an error", () => {
  for (const exitCode of [0, 1]) {
    const c = service(); c.running = true; c.pairingVisible = true; c.pair();
    c.pairingVisible = false; c.clearPairing(); c.pairProcess.running = false;
    c.finishPairing(exitCode, 'link\tstale-credential\n0101', 'should stay hidden');
    c.later.splice(0).forEach(fn => fn());
    assert.equal(c.pairLink, ""); assert.equal(c.pairRows.length, 0);
    assert.equal(c.pairing, false); assert.equal(c.lastError, "");
  }
});
test("reopening while a cancelled request finishes starts a fresh invitation", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  const oldGeneration = c._pairRequestGeneration;
  c.pairingVisible = false; c.clearPairing();
  c.pairingVisible = true; c.ensurePairing();
  assert.equal(c._pairRequestGeneration, oldGeneration, "wait for the existing process to finish");
  c.pairProcess.running = false; c.finishPairing(0, 'link\tstale-credential', '');
  c.later.splice(0).forEach(fn => fn());
  assert.equal(c.pairLink, ""); assert.equal(c.pairProcess.running, true);
  assert.notEqual(c._pairRequestGeneration, oldGeneration);
});
test("an invitation renews before the host expires it while the panel stays open", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  c.pairProcess.running = false; c.finishPairing(0, 'link\tfirst-credential\n0101', '');
  assert.equal(c.pairLink, 'first-credential');
  c.clock.now += 8 * 60 * 1000; c.expirePairing();
  assert.equal(c.pairLink, 'first-credential'); assert.equal(c.pairProcess.running, false);
  c.clock.now += 60 * 1000; c.expirePairing();
  assert.equal(c.pairLink, 'first-credential', 'keep the still-valid QR visible while renewal is running');
  assert.equal(c.pairProcess.running, true);
  c.pairProcess.running = false; c.finishPairing(0, 'link\tnew-credential\n1010', '');
  assert.equal(c.pairLink, 'new-credential');
  assert.match(source, /running:\s*root\.pairingVisible && root\._pairExpiresAtMs > 0/);
});
test("an empty success cannot replace a valid invitation during renewal", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  c.pairProcess.running = false; c.finishPairing(0, 'link\tfirst-credential\n0101', '');
  c.clock.now += 9 * 60 * 1000; c.expirePairing();
  c.pairProcess.running = false; c.finishPairing(0, '', '');
  assert.equal(c.pairLink, 'first-credential');
  assert.equal(c._pairExpiresAtMs, c.clock.now + 15000);
});

test("renewal failure keeps the existing QR until it actually expires", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  c.pairProcess.running = false; c.finishPairing(0, 'link\tfirst-credential\n0101', '');
  c.clock.now += 9 * 60 * 1000; c.expirePairing();
  c.pairProcess.running = false; c.finishPairing(1, '', 'temporary failure');
  assert.equal(c.pairLink, 'first-credential');
  assert.equal(c.lastError, '', 'a retry should not flash an error while the code still works');
  c.clock.now += 60 * 1000; c.expirePairing();
  assert.equal(c.pairLink, '', 'expired credentials must never remain visible');
});
test("a failed QR renewal retries after a delay without blanking the old code", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  c.pairProcess.running = false; c.finishPairing(0, 'link\told\n0101', '');
  c.clock.now += 9 * 60 * 1000; c.expirePairing();
  c.pairProcess.running = false; c.finishPairing(1, '', 'temporary failure');
  c.clock.now += 14999; c.expirePairing(); assert.equal(c.pairProcess.running, false);
  c.clock.now += 1; c.expirePairing(); assert.equal(c.pairProcess.running, true);
  assert.equal(c.pairLink, 'old');
});
test("closed panel keeps expired-pairing cleanup without panel-only refreshes", () => {
  const c = service(); c.pairingVisible = false; c.refresh();
  assert.equal(c.statusProcess.running, true);
  assert.equal(c.addressProcess.running, false);
  assert.equal(c.devicesProcess.running, true, "the host prunes expired invitations during this query");
  assert.equal(c.updateProcess.running, false);
  c.pairingVisible = true; c.refresh();
  assert.equal(c.addressProcess.running, true);
  assert.equal(c.devicesProcess.running, true);
  assert.equal(c.updateProcess.running, true);
});
test("background polls do not mark the sharing switch or update action busy", () => {
  const busy = source.match(/readonly property bool busy: ([^\n]+)/)?.[1];
  const updateBusy = source.match(/readonly property bool updateBusy: ([^\n]+)/)?.[1];
  assert.ok(busy); assert.ok(updateBusy);
  const c = vm.createContext({ whichProcess: { running: false }, statusProcess: { running: true },
    actionProcess: { running: false }, pairProcess: { running: false },
    updateProcess: { running: true }, _updateActionBusy: false });
  assert.equal(vm.runInContext(busy, c), false);
  assert.equal(vm.runInContext(updateBusy, c), false);
});
test("unchanged or failed passive update checks keep their current state", () => {
  const c = service(); const initial = c.updateState;
  c.finishUpdate(0, JSON.stringify(initial)); assert.equal(c.updateState, initial);
  c.finishUpdate(1, ""); assert.equal(c.updateState, initial); assert.equal(c.lastError, "");
});
test("an explicit update error remains visible without discarding the update", () => {
  const c = service(); const initial = c.updateState;
  c._updateActionBusy = true;
  c.finishUpdate(1, JSON.stringify({ state: "error", message: "Download failed" }));
  assert.equal(c.lastError, "Download failed"); assert.equal(c.updateState, initial);
});
test("clicking update during a passive poll runs it as soon as the poll finishes", () => {
  const c = service(); c.updateProcess.running = true;
  c.update(); assert.equal(c._updateRequested, true);
  c.updateProcess.running = false; c.finishUpdate(0, JSON.stringify(c.updateState));
  c.later.splice(0).forEach(fn => fn());
  assert.equal(c.updateProcess.command.join(" "), "lumina-update apply");
  assert.equal(c._updateActionBusy, true);
});
test("repeated clearing of an empty pairing does not replace the QR model", () => {
  const c = service(); const rows = c.pairRows;
  c.clearPairing(); c.clearPairing(); assert.equal(c.pairRows, rows);
});
test("a renewal still running at expiry cannot keep or restore the old code", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  c.pairProcess.running = false; c.finishPairing(0, 'link\told\n0101', '');
  c.clock.now += 9 * 60 * 1000; c.expirePairing();
  c.clock.now += 60 * 1000; c.expirePairing(); assert.equal(c.pairLink, '');
  c.pairProcess.running = false; c.finishPairing(0, 'link\tlate\n1010', '');
  c.later.splice(0).forEach(fn => fn());
  assert.equal(c.pairLink, ''); assert.equal(c.pairProcess.running, true);
});
test("unchanged pending requests keep their identity across status polls", () => {
  const c = service();
  const status = JSON.stringify({ running: true, asking: { id: "one", name: "Phone", code: "123" } });
  c.parseStatus(status); const first = c.asking;
  c.parseStatus(status); assert.equal(c.asking, first);
});
test("stopping sharing invalidates an in-flight invitation even before the host exits", () => {
  const c = service(); c.running = true; c.pairingVisible = true; c.pair();
  c._desired = 0; c.clearPairing(); c.pairProcess.running = false;
  c.finishPairing(0, 'link\tstale-credential', ''); c.later.splice(0).forEach(fn => fn());
  assert.equal(c.pairLink, ''); assert.equal(c.pairProcess.running, false);
});

test("Enter activates the same clamped row that the shrinking menu highlights", () => {
  const panel = readFileSync(new URL('../omarchy/plugin/Panel.qml', import.meta.url), 'utf8');
  const activated = [];
  const c = vm.createContext({ rows: [{ key: 'toggle' }, { key: 'device:one' }, { key: 'app' }],
    cursor: 2, cursorActive: true, Math, activate: key => activated.push(key) });
  c.root = c;
  for (const name of ['hasCursor', 'selectedRowKey', 'activateCursor']) {
    const match = panel.match(new RegExp(`  function ${name}\\(([^)]*)\\) \\{\\n([\\s\\S]*?)\\n  \\}`));
    assert.ok(match, name);
    vm.runInContext(`function ${name}(${match[1]}) {${match[2]}\n}`, c);
  }
  c.rows = [{ key: 'toggle' }];
  assert.equal(c.hasCursor('toggle'), true); c.activateCursor();
  assert.deepEqual(activated, ['toggle']);
  c.rows = []; c.activateCursor(); assert.deepEqual(activated, ['toggle']);
  assert.match(panel, /onActivateRequested:\s*root\.activateCursor\(\)/);
});

test("a question starts on Decline, so Enter right away declines", () => {
  const panel = readFileSync(new URL('../omarchy/plugin/Panel.qml', import.meta.url), 'utf8');
  const answered = [];
  const c = vm.createContext({ cursor: 3, cursorActive: true, shownQuestionId: "", Math, String,
    lumina: { installed: true, asking: null, active: true, devices: [], answer: grant => answered.push(grant) },
    address: "" });
  c.root = c;
  // `rows` is a QML binding; evaluate its body as a function of the current state.
  const rows = panel.match(/readonly property var rows: \{\n([\s\S]*?)\n  \}/);
  assert.ok(rows, "rows");
  vm.runInContext(`function computeRows() {${rows[1]}\n}`, c);
  Object.defineProperty(c, "rows", { get: () => c.computeRows() });
  for (const name of ['selectedRowKey', 'activateCursor', 'activate', 'followQuestion']) {
    const match = panel.match(new RegExp(`  function ${name}\\(([^)]*)\\) \\{\\n([\\s\\S]*?)\\n  \\}`));
    assert.ok(match, name);
    vm.runInContext(`function ${name}(${match[1]}) {${match[2]}\n}`, c);
  }
  c.lumina.asking = { id: "one", name: "iPad" };
  c.followQuestion();
  assert.equal(c.rows.map(row => row.key).join(","), "decline,control,pair");
  // The IPC handler the host calls puts the cursor on row 0.
  assert.match(panel, /function ask\(\): string \{[^}]*root\.cursor = 0/);
  c.cursor = 0; c.activateCursor();
  assert.deepEqual(answered, ["decline"]);
  // A new device's question replaces the old one: the cursor goes back to Decline.
  c.activate("files");
  assert.equal(c.requestGrant, "view", "files require remote control");
  c.activate("pair");
  c.activate("control");
  assert.equal(c.rows.map(row => row.key).join(","), "decline,control,files,pair");
  c.activate("pair");
  c.activate("files");
  assert.deepEqual(answered, ["decline", "view", "control"], "switches do not pair a device");
  c.activate("pair");
  assert.equal(answered.at(-1), "control_with_files");
  c.activate("control");
  assert.equal(c.requestGrant, "view");
  assert.equal(c.selectedRowKey(), "control", "hiding files cannot move focus to Pair");
  c.activate("control"); c.activate("files");
  c.lumina.actionBusy = true; c.activate("pair"); c.lumina.actionBusy = false;
  assert.equal(answered.length, 4);
  c.lumina.asking = { id: "two", name: "Phone" }; c.followQuestion();
  assert.equal(c.cursor, 0);
  assert.equal(c.requestGrant, "view", "permissions never carry over to another request");
  // The same question re-read by a refresh keeps the person's place.
  c.cursor = 1; c.lumina.asking = { id: "two", name: "Phone" }; c.followQuestion();
  assert.equal(c.cursor, 1);
  c.lumina.asking = null; c.followQuestion();
  assert.equal(c.cursorActive, false, "a dismissed request must not leave Enter targeting another action");
});
test("copy only from a live panel, with the invitation passed through stdin", () => {
  const c = service();
  c.clipboard = { running: false };
  c.running = true;
  c.pairLink = "lumina://pair?token=example";
  c.copy(c.pairLink);
  assert.equal(c.clipboard.running, false);
  c.pairingVisible = true;
  c.copy(c.pairLink);
  assert.equal(c.clipboard.pending, c.pairLink);
  assert.equal(c.clipboard.kind, "link");
  assert.ok(c.clipboard.stdinEnabled && c.clipboard.running);
  c.copy("192.0.2.1");
  assert.equal(c.clipboard.pending, c.pairLink);
  assert.match(source, /onStarted: \{\s+write\(pending\)\s+pending = ""\s+stdinEnabled = false/);
});

test("keyboard focus reveals clipped rows without moving an already visible row", () => {
  const panel = readFileSync(new URL("../omarchy/plugin/Panel.qml", import.meta.url), "utf8");
  const c = vm.createContext({ opened: true, column: {}, flick: { contentY: 0, height: 200, cancelFlick() {} } });
  c.root = c;
  c.panel = { loadedContent: { viewport: c.flick } };
  vm.runInContext(panel.match(/  function reveal\(item\) \{[\s\S]*?\n  \}/)[0], c);
  const reveal = y => c.reveal({ visible: true, height: 40, mapToItem: () => ({ y }) });
  reveal(230); assert.equal(c.flick.contentY, 70);
  reveal(100); assert.equal(c.flick.contentY, 70);
  reveal(20); assert.equal(c.flick.contentY, 20);
  assert.match(panel, /root.moveCursor\(dy \|\| dx\)/);
  assert.match(panel, /t === "y".*lumina.copy\(lumina.pairLink\)/);
});
if (failures) process.exit(1);
