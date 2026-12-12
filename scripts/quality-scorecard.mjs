#!/usr/bin/env node

import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { execFileSync } from 'node:child_process';
import { validateDeviceEvidence, validLatency, validReconnect, validCodecs } from './quality-evidence.mjs';

const root = path.resolve(import.meta.dirname, '..');
const qualityDir = path.join(root, 'build', 'quality');
const output = process.env.OUT_JSON || path.join(qualityDir, 'scorecard.json');
const requireDeviceEvidence = process.env.REQUIRE_DEVICE_EVIDENCE === '1';
const currentCommit = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim();

function readJson(relativePath) {
  const filename = path.join(qualityDir, relativePath);
  if (!fs.existsSync(filename)) return null;
  try {
    return JSON.parse(fs.readFileSync(filename, 'utf8'));
  } catch (error) {
    return { _invalid: error.message };
  }
}

function boundedScore(value) {
  return Math.round(Math.max(0, Math.min(10, value)) * 10) / 10;
}

function budgetScore(ratio) {
  if (!Number.isFinite(ratio) || ratio < 0) return 0;
  if (ratio <= 0.5) return 10;
  if (ratio <= 0.75) return 9.5;
  if (ratio <= 1) return 9;
  return boundedScore(9 / ratio);
}

function area(id, label, score, status, evidence, note) {
  return { id, label, score, status, evidence, note };
}

const areas = [];
const cleanTree = !execFileSync('git', ['status', '--porcelain'], { cwd: root, encoding: 'utf8' }).trim();
const engineering = readJson('engineering-gates.json');
areas.push(cleanTree && engineering?.passed === true && engineering?.tree_state === 'clean' && engineering?.commit === currentCommit
  ? area('engineering', 'Correctness, security, and test gates', 10, 'verified', 'engineering-gates.json', 'Full repository gate passed for the recorded commit.')
  : area('engineering', 'Correctness, security, and test gates', null, 'unverified', null, 'Run scripts/quality-9.sh from a clean committed tree to record the full gate.'));

const latency = readJson('latency.json');
if (validLatency(latency)) {
  const handshakeRatio = latency.handshake_ms?.p95 / latency.budgets_ms?.handshake_p95;
  const rttRatio = latency.rtt_ms?.p95 / latency.budgets_ms?.rtt_p95;
  const score = budgetScore(Math.max(handshakeRatio, rttRatio));
  areas.push(area('latency', 'Transport latency', score, Math.max(handshakeRatio, rttRatio) <= 1 ? 'verified' : 'failed', 'latency.json', 'Release-mode authenticated QUIC loopback p95 budgets.'));
} else {
  areas.push(area('latency', 'Transport latency', null, 'unverified', null, 'Run scripts/latency-bakeoff.sh.'));
}

const reconnect = readJson('reconnect.json');
if (validReconnect(reconnect)) {
  const enoughCycles = reconnect.cycles >= 30;
  const impaired = reconnect.network_impairment?.dropped > 0 && reconnect.network_impairment?.delayed > 0;
  const boundedResources = reconnect.resources?.rss_growth_bytes <= reconnect.resource_budgets?.rss_growth_bytes
    && reconnect.resources?.thread_growth <= reconnect.resource_budgets?.thread_growth;
  const firstFrameRatio = reconnect.first_decrypted_frame_ms?.p95 / reconnect.budgets_p95_ms?.first_frame;
  const fullFlowRatio = reconnect.reconnect_and_flow_ms?.p95 / reconnect.budgets_p95_ms?.full_flow;
  const score = enoughCycles && impaired && boundedResources
    ? budgetScore(Math.max(firstFrameRatio, fullFlowRatio))
    : null;
  const note = !enoughCycles
    ? `Only ${reconnect.cycles} cycles recorded; at least 30 are required.`
    : !impaired
      ? 'No datagram loss/reordering evidence was recorded.'
      : !boundedResources
        ? 'Process growth exceeded the reconnect-soak resource budget.'
        : 'Fresh authenticated sessions under deterministic loss/reordering, encrypted bidirectional flow, and measured bounded teardown.';
  areas.push(area('resilience', 'Reconnect and bidirectional-flow resilience', score, score === null ? 'unverified' : Math.max(firstFrameRatio, fullFlowRatio) <= 1 ? 'verified' : 'failed', 'reconnect.json', note));
} else {
  areas.push(area('resilience', 'Reconnect and bidirectional-flow resilience', null, 'unverified', null, 'Run scripts/reconnect-soak.sh with at least 30 cycles.'));
}

const codecs = readJson('codecs.json');
if (validCodecs(codecs)) {
  const allReady = codecs.ready_codecs === codecs.results?.length;
  const score = allReady && codecs.hardware_codecs >= 2 ? 9.5
    : codecs.ready_codecs >= 3 && codecs.hardware_codecs >= 1 ? 9
      : codecs.ready_codecs >= 1 ? 7.5 : 0;
  areas.push(area('codecs', 'Runtime codec readiness', score, score >= 9 ? 'verified' : 'failed', 'codecs.json', `${codecs.ready_codecs}/${codecs.results?.length ?? 0} codecs ready; ${codecs.hardware_codecs} hardware-accelerated on this machine.`));
} else {
  areas.push(area('codecs', 'Runtime codec readiness', null, 'unverified', null, 'Run scripts/codec-readiness.sh.'));
}

const diagnostics = readJson('support-bundle.json');
areas.push(diagnostics?.status === 'ready' && diagnostics?.privacy_model === 'explicit_allowlist'
  ? area('diagnostics', 'Privacy-safe diagnostics', 9.5, 'verified', 'support-bundle.json', 'Allowlist-only bundle with sensitive categories explicitly excluded.')
  : area('diagnostics', 'Privacy-safe diagnostics', null, 'unverified', null, 'Run scripts/support-bundle.sh.'));

for (const [id, label, filename] of [
  ['mobile_device', 'Mobile device experience', 'device/mobile.json'],
  ['desktop_device', 'Desktop device experience', 'device/desktop.json'],
  ['accessibility', 'Touch, keyboard, and screen-reader accessibility', 'device/accessibility.json'],
  ['competitor', 'RustDesk/Chrome Remote Desktop controlled bakeoff', 'device/competitor.json'],
]) {
  const evidence = readJson(filename);
  const verified = validateDeviceEvidence(evidence, { id, root, commit: currentCommit });
  areas.push(verified
    ? area(id, label, boundedScore(evidence.score), evidence.score >= 8.5 ? 'verified' : 'failed', filename, evidence.summary || 'Physical-device evidence supplied.')
    : area(id, label, null, 'unverified', null, 'Requires current schema-2 device evidence, matching artifact and raw-result hashes, and all required scenarios.'));
}

const verified = areas.filter((entry) => entry.status === 'verified' && Number.isFinite(entry.score));
const verifiedAverage = verified.length
  ? boundedScore(verified.reduce((sum, entry) => sum + entry.score, 0) / verified.length)
  : null;
const allAreasVerified = verified.length === areas.length && areas.every((entry) => entry.status === 'verified');
const nineEverywhere = allAreasVerified && areas.every((entry) => entry.score >= 8.5);
const report = {
  schema: 1,
  generated_at: new Date().toISOString(),
  threshold: 8.5,
  verified_average: verifiedAverage,
  verified_areas: verified.length,
  total_areas: areas.length,
  all_areas_verified: allAreasVerified,
  nine_everywhere: nineEverywhere,
  claim: nineEverywhere ? 'Evidence supports an 8.5+/10 rating in every required area.' : 'A 9/10-everywhere claim is not yet supported by complete evidence.',
  areas,
};

fs.mkdirSync(path.dirname(output), { recursive: true });
fs.writeFileSync(output, `${JSON.stringify(report, null, 2)}\n`);
console.log(`quality-scorecard — ${verified.length}/${areas.length} areas verified, average=${verifiedAverage ?? 'unscored'}`);
console.log(report.claim);
console.log(`output — ${output}`);

if (requireDeviceEvidence && !nineEverywhere) process.exitCode = 1;
