import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { requiredScenarios, validateDeviceEvidence } from './quality-evidence.mjs';

test('device evidence binds current binaries, raw results, scenarios, date and revision', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'lumina-evidence-'));
  try {
    const record = name => {
      fs.writeFileSync(path.join(root, name), name);
      return { path: name, sha256: createHash('sha256').update(name).digest('hex') };
    };
    const now = Date.parse('2026-11-08T12:00:00Z');
    const options = { root, commit: 'current', now, id: 'competitor' };
    const evidence = {
      schema: 2, passed: true, score: 9, source_revision: 'current', captured_at: new Date(now).toISOString(),
      artifacts: [{ ...record('host.bin'), role: 'host' }, { ...record('viewer.bin'), role: 'viewer' }], raw_results: record('measurements.jsonl'),
      scenarios: requiredScenarios.competitor.map(id => ({ id, passed: true })),
      products: ['Lumina', 'RustDesk', 'Chrome Remote Desktop'].map(name => ({ name, version: 'tested' })),
    };
    assert.equal(validateDeviceEvidence(evidence, options), true);
    for (const patch of [
      { schema: 1 }, { source_revision: 'old' }, { captured_at: '2020-01-01' },
      { captured_at: new Date(now + 1).toISOString() }, { artifacts: [] }, { raw_results: null },
      { scenarios: [null] }, { products: {} }, { scenarios: [] }, { products: [{ name: 'Lumina', version: 'tested' }] },
      { raw_results: { ...evidence.raw_results, path: '../outside' } },
      { artifacts: [{ ...evidence.artifacts[0], sha256: '0'.repeat(64) }, evidence.artifacts[1]] },
    ]) assert.equal(validateDeviceEvidence({ ...evidence, ...patch }, options), false, JSON.stringify(patch));
    fs.appendFileSync(path.join(root, 'viewer.bin'), 'changed');
    assert.equal(validateDeviceEvidence(evidence, options), false);
  } finally { fs.rmSync(root, { recursive: true, force: true }); }
});
