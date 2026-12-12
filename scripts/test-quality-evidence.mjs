import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { requiredScenarios, validateDeviceEvidence, validLatency, validReconnect, validCodecs } from './quality-evidence.mjs';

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
      schema: 2, passed: true, score: 9, summary: 'Controlled device comparison', source_revision: 'current', captured_at: new Date(now).toISOString(),
      artifacts: [{ ...record('host.bin'), role: 'host' }, { ...record('viewer.bin'), role: 'viewer' }], raw_results: record('measurements.jsonl'),
      scenarios: requiredScenarios.competitor.map(id => ({ id, passed: true })),
      products: ['Lumina', 'RustDesk', 'Chrome Remote Desktop'].map(name => ({ name, version: 'tested' })),
    };
    assert.equal(validateDeviceEvidence(evidence, options), true);
    for (const [id, missing] of [['mobile_device', 'ios/rotation'], ['desktop_device', 'windows/teardown']]) {
      const scenarios = requiredScenarios[id].map(id => ({ id, passed: true }));
      const validation = { ...options, id };
      assert.ok(validateDeviceEvidence({ ...evidence, scenarios }, validation));
      const incomplete = scenarios.filter(row => row.id !== missing);
      assert.equal(validateDeviceEvidence({ ...evidence, scenarios: incomplete }, validation), false);
    }
    for (const patch of [
      { summary: '  ' }, { captured_at: '2026-11-08T01:00:00' },
      { raw_results: { ...evidence.raw_results, path: path.join(root, evidence.raw_results.path) } },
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

test('measurements must be numeric, complete and evaluated against positive budgets', () => {
  const latency = { schema: 1, samples: 50, handshake_ms: { p95: 5 }, rtt_ms: { p95: 1 },
    budgets_ms: { handshake_p95: 75, rtt_p95: 10 } };
  const reconnect = { schema: 2, cycles: 30, network_impairment: { dropped: 1, delayed: 2 },
    resources: { rss_growth_bytes: 0, thread_growth: 0 }, resource_budgets: { rss_growth_bytes: 512, thread_growth: 1 },
    first_decrypted_frame_ms: { p95: 10 }, reconnect_and_flow_ms: { p95: 20 },
    budgets_p95_ms: { first_frame: 100, full_flow: 200 } };
  assert.ok(validLatency(latency));
  assert.ok(validReconnect(reconnect));
  for (const invalid of [null, false, '0', -1, NaN, Infinity, undefined]) {
    assert.equal(validLatency({ ...latency, rtt_ms: { p95: invalid } }), false);
    assert.equal(validReconnect({ ...reconnect, first_decrypted_frame_ms: { p95: invalid } }), false);
    assert.equal(validReconnect({ ...reconnect, resources: { rss_growth_bytes: 0, thread_growth: invalid } }), false);
  }
  assert.equal(validLatency({ ...latency, budgets_ms: { handshake_p95: 0, rtt_p95: 10 } }), false);
});

test('codec totals must match the complete probe, with one result per codec', () => {
  const results = ['av1', 'h264', 'h265', 'vp8', 'vp9'].map(codec =>
    ({ codec, status: 'ready', active_backend: 'fixture', hardware_accelerated: true }));
  const report = { schema: 1, results, ready_codecs: 5, hardware_codecs: 5 };
  assert.ok(validCodecs(report));
  assert.equal(validCodecs({ ...report, results: [], ready_codecs: 0, hardware_codecs: 2 }), false);
  assert.equal(validCodecs({ ...report, hardware_codecs: 4 }), false);
  assert.equal(validCodecs({ ...report, results: [...results.slice(0, 4), results[0]] }), false);
  assert.equal(validCodecs({ ...report, results: [null] }), false);
});
