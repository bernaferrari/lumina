/** Touch intent is recognized before a mouse press is sent to the remote. */
export function createTouchInput({ moveTo, moveBy, press, release, scroll, zoom,
  now = () => performance.now(), schedule = setTimeout, unschedule = clearTimeout,
  scheduleSample = fn => globalThis.requestAnimationFrame ? requestAnimationFrame(fn) : setTimeout(fn, 16),
  cancelSample = id => globalThis.cancelAnimationFrame ? cancelAnimationFrame(id) : clearTimeout(id) }) {
  const points = new Map();
  let pendingSample = null;
  let mode = "direct", drag = false, timer = null, origin = null;
  let moved = false, pressed = false, held = false, multi = null, suppressTap = false;
  const distance = (a, b) => Math.hypot(a.x - b.x, a.y - b.y);
  const centroid = (a, b) => ({ x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 });
  function stopTimer() { if (timer !== null) unschedule(timer); timer = null; }
  function lift() { if (pressed) release(); pressed = false; }
  function click(button) { press(button); release(); }
  function cancel() {
    if (pendingSample !== null) cancelSample(pendingSample);
    pendingSample = null;
    stopTimer(); lift(); points.clear(); origin = null; multi = null; suppressTap = false;
  }
  function down(id, x, y) {
    points.set(id, { x, y });
    if (points.size === 1) {
      origin = { x, y, time: now() }; moved = held = suppressTap = false;
      if (drag) {
        if (mode === "direct") moveTo(x, y);
        press(0); pressed = true;
      } else {
        timer = schedule(() => {
          timer = null;
          if (points.size !== 1 || moved) return;
          if (mode === "direct") moveTo(x, y);
          click(1); held = true;
        }, 500);
      }
    } else {
      stopTimer(); lift();
      if (points.size === 2) {
        const [a, b] = points.values();
        multi = { center: centroid(a, b), distance: distance(a, b), intent: null, time: now(), moved: false };
      } else { multi = null; suppressTap = true; }
    }
  }
  function applyMultiSample() {
    if (!multi || points.size !== 2) return;
    const [a, b] = points.values(), center = centroid(a, b), span = distance(a, b);
    if (!multi.intent) {
      if (Math.abs(span - multi.distance) > 8) multi.intent = "zoom";
      else if (distance(center, multi.center) > 6) multi.intent = "scroll";
    }
    if (multi.intent) {
      multi.moved = true;
      if (multi.intent === "zoom") zoom(center.x, center.y, span / Math.max(1, multi.distance), center.x - multi.center.x, center.y - multi.center.y);
      else scroll(multi.center.x - center.x, multi.center.y - center.y);
      multi.center = center; multi.distance = span;
    }
  }
  function move(id, x, y) {
    const before = points.get(id);
    if (!before) return;
    points.set(id, { x, y });
    if (points.size === 2 && multi) {
      if (pendingSample === null) {
        pendingSample = scheduleSample(() => {
          pendingSample = null;
          applyMultiSample();
        });
      }
      return;
    }
    if (points.size !== 1 || multi || suppressTap || held) return;
    moved ||= distance(origin, { x, y }) > 8;
    if (!moved && !drag) return;
    stopTimer();
    if (mode === "trackpad") {
      moveBy(x - before.x, y - before.y);
    } else {
      if (!pressed) { moveTo(origin.x, origin.y); press(0); pressed = true; }
      moveTo(x, y);
    }
  }
  function up(id) {
    const point = points.get(id);
    if (!point) return;
    stopTimer();
    if (multi && points.size === 2) {
      if (pendingSample !== null) {
        cancelSample(pendingSample);
        pendingSample = null;
        applyMultiSample();
      }
      if (!multi.moved && now() - multi.time < 350 && !suppressTap) {
        if (mode === "direct") moveTo(multi.center.x, multi.center.y);
        click(1);
      }
      suppressTap = true;
    } else if (points.size === 1 && !suppressTap && !multi && !moved && !held && !drag) {
      if (mode === "direct") moveTo(point.x, point.y);
      click(0);
    }
    lift(); points.delete(id);
    if (!points.size) { origin = null; multi = null; suppressTap = false; }
  }
  return {
    down, move, up, cancel,
    setMode(value) { cancel(); mode = value === "trackpad" ? "trackpad" : "direct"; },
    setDrag(value) { cancel(); drag = Boolean(value); },
  };
}
