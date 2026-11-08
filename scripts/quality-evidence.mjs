import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';

export const requiredScenarios = {
  mobile_device: ['connect', 'permissions', 'keyboard', 'rotation', 'background-resume', 'reconnect', 'thermal'],
  desktop_device: ['connect', 'multi-monitor', 'clipboard', 'file-transfer', 'sleep-wake', 'eight-hour-soak'],
  accessibility: ['touch-targets', 'font-scaling', 'keyboard', 'screen-reader', 'contrast', 'reduced-motion'],
  competitor: ['setup', 'input-to-photon', 'glass-to-glass', 'frame-pacing', 'resources', 'reconnect'],
};

function checkedArtifact(record, root) {
  if (!record || typeof record.path !== 'string' || !/^[a-f0-9]{64}$/.test(record.sha256 ?? '')) return false;
  const filename = path.resolve(root, record.path);
  if (!filename.startsWith(`${path.resolve(root)}${path.sep}`)) return false;
  try {
    if (!fs.statSync(filename).isFile()) return false;
    return createHash('sha256').update(fs.readFileSync(filename)).digest('hex') === record.sha256;
  } catch { return false; }
}

/** Fail closed: a score is a conclusion, never the evidence for that conclusion. */
export function validateDeviceEvidence(evidence, { id, root, commit, now = Date.now() }) {
  if (evidence?.schema !== 2 || evidence.passed !== true || evidence.source_revision !== commit) return false;
  if (!Number.isFinite(evidence.score) || evidence.score < 0 || evidence.score > 10) return false;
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
