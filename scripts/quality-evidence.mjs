import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';

function platformScenarios(platforms, steps) {
  return platforms.flatMap(platform => steps.map(step => `${platform}/${step}`));
}

export const requiredScenarios = {
  mobile_device: platformScenarios(['android', 'ios'],
    ['pair', 'permissions', 'connect', 'video', 'keyboard', 'rotation', 'background-resume', 'reconnect', 'thermal', 'teardown']),
  desktop_device: platformScenarios(['linux', 'macos', 'windows'],
    ['pair', 'connect', 'video', 'multi-monitor', 'clipboard', 'file-transfer', 'sleep-wake', 'eight-hour-soak', 'teardown']),
  accessibility: ['touch-targets', 'font-scaling', 'keyboard', 'screen-reader', 'contrast', 'reduced-motion'],
  competitor: ['setup', 'input-to-photon', 'glass-to-glass', 'frame-pacing', 'resources', 'reconnect'],
};

function checkedArtifact(record, root) {
  if (!record || typeof record.path !== 'string' || !/^[a-f0-9]{64}$/.test(record.sha256 ?? '')) return false;
  if (path.isAbsolute(record.path)) return false;
  try {
    const filename = fs.realpathSync(path.resolve(root, record.path));
    if (!filename.startsWith(`${fs.realpathSync(root)}${path.sep}`)) return false;
    const stats = fs.statSync(filename);
    if (!stats.isFile() || !stats.size) return false;
    return createHash('sha256').update(fs.readFileSync(filename)).digest('hex') === record.sha256;
  } catch { return false; }
}

/** Fail closed: a score is a conclusion, never the evidence for that conclusion. */
export function validateDeviceEvidence(evidence, { id, root, commit, now = Date.now() }) {
  if (evidence?.schema !== 2 || evidence.passed !== true || evidence.source_revision !== commit) return false;
  if (!Number.isFinite(evidence.score) || evidence.score < 0 || evidence.score > 10) return false;
  if (typeof evidence.summary !== 'string' || !evidence.summary.trim()) return false;
  if (typeof evidence.captured_at !== 'string' || !/T.*(?:Z|[+]00:00)$/.test(evidence.captured_at)) return false;
  const captured = Date.parse(evidence.captured_at);
  if (!Number.isFinite(captured) || captured > now || now - captured > 30 * 86400_000) return false;
  if (!Array.isArray(evidence.artifacts) || evidence.artifacts.length < 2 || !evidence.artifacts.every(record => checkedArtifact(record, root))) return false;
  if (!['host', 'viewer'].every(role => evidence.artifacts.some(record => record.role === role))) return false;
  if (!checkedArtifact(evidence.raw_results, root)) return false;
  if (!Array.isArray(evidence.scenarios) || !requiredScenarios[id]?.every(scenario =>
    evidence.scenarios.filter(result => result?.id === scenario).length === 1 &&
    evidence.scenarios.find(result => result?.id === scenario)?.passed === true)) return false;
  if (id === 'competitor' && (!Array.isArray(evidence.products) || !['Lumina', 'RustDesk', 'Chrome Remote Desktop'].every(product =>
    evidence.products.some(result => result?.name === product && typeof result.version === 'string' && result.version.trim())))) return false;
  return true;
}

const count = value => Number.isSafeInteger(value) && value >= 0;
const timing = (measurement, budget) => Number.isFinite(measurement) && measurement >= 0 &&
  Number.isFinite(budget) && budget > 0;

export function validLatency(report) {
  return report?.schema === 1 && count(report.samples) && report.samples > 0 &&
    timing(report.handshake_ms?.p95, report.budgets_ms?.handshake_p95) &&
    timing(report.rtt_ms?.p95, report.budgets_ms?.rtt_p95);
}

export function validReconnect(report) {
  return report?.schema === 2 && count(report.cycles) &&
    count(report.network_impairment?.dropped) && count(report.network_impairment?.delayed) &&
    ['rss_growth_bytes', 'thread_growth'].every(key =>
      count(report.resources?.[key]) && count(report.resource_budgets?.[key])) &&
    timing(report.first_decrypted_frame_ms?.p95, report.budgets_p95_ms?.first_frame) &&
    timing(report.reconnect_and_flow_ms?.p95, report.budgets_p95_ms?.full_flow);
}

export function validCodecs(report) {
  if (report?.schema !== 1 || !Array.isArray(report.results)) return false;
  const expected = new Set(['av1', 'h264', 'h265', 'vp8', 'vp9']);
  let ready = 0;
  let hardware = 0;
  for (const row of report.results) {
    if (!expected.delete(row?.codec) || typeof row.hardware_accelerated !== 'boolean') return false;
    if (row.status === 'ready') {
      if (typeof row.active_backend !== 'string' || !row.active_backend.trim()) return false;
      ready++;
      if (row.hardware_accelerated) hardware++;
    } else if (row.status !== 'unavailable' || row.hardware_accelerated || row.active_backend != null) {
      return false;
    }
  }
  return expected.size === 0 && ready === report.ready_codecs && hardware === report.hardware_codecs;
}
