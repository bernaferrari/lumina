/**
 * Auto-reconnection scheduler (extracted from app.js so the attempt budget is
 * testable without a DOM).
 *
 * Storm-proofing invariants:
 *  - A single countdown "chain" owns the schedule while a cycle is active; the
 *    socket close handler re-arming mid-cycle is refused (the chain will fire
 *    the next attempt itself).
 *  - `generation` invalidates chains retired by stopAutoReconnect(); a stale
 *    armNextReconnect() call refuses to arm.
 *  - connect()/beginRelayConnect() may clear the countdown timers (they are
 *    starting a fresh transport) without resetting `active`/`attempt`, so the
 *    5-attempt budget spans the whole cycle instead of restarting per socket.
 *
 * Backoff schedule: 2s, 4s, 8s, 16s, 30s — five tries then stop (manual Retry OK).
 */

export const RECONNECT_DELAYS = [2, 4, 8, 16, 30]; // seconds; 5 tries then stop
const FINAL_ATTEMPT_WAIT_SECONDS = 30;

/**
 * Can the current session be re-established automatically? Pure function of the
 * transport state. Wormhole (support-code) sessions are one-time — the code is
 * consumed and there is no stored credential to reconnect with.
 *
 * @param {{ transport: string, connectMode: string | null, lastHostLabel: string | null,
 *           lastRelayPassword: string | null, lastWsUrl: string | null }} state
 * @returns {boolean}
 */
export function canReconnectState(state) {
  if (state.transport === "relay") {
    if (state.connectMode === "wormhole") return false;
    return Boolean(state.lastHostLabel && state.lastRelayPassword);
  }
  if (state.transport === "gateway") {
    return Boolean(state.lastWsUrl);
  }
  return false;
}

/**
 * Build a reconnect scheduler.
 *
 * @param {{
 *   reconnect: () => void,
 *   canReconnect: () => boolean,
 *   isConnected: () => boolean,
 *   isSuppressed: () => boolean,
 *   showCountdown: (reason: string, remaining: number, attempt: number) => void,
 *   showWaiting?: () => void,
 *   showUnavailable: () => void,
 *   showExhausted: () => void,
 *   onStopped?: () => void,
 *   setIntervalFn?: (fn: () => void) => unknown,
 *   clearIntervalFn?: (id: unknown) => void,
 * }} deps
 */
export function createReconnectScheduler({
  reconnect,
  canReconnect,
  isConnected,
  isSuppressed,
  showCountdown,
  showWaiting,
  showUnavailable,
  showExhausted,
  onStopped,
  setIntervalFn = (fn) => setInterval(fn, 1000),
  clearIntervalFn = (id) => clearInterval(/** @type {any} */ (id)),
}) {
  /** @type {{ active: boolean, attempt: number, generation: number, countdownTimer: unknown, exhausted: boolean, waitingForFinal: boolean }} */
  const scheduler = { active: false, attempt: 0, generation: 0, countdownTimer: null, exhausted: false, waitingForFinal: false };

  /** Internal: drop the armed countdown without touching the attempt budget. */
  function retireTimer() {
    if (scheduler.countdownTimer != null) {
      clearIntervalFn(scheduler.countdownTimer);
      scheduler.countdownTimer = null;
    }
  }

  /**
   * External (connect()/beginRelayConnect()): stop the countdown AND refund
   * the slot it consumed — the armed attempt never fired, so the cycle must
   * not silently lose one of its five tries to a manual connect.
   */
  function clearTimers() {
    if (scheduler.countdownTimer != null) {
      retireTimer();
      if (!scheduler.waitingForFinal) scheduler.attempt = Math.max(0, scheduler.attempt - 1);
      scheduler.waitingForFinal = false;
    }
  }

  function stopAutoReconnect() {
    // Bump the generation so any armed (or about-to-arm) chain from this cycle
    // refuses to run, then reset the budget for the next cycle.
    scheduler.generation += 1;
    scheduler.active = false;
    scheduler.exhausted = false;
    clearTimers();
    scheduler.attempt = 0;
    onStopped?.();
  }

  /**
   * @param {string} reason
   * @param {number} generation
   */
  function armNextReconnect(reason, generation) {
    // A chain from a retired cycle must not re-arm.
    if (generation !== scheduler.generation) return;
    if (scheduler.countdownTimer != null) return;
    if (isConnected() || isSuppressed()) {
      stopAutoReconnect();
      return;
    }
    const finalWait = scheduler.attempt >= RECONNECT_DELAYS.length;
    scheduler.waitingForFinal = finalWait;
    let remaining = finalWait ? FINAL_ATTEMPT_WAIT_SECONDS : RECONNECT_DELAYS[scheduler.attempt];
    if (!finalWait) scheduler.attempt += 1;
    const attempt = scheduler.attempt;
    if (finalWait) showWaiting?.();
    else showCountdown(reason, remaining, attempt);
    const timer = setIntervalFn(() => {
      // A queued callback may run after clearInterval. It owns neither the
      // replacement timer nor a reconnect slot, even within the same cycle.
      if (generation !== scheduler.generation || scheduler.countdownTimer !== timer) return;
      if (isConnected() || isSuppressed()) {
        stopAutoReconnect();
        return;
      }
      remaining -= 1;
      if (remaining <= 0) {
        retireTimer();
        scheduler.waitingForFinal = false;
        if (finalWait) {
          stopAutoReconnect();
          scheduler.exhausted = true;
          showExhausted();
          return;
        }
        reconnect();
        armNextReconnect("Still reconnecting…", generation);
      } else if (!finalWait) {
        showCountdown(reason, remaining, attempt);
      }
    });
    scheduler.countdownTimer = timer;
  }

  /** @param {string} [reason] */
  function scheduleAutoReconnect(reason = "") {
    // Intentional disconnect (or exhausted retries) leaves the manual overlay.
    if (isSuppressed() || scheduler.exhausted) return;
    // Already retrying with a live countdown — that chain owns the schedule and
    // will fire the next attempt itself; re-arming here would fork the chain.
    if (scheduler.active && scheduler.countdownTimer != null) return;
    if (!canReconnect()) {
      showUnavailable();
      return;
    }
    scheduler.active = true;
    armNextReconnect(reason, scheduler.generation);
  }

  return {
    scheduleAutoReconnect,
    stopAutoReconnect,
    clearTimers,
    /** True while a reconnect cycle is consuming its attempt budget. */
    isActive: () => scheduler.active,
    /** Current attempt number inside the active cycle (0 when idle). */
    attempt: () => scheduler.attempt,
  };
}
