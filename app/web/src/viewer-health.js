/**
 * Connection health dashboard (RTT / FPS / Bitrate / signal bars + 30-second
 * RTT sparkline) rendered once per second from the active stream/metrics state.
 */

const RTT_HISTORY_MAX = 30;

/**
 * @param {number | null | undefined} rtt
 * @returns {"" | "good" | "warn" | "bad"}
 */
export function rttTone(rtt) {
  if (rtt == null || !Number.isFinite(rtt)) return "";
  if (rtt < 50) return "good";
  if (rtt < 100) return "warn";
  return "bad";
}

/**
 * @param {number | null | undefined} rtt
 * @returns {number}
 */
export function signalLevel(rtt) {
  if (rtt == null || !Number.isFinite(rtt)) return 0;
  if (rtt < 50) return 4;
  if (rtt < 100) return 3;
  if (rtt < 150) return 2;
  if (rtt < 250) return 1;
  return 0;
}

/**
 * Create a connection health monitor controller owning all metric & timer state.
 *
 * @param {{
 *   els: {
 *     hdRtt?: HTMLElement | null,
 *     hdFps?: HTMLElement | null,
 *     hdBitrate?: HTMLElement | null,
 *     signalBars?: HTMLElement | null,
 *     rttSparkline?: HTMLCanvasElement | null,
 *     healthPanel?: HTMLElement | null,
 *   },
 *   stream: { framesPresented: number },
 *   getWebRtc: () => { selectedRouteMetrics: () => Promise<{ latencyMs: number | null, bytesReceived: number, relayed: boolean } | null> } | null,
 *   setPathChip: (label: string) => void,
 *   doc?: Document | null,
 * }} deps
 */
export function createHealthMonitor({ els, stream, getWebRtc, setPathChip, doc = typeof document !== "undefined" ? document : null }) {
  /** @type {{ fps: number | null, bitrateMbps: number | null, latencyMs: number | null }} */
  const latestMetrics = { fps: null, bitrateMbps: null, latencyMs: null };
  /** @type {Array<number | null>} */
  let rttHistory = [];
  /** @type {ReturnType<typeof setInterval> | null} */
  let healthTimer = null;

  /** @param {string} name */
  function cssVar(name) {
    return doc ? getComputedStyle(doc.documentElement).getPropertyValue(name).trim() : "";
  }

  /**
   * @param {{ fps?: number | null, bitrateMbps?: number | null, latencyMs?: number | null }} sample
   */
  function updateMetrics(sample) {
    latestMetrics.fps = sample.fps ?? null;
    latestMetrics.bitrateMbps = sample.bitrateMbps ?? null;
    latestMetrics.latencyMs = sample.latencyMs ?? null;
  }

  function renderHealthDashboard() {
    const { fps, bitrateMbps, latencyMs } = latestMetrics;
    if (els.hdRtt) {
      els.hdRtt.textContent = latencyMs != null && Number.isFinite(latencyMs)
        ? `${Math.round(latencyMs)}`
        : "—";
      const tone = rttTone(latencyMs);
      if (tone) els.hdRtt.dataset.tone = tone;
      else delete els.hdRtt.dataset.tone;
    }
    if (els.hdFps) {
      els.hdFps.textContent = fps != null && Number.isFinite(fps) ? `${Math.round(fps)}` : "—";
    }
    if (els.hdBitrate) {
      els.hdBitrate.textContent =
        bitrateMbps != null && Number.isFinite(bitrateMbps) ? `${(+bitrateMbps).toFixed(1)}` : "—";
    }
    if (els.signalBars) {
      els.signalBars.dataset.level = String(signalLevel(latencyMs));
    }
  }

  function drawSparkline() {
    const canvas = els.rttSparkline;
    if (!canvas) return;
    const ctx = canvas.getContext?.("2d");
    if (!ctx) return;
    const w = canvas.width;
    const h = canvas.height;
    ctx.clearRect(0, 0, w, h);

    const samples = rttHistory.slice();
    while (samples.length < RTT_HISTORY_MAX) samples.unshift(null);
    const known = /** @type {number[]} */ (samples.filter((s) => s != null));
    const maxRtt = Math.max(50, ...known);
    const pad = 5;
    const innerH = h - pad * 2;
    const stepX = w / (RTT_HISTORY_MAX - 1);
    /** @param {number | null} v */
    const yFor = (v) => (v == null ? null : h - pad - (Math.min(v, maxRtt) / maxRtt) * innerH);

    // Baseline.
    ctx.strokeStyle = cssVar("--border") || "rgba(127,127,127,0.3)";
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(0, h - pad);
    ctx.lineTo(w, h - pad);
    ctx.stroke();

    const accent = cssVar("--accent") || "#2f7dff";
    const pts = /** @type {Array<{ x: number, y: number }>} */ (
      samples.map((v, i) => ({ x: i * stepX, y: yFor(v) })).filter((p) => p.y != null)
    );
    if (pts.length >= 2) {
      // Area fill under the line.
      ctx.beginPath();
      ctx.moveTo(pts[0].x, h - pad);
      for (const p of pts) ctx.lineTo(p.x, p.y);
      ctx.lineTo(pts[pts.length - 1].x, h - pad);
      ctx.closePath();
      ctx.fillStyle = `${accent}33`;
      ctx.fill();

      // Line.
      ctx.beginPath();
      ctx.moveTo(pts[0].x, pts[0].y);
      for (const p of pts.slice(1)) ctx.lineTo(p.x, p.y);
      ctx.strokeStyle = accent;
      ctx.lineWidth = 1.75;
      ctx.stroke();
    }
  }

  function stop() {
    if (healthTimer != null) clearInterval(healthTimer);
    healthTimer = null;
    rttHistory = [];
    Object.assign(latestMetrics, { fps: null, bitrateMbps: null, latencyMs: null });
    renderHealthDashboard();
  }

  function start() {
    if (healthTimer != null) return;
    let lastTick = performance.now();
    let lastFrames = stream.framesPresented;
    /** @type {number | null} */
    let lastBytes = null;
    let sampling = false;
    healthTimer = setInterval(async () => {
      const now = performance.now();
      const intervalMs = now - lastTick;
      const viewer = getWebRtc();
      const timer = healthTimer;
      if (sampling) return;
      sampling = true;
      try {
        const path = await viewer?.selectedRouteMetrics();
        if (timer !== healthTimer || getWebRtc() !== viewer) return;
        latestMetrics.fps = (stream.framesPresented - lastFrames) * 1000 / intervalMs;
        lastFrames = stream.framesPresented;
        lastTick = now;
        if (path) {
          latestMetrics.latencyMs = path.latencyMs;
          latestMetrics.bitrateMbps = lastBytes == null ? null : Math.max(0, path.bytesReceived - lastBytes) * 8 / (intervalMs * 1000);
          lastBytes = path.bytesReceived;
          setPathChip(path.relayed ? "TURN · FS" : "Peer to peer · FS");
        }
        renderHealthDashboard();
        const rtt = latestMetrics.latencyMs;
        rttHistory.push(rtt != null && Number.isFinite(rtt) ? rtt : null);
        if (rttHistory.length > RTT_HISTORY_MAX) rttHistory.shift();
        if (!els.healthPanel?.hidden) drawSparkline();
      } finally {
        sampling = false;
      }
    }, 1000);
  }

  return {
    latestMetrics,
    updateMetrics,
    renderHealthDashboard,
    drawSparkline,
    start,
    stop,
  };
}
