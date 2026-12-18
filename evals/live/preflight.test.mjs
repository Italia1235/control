import test from 'node:test';
import assert from 'node:assert/strict';
import { evaluatePreflight } from './preflight.mjs';

const NOW = Date.parse('2026-12-15T10:00:00Z');
const report = (limits) => ({ sources: [{ source: 'omp', limits }, { source: 'agy', error: 'not installed' }] });
const ok = { group: 'anthropic', label: '5h', remaining_pct: 40, status: 'ok', resets_at: null };
const evaluate = (models, rep, marks = {}) => evaluatePreflight({ models, report: rep, marks, now: NOW });

test('exhausted provider window blocks the model with window and reset time', () => {
  const result = evaluate([{ role: 'assistant', model: 'anthropic/claude-x' }],
    report([{ group: 'anthropic', label: 'Weekly', remaining_pct: 0, status: 'exhausted', resets_at: '2026-12-16T00:00:00.000Z' }, ok]));
  assert.equal(result.blocked.length, 1);
  assert.deepEqual(result.blocked[0], { role: 'assistant', model: 'anthropic/claude-x', reason: 'window', window: 'Weekly', until: '2026-12-16T00:00:00.000Z' });
  assert.deepEqual(result.warnings, []);
});

test('limited status blocks even when the percentage is unknown; other providers are unaffected', () => {
  const lim = [{ group: 'openai-codex', label: '5h', remaining_pct: null, status: 'limited', resets_at: null }];
  assert.equal(evaluate([{ role: 'user', model: 'openai-codex/gpt-x' }], report(lim)).blocked.length, 1);
  assert.equal(evaluate([{ role: 'user', model: 'anthropic/claude-x' }], report(lim)).blocked.length, 0);
});

test('model marked limited until a future time is blocked; an expired mark is not', () => {
  const rep = report([ok]);
  const future = evaluate([{ role: 'assistant', model: 'anthropic/claude-x' }], rep, { 'anthropic/claude-x': { until: '2026-12-15T12:00:00.000Z' } });
  assert.deepEqual(future.blocked.map(b => [b.reason, b.until]), [['marked', '2026-12-15T12:00:00.000Z']]);
  const past = evaluate([{ role: 'assistant', model: 'anthropic/claude-x' }], rep, { 'anthropic/claude-x': '2026-12-15T09:00:00.000Z' });
  assert.equal(past.blocked.length, 0);
});

test('unavailable quota source only warns; the marks still apply', () => {
  const rep = { sources: [{ source: 'omp', error: 'timeout' }] };
  const result = evaluate([{ role: 'assistant', model: 'anthropic/claude-x' }], rep);
  assert.equal(result.blocked.length, 0);
  assert.match(result.warnings.join('\n'), /timeout/u);
  assert.equal(evaluate([{ role: 'assistant', model: 'anthropic/claude-x' }], null, { 'anthropic/claude-x': { until: '2026-12-15T12:00:00Z' } }).blocked.length, 1);
  assert.equal(evaluate([{ role: 'assistant', model: 'anthropic/claude-x' }], null).warnings.length, 1);
});

test('default and human models are unchecked with a warning, healthy models pass silently', () => {
  const result = evaluate([{ role: 'assistant', model: null }, { role: 'user', model: 'human' }, { role: 'user', model: 'anthropic/claude-x' }], report([ok]));
  assert.deepEqual(result.blocked, []);
  assert.equal(result.warnings.length, 1);
  assert.match(result.warnings[0], /по умолчанию/u);
});
