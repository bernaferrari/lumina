import assert from "node:assert/strict";
import { test } from "node:test";
import {
  createReconnectScheduler,
  canReconnectState,
  RECONNECT_DELAYS,
} from "../src/reconnect.js";

/**
 * Fake-clock harness: capture the tick function instead of running real
 * intervals, then drive the countdown manually one second at a time.
 */
function makeHarness(overrides = {}) {
  const attempts = [];
  const events = [];
  let tickFn = null;
  const cleared = [];
  const scheduler = createReconnectScheduler({
    reconnect: () => { attempts.push(attempts.length + 1); overrides.reconnect?.(); },
    canReconnect: overrides.canReconnect ?? (() => true),
    isConnected: overrides.isConnected ?? (() => false),
    isSuppressed: overrides.isSuppressed ?? (() => false),
    showCountdown: (reason, remaining, attempt) => events.push(["countdown", reason, remaining, attempt]),
    showUnavailable: () => events.push(["unavailable"]),
    showExhausted: () => events.push(["exhausted"]),
    // The tick function itself doubles as the timer handle, so clearing a
    // not-yet-fired timer retires it from the fake clock.
    setIntervalFn: (fn) => {
      tickFn = fn;
      return fn;
    },
    clearIntervalFn: (handle) => {
      cleared.push(handle);
      if (tickFn === handle) tickFn = null;
    },
  });
  return {
    scheduler,
    attempts,
    events,
    cleared,
    tick: () => {
      assert.ok(tickFn, "no countdown armed");
      tickFn();
    },
    hasArmedTimer: () => tickFn != null,
    queuedTick: () => tickFn,
  };
}

/** Drive the harness until the cycle ends (exhausted / stopped), with a hard cap. */
function drain(harness, maxTicks = 1000) {
  for (let i = 0; i < maxTicks; i += 1) {
    if (!harness.hasArmedTimer()) return;
    harness.tick();
  }
  throw new Error("drain() exceeded the tick budget — runaway countdown chain");
}

// --- WEB-02: a permanently failing target stops after exactly 5 attempts ---
{
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Connection lost");
  assert.equal(h.scheduler.isActive(), true, "cycle is active once armed");
  drain(h);
  assert.equal(h.attempts.length, RECONNECT_DELAYS.length, "exactly 5 reconnect attempts");
  assert.deepEqual(h.attempts, [1, 2, 3, 4, 5]);
  assert.ok(h.events.some(([name]) => name === "exhausted"), "exhausted overlay shown");
  assert.equal(h.scheduler.isActive(), false, "cycle inactive after exhaustion");
  assert.equal(h.scheduler.attempt(), 0, "attempt budget reset after exhaustion");
}

// --- WEB-02: each attempt waits its full backoff delay before firing ---
{
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Connection lost");
  let fired = 0;
  while (h.hasArmedTimer() && fired < RECONNECT_DELAYS.length) {
    for (let i = 1; i < RECONNECT_DELAYS[fired]; i += 1) {
      h.tick(); // penultimate seconds: countdown only, no attempt yet
      assert.equal(h.attempts.length, fired, "no premature reconnect attempt");
    }
    h.tick(); // final second fires the attempt
    fired += 1;
    assert.equal(h.attempts.length, fired);
  }
  assert.equal(fired, RECONNECT_DELAYS.length);
}

// --- WEB-02: a close event mid-cycle must NOT fork a second chain ---
{
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Connection lost");
  // First attempt fires after the initial delay.
  for (let i = 0; i < RECONNECT_DELAYS[0]; i += 1) h.tick();
  assert.equal(h.attempts.length, 1);
  assert.ok(h.hasArmedTimer(), "chain re-armed for attempt 2");
  const timerBefore = h.events.filter(([name]) => name === "countdown").length;
  // The failed socket's close handler re-arms — must be refused while the
  // chain is live (this is the reconnect storm).
  h.scheduler.scheduleAutoReconnect("Connection lost");
  assert.equal(h.events.filter(([name]) => name === "countdown").length, timerBefore,
    "no second chain armed");
  drain(h);
  assert.equal(h.attempts.length, RECONNECT_DELAYS.length, "still exactly 5 attempts");
}

// --- WEB-02: clearTimers() (what connect()/beginRelayConnect call) retires the
// countdown without resetting the budget — a later close event may re-arm and
// CONTINUE the same cycle instead of restarting it from attempt 1 ---
{
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Connection lost");
  for (let i = 0; i < RECONNECT_DELAYS[0]; i += 1) h.tick(); // attempt 1 fires
  h.scheduler.clearTimers();
  assert.equal(h.scheduler.isActive(), true, "clearTimers keeps the cycle active");
  assert.equal(h.scheduler.attempt(), 1, "armed-but-unfired slot refunded, 1 try consumed");
  assert.equal(h.hasArmedTimer(), false);
  h.scheduler.scheduleAutoReconnect("Connection lost"); // dead chain re-arms
  assert.ok(h.events.some(([name, , , attempt]) => name === "countdown" && attempt === 2),
    "re-armed chain continues at attempt 2, not restarting at 1");
  drain(h);
  assert.equal(h.attempts.length, RECONNECT_DELAYS.length);
}

// --- WEB-02: stopAutoReconnect invalidates the armed chain (generation bump) ---
{
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Connection lost");
  h.scheduler.stopAutoReconnect();
  assert.equal(h.scheduler.isActive(), false);
  assert.equal(h.hasArmedTimer(), false);
  assert.deepEqual(h.attempts, [], "no attempt ever fired");
  // A fresh cycle after stop starts from attempt 1 again.
  h.scheduler.scheduleAutoReconnect("Connection lost");
  drain(h);
  assert.deepEqual(h.attempts, [1, 2, 3, 4, 5]);
}

// --- WEB-02: a successful reconnect (isConnected flips true) stops the cycle ---
{
  let connected = false;
  const h = makeHarness({ isConnected: () => connected });
  h.scheduler.scheduleAutoReconnect("Connection lost");
  for (let i = 0; i < RECONNECT_DELAYS[0]; i += 1) h.tick(); // attempt 1 fires
  connected = true; // and it succeeded
  drain(h);
  assert.deepEqual(h.attempts, [1], "only one attempt, then the cycle stops");
  assert.equal(h.scheduler.isActive(), false);
}

// --- WEB-02: suppressed (intentional disconnect) schedules nothing ---
{
  const h = makeHarness({ isSuppressed: () => true });
  h.scheduler.scheduleAutoReconnect("Connection lost");
  assert.equal(h.hasArmedTimer(), false);
  assert.deepEqual(h.attempts, []);
  assert.deepEqual(h.events, []);
}

// --- WEB-02: cannot reconnect -> unavailable overlay, no chain ---
{
  const h = makeHarness({ canReconnect: () => false });
  h.scheduler.scheduleAutoReconnect("Connection lost");
  assert.ok(h.events.some(([name]) => name === "unavailable"));
  assert.equal(h.hasArmedTimer(), false);
  assert.deepEqual(h.attempts, []);
}

// --- WEB-08: canReconnectState — wormhole sessions can never auto-reconnect ---
{
  const relayState = {
    transport: "relay",
    connectMode: "relay",
    lastHostLabel: "123456789",
    lastRelayPassword: "pw",
    lastWsUrl: null,
  };
  assert.equal(canReconnectState(relayState), true, "relay with credentials");

  assert.equal(
    canReconnectState({ ...relayState, connectMode: "wormhole" }),
    false,
    "wormhole is one-time — never reconnectable",
  );
  assert.equal(
    canReconnectState({ ...relayState, lastRelayPassword: null }),
    false,
    "relay without stored password",
  );
  assert.equal(
    canReconnectState({ ...relayState, lastHostLabel: null }),
    false,
    "relay without host label",
  );
  assert.equal(
    canReconnectState({ transport: "gateway", connectMode: null, lastWsUrl: "ws://x" }),
    true,
    "gateway with last URL",
  );
  assert.equal(
    canReconnectState({ transport: "gateway", connectMode: null, lastWsUrl: null }),
    false,
    "gateway without last URL",
  );
  assert.equal(
    canReconnectState({ transport: "unknown", connectMode: null }),
    false,
    "unknown transport",
  );
}

console.log("reconnect.test.mjs ok");


test("the final reconnect has time to succeed before exhaustion is reported", () => {
  let connected = false;
  const h = makeHarness({ isConnected: () => connected });
  h.scheduler.scheduleAutoReconnect("Lost");
  for (const delay of RECONNECT_DELAYS) for (let i = 0; i < delay; i++) h.tick();
  assert.equal(h.attempts.length, 5);
  assert.ok(!h.events.some(([name]) => name === "exhausted"));
  connected = true;
  drain(h);
  assert.ok(!h.events.some(([name]) => name === "exhausted"));
  assert.equal(h.scheduler.isActive(), false);
});

test("late socket failures cannot restart an exhausted retry cycle", () => {
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Lost");
  drain(h);
  h.scheduler.scheduleAutoReconnect("Late close");
  drain(h);
  assert.equal(h.attempts.length, 5);
  h.scheduler.stopAutoReconnect(); // explicit Retry starts a fresh cycle
  h.scheduler.scheduleAutoReconnect("Retry");
  drain(h);
  assert.equal(h.attempts.length, 10);
});

test("a queued tick from a stopped cycle cannot cancel the new cycle", () => {
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Lost");
  const stale = h.queuedTick();
  h.scheduler.stopAutoReconnect();
  h.scheduler.scheduleAutoReconnect("New cycle");
  stale();
  assert.ok(h.hasArmedTimer());
  drain(h);
  assert.equal(h.attempts.length, 5);
});

test("a cleared countdown cannot fire after another timer takes its place", () => {
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Lost");
  const stale = h.queuedTick();
  h.scheduler.clearTimers();
  h.scheduler.scheduleAutoReconnect("New timer, same cycle");
  stale();
  stale();
  assert.equal(h.attempts.length, 0);
  drain(h);
  assert.equal(h.attempts.length, 5);
});


test("clearing the final wait never refunds an attempt that already fired", () => {
  const h = makeHarness();
  h.scheduler.scheduleAutoReconnect("Lost");
  for (const delay of RECONNECT_DELAYS) for (let i = 0; i < delay; i++) h.tick();
  h.scheduler.clearTimers();
  assert.equal(h.scheduler.attempt(), 5);
  h.scheduler.scheduleAutoReconnect("Final socket closed");
  drain(h);
  assert.equal(h.attempts.length, 5);
  assert.equal(h.events.filter(([name]) => name === "exhausted").length, 1);
});

test("a synchronous connection failure cannot fork the countdown chain", () => {
  const h = makeHarness({ reconnect: () => h.scheduler.scheduleAutoReconnect("Immediate close") });
  h.scheduler.scheduleAutoReconnect("Lost");
  drain(h);
  assert.equal(h.attempts.length, 5);
  assert.equal(h.events.filter(([name]) => name === "exhausted").length, 1);
});
