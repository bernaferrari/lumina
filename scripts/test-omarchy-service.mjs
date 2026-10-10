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
    installed: true, asking: null, devices: [], pairedDevicesModel: model,
    _answeredQuestionId: "", _answerQuestion: null, actionStatus: "", lastError: "",
    _desired: -1, forgettingId: "", agent: "lumina-host-agent", actionProcess: { running: false },
    clearPairing() {}, Date, JSON, Number, String, Array, Math,
  });
  for (const name of ["parseDevices", "answer", "forget", "lastUsedLabel", "parseStatus", "runAction"] ) {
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
test("answered question stays dismissed through stale status", () => {
  const c = service();
  const question = { id: "one", name: "iPad", code: "123 456" };
  c.asking = question;
  c.answer(true);
  c.parseStatus(JSON.stringify({ running: true, asking: question }));
  assert.equal(c.asking, null);
  c.parseStatus(JSON.stringify({ running: true, asking: { ...question, id: "two" } }));
  assert.equal(c.asking.id, "two");
});
test("busy action does not lose the visible request", () => {
  const c = service(); c.actionProcess.running = true;
  c.asking = { id: "one", name: "iPad" }; c.answer(true);
  assert.equal(c.asking?.id, "one");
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
  const devices = c.devices; c.parseDevices('invalid'); assert.equal(c.devices, devices);
});
test("unknown last use has honest copy", () => {
  assert.equal(service().lastUsedLabel({}), "Last use unavailable");
});
if (failures) process.exit(1);
