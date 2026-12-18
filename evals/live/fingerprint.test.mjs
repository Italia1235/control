import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { classifyOutcome, computeFingerprint, decideRepeat, lastRun, writeRunRecord } from './fingerprint.mjs';

async function fixture() {
  const root = await mkdtemp(path.join(tmpdir(), 'control-fingerprint-'));
  const live = path.join(root, 'live'), scenario = path.join(live, 'scenarios', 's1');
  await mkdir(path.join(scenario, 'runs', 'old'), { recursive: true });
  await writeFile(path.join(scenario, 'scenario.md'), 'text');
  await writeFile(path.join(live, 'run.mjs'), 'a');
  await writeFile(path.join(live, 'run.test.mjs'), 'tests are not inputs');
  const input = () => ({ scenarioDirectory: scenario, liveDirectory: live, pluginVersion: '1', tools: [{ name: 't' }], instructions: 'i',
    models: { assistant: 'a/b', user: null }, maxTurns: 15, thinking: null });
  return { root, live, scenario, input, runs: path.join(root, 'runs') };
}

test('fingerprint changes with scenario, runner source, plugin, tools, instructions, models and turns; not with runs or tests', async () => {
  const f = await fixture();
  try {
    const base = await computeFingerprint(f.input());
    await writeFile(path.join(f.scenario, 'runs', 'old', 'x.json'), '{}');
    await writeFile(path.join(f.live, 'run.test.mjs'), 'changed');
    assert.equal(await computeFingerprint(f.input()), base);
    for (const patch of [{ pluginVersion: '2' }, { tools: [{ name: 'u' }] }, { instructions: 'j' }, { models: { assistant: 'a/c', user: null } }, { maxTurns: 3 }, { thinking: 'high' }]) {
      assert.notEqual(await computeFingerprint({ ...f.input(), ...patch }), base, JSON.stringify(patch));
    }
    await writeFile(path.join(f.live, 'run.mjs'), 'b');
    assert.notEqual(await computeFingerprint(f.input()), base);
    await writeFile(path.join(f.live, 'run.mjs'), 'a');
    await writeFile(path.join(f.scenario, 'scenario.md'), 'new text');
    assert.notEqual(await computeFingerprint(f.input()), base);
  } finally { await rm(f.root, { recursive: true, force: true }); }
});

test('only a verdict of the latest run with the same fingerprint blocks a repeat', async () => {
  const f = await fixture();
  try {
    const record = async (stamp, fingerprint, outcome, extra) => writeRunRecord(path.join(f.runs, stamp), { stamp, fingerprint, outcome, ...extra });
    assert.equal(decideRepeat(await lastRun(f.runs), 'F').blocked, false);
    await record('2026-01-01', 'F', 'verdict-pass');
    const blocked = decideRepeat(await lastRun(f.runs), 'F', { rerun: null });
    assert.equal(decideRepeat(await lastRun(f.runs), 'OTHER').blocked, false);
    assert.equal(blocked.blocked, true);
    assert.match(blocked.message, /нет изменений после прогона 2026-01-01/u);
    assert.doesNotMatch(blocked.message, /--regrade/u);
    await record('2026-01-02', 'F', 'verdict-fail');
    const failed = decideRepeat(await lastRun(f.runs), 'F');
    assert.match(failed.message, /нет изменений после прогона 2026-01-02/u);
    assert.match(failed.message, /--regrade/u);
    for (const outcome of ['environment-error', 'setup-error', 'incomplete']) {
      await record('2026-01-03', 'F', outcome);
      assert.equal(decideRepeat(await lastRun(f.runs), 'F').blocked, false, outcome);
    }
    await record('2026-01-04', 'F', 'verdict-fail');
    assert.equal(decideRepeat(await lastRun(f.runs), 'F', { rerun: 'причина' }).blocked, false);
  } finally { await rm(f.root, { recursive: true, force: true }); }
});

test('lastRun ignores runs without a readable record', async () => {
  const f = await fixture();
  try {
    await mkdir(path.join(f.runs, '2026-01-09'), { recursive: true });
    await writeFile(path.join(f.runs, '2026-01-09', 'run.json'), '{broken');
    await mkdir(path.join(f.runs, '2026-01-10'), { recursive: true });
    assert.equal(await lastRun(f.runs), null);
  } finally { await rm(f.root, { recursive: true, force: true }); }
});

test('classifyOutcome separates provider/infrastructure errors from verdicts', () => {
  for (const text of ['HTTP 429 Too Many Requests', 'usage_limit_reached', 'Provider requested 90000ms wait, exceeds retry.maxDelayMs', 'Codex is at capacity', 'connect ECONNREFUSED 127.0.0.1:2990', 'Not logged in']) {
    assert.equal(classifyOutcome({ error: text, passed: false }), 'environment-error', text);
  }
  assert.equal(classifyOutcome({ error: 'assistant returned nothing', passed: false }), 'verdict-fail');
  assert.equal(classifyOutcome({ error: null, passed: true }), 'verdict-pass');
  assert.equal(classifyOutcome({ error: null, passed: false }), 'verdict-fail');
  assert.equal(classifyOutcome({ setupError: 'Unknown tool: list_screens' }), 'setup-error');
});
