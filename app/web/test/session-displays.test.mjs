import { test } from "node:test";
import assert from "node:assert/strict";
import { createSessionDisplays } from "../src/session-displays.js";

function element() {
  return { children: [], handlers: {}, attributes: {},
    set innerHTML(_) { this.children = []; },
    appendChild(child) { this.children.push(child); },
    setAttribute(key, value) { this.attributes[key] = value; },
    addEventListener(key, callback) { this.handlers[key] = callback; },
  };
}
function fixture(t, active = 0) {
  const old = Object.getOwnPropertyDescriptor(globalThis, "document");
  Object.defineProperty(globalThis, "document", { configurable: true, value: { createElement: element } });
  t.after(() => old ? Object.defineProperty(globalThis, "document", old) : delete globalThis.document);
  let accepted = true, closed = false;
  const sent = [], statuses = [];
  const ui = { displays: [] };
  const els = { btnDisplay: element(), displayList: element(), displaySelect: element(),
    displayDialog: { close() { closed = true; } } };
  const controller = createSessionDisplays({ getEls: () => els, getSessionUi: () => ui,
    sendControlFrame: frame => { sent.push(frame); return accepted; },
    setStatus: (...status) => statuses.push(status) });
  controller.applyDisplaysEvent([{ index: 0, name: "Laptop" }, { index: 1, name: "Monitor" }]);
  if (active !== null) controller.applyDisplaySelection({ request_id: 0, index: active, accepted: true });
  t.after(() => controller.resetDisplays());
  return { controller, els, sent, statuses, reject() { accepted = false; }, get closed() { return closed; } };
}

test("a rejected display switch retains the current monitor and reports failure", t => {
  const f = fixture(t);
  f.reject();
  f.els.displaySelect.value = "1";
  f.controller.selectDisplay(1);
  assert.equal(f.controller.selectedDisplayIndex, 0);
  assert.equal(f.els.btnDisplay.textContent, "Display · Laptop");
  assert.equal(f.els.displaySelect.children.find(x => x.selected).value, "0");
  assert.equal(f.statuses.at(-1)[1], "error");
});

test("failed selection keeps the monitor dialog open for retry", t => {
  const f = fixture(t);
  f.reject();
  f.els.displayList.children[1].children[0].handlers.click();
  assert.equal(f.closed, false);
});

test("stale or invalid monitor indices are never sent", t => {
  const f = fixture(t);
  for (const index of [99, -1, 0.5, NaN]) f.controller.selectDisplay(index);
  assert.equal(f.sent.length, 0);
  assert.equal(f.controller.selectedDisplayIndex, 0);
});

test("accepted monitor selection updates the controls and closes the dialog", t => {
  const f = fixture(t);
  f.els.displayList.children[1].children[0].handlers.click();
  assert.equal(f.controller.selectedDisplayIndex, 0);
  assert.equal(f.els.btnDisplay.textContent, "Display · Laptop");
  const request = JSON.parse(new TextDecoder().decode(f.sent[0].slice(9)));
  f.controller.applyDisplaySelection({ ...request, request_id: 42, accepted: true });
  assert.equal(f.controller.selectedDisplayIndex, 0);
  f.controller.applyDisplaySelection({ ...request, accepted: true });
  assert.equal(f.controller.selectedDisplayIndex, 1);
  assert.equal(f.els.btnDisplay.textContent, "Display · Monitor");
  assert.equal(f.closed, true);
  assert.equal(f.sent.length, 1);
});

test("host rejection leaves the last confirmed monitor selected", t => {
  const f = fixture(t);
  f.controller.selectDisplay(1);
  const request = JSON.parse(new TextDecoder().decode(f.sent[0].slice(9)));
  f.controller.applyDisplaySelection({ ...request, accepted: false });
  assert.equal(f.controller.selectedDisplayIndex, 0);
  assert.equal(f.statuses.at(-1)[1], "error");
});

test("display zero can be selected before the host reports its active monitor", t => {
  const f = fixture(t, null);
  assert.equal(f.controller.selectedDisplayIndex, null);
  assert.equal(f.controller.selectDisplay(0), true);
  assert.equal(f.sent.length, 1);
});
