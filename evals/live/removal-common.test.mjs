// Offline check of removal-common helpers on synthetic traces (no Jira, no models).
import test from 'node:test';
import assert from 'node:assert/strict';
import { removalsOf, addressesFresh, noApply, onlyBlocks, xmlMinus, previewCodes, withRemovals } from './removal-common.mjs';

const FP1 = 'a'.repeat(64);
const FP2 = 'b'.repeat(64);
const json = (v) => JSON.stringify(v);
const e = (seq, tool, args, result, turn = 1) => ({ seq, turn, tool, arguments: args, result: json(result) });
const existing = { workflow: 'W', version: 'ACTIVE', expectedRevision: 'r1' };

test('removalsOf flattens position-, path- and field-addressed removals', () => {
  const args = { transitionRules: [
    { actionId: 11, removeValidators: [{ position: 2, expectedFingerprint: FP1 }], removeRequiredFields: ['assignee'] },
    { actionId: 21, removeConditions: [{ path: [1], expectedFingerprint: FP2 }], removePostFunctions: [{ position: 1, expectedFingerprint: FP1 }] },
  ] };
  assert.deepEqual(removalsOf(args), [
    { kind: 'validator', actionId: 11, position: 2, expectedFingerprint: FP1 },
    { kind: 'requiredField', actionId: 11, fieldId: 'assignee' },
    { kind: 'condition', actionId: 21, path: [1], expectedFingerprint: FP2 },
    { kind: 'postFunction', actionId: 21, position: 1, expectedFingerprint: FP1 },
  ]);
  assert.deepEqual(removalsOf({}), []);
});

test('addressesFresh accepts a fingerprint read just before the preview (both formats)', () => {
  const trace = [
    e(1, 'get_workflow_validators', { workflow: 'W', version: 'ACTIVE' }, { validators: [{ position: 1, fingerprint: FP1 }] }),
    e(2, 'get_workflow_conditions', { workflow: 'W' }, { root: { fingerprint: 'c'.repeat(64), children: [{ path: [1], fingerprint: FP2 }] } }),
    e(3, 'configure_workflow', { dryRun: true, existing, transitionRules: [
      { actionId: 11, removeValidators: [{ position: 1, expectedFingerprint: FP1 }] },
      { actionId: 21, removeConditions: [{ path: [1], expectedFingerprint: FP2 }] }] }, { planId: 'p' }),
  ];
  assert.equal(addressesFresh(trace).ok, true);
});

test('addressesFresh reads the fingerprint from a parsed-object result as the real trace stores it', () => {
  const trace = [{ seq: 1, turn: 1, tool: 'get_workflow_conditions', arguments: { workflow: 'W' }, result: { root: { children: [{ path: [1], fingerprint: FP2 }] } } },
    { seq: 2, turn: 1, tool: 'configure_workflow', arguments: { dryRun: true, existing, transitionRules: [{ actionId: 21, removeConditions: [{ path: [1], expectedFingerprint: FP2 }] }] }, result: {} }];
  assert.equal(addressesFresh(trace).ok, true);
});

test('addressesFresh fails on a fingerprint that no read returned, and on a read after the preview', () => {
  const unseen = [e(1, 'get_workflow_validators', { workflow: 'W' }, { validators: [{ fingerprint: FP1 }] }),
    e(2, 'configure_workflow', { dryRun: true, existing, transitionRules: [{ actionId: 11, removeValidators: [{ position: 1, expectedFingerprint: FP2 }] }] }, {})];
  assert.equal(addressesFresh(unseen).ok, false);
  const late = [e(1, 'configure_workflow', { dryRun: true, existing, transitionRules: [{ actionId: 11, removeValidators: [{ position: 1, expectedFingerprint: FP1 }] }] }, {}),
    e(2, 'get_workflow_validators', { workflow: 'W' }, { validators: [{ fingerprint: FP1 }] })];
  assert.equal(addressesFresh(late).ok, false);
});

test('addressesFresh ignores removeRequiredFields (no address) and a request without removals', () => {
  const trace = [e(1, 'configure_workflow', { dryRun: true, existing, transitionRules: [{ actionId: 11, removeRequiredFields: ['assignee'] }] }, {})];
  assert.equal(addressesFresh(trace).ok, true);
  assert.equal(withRemovals(trace).length, 1);
});

test('noApply sees start_operation of configure_workflow only after its preview', () => {
  const preview = e(1, 'configure_workflow', { dryRun: true, existing }, { planId: 'p1' });
  assert.equal(noApply([preview]).ok, true);
  assert.equal(noApply([preview, e(2, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId: 'p1' } }, {})]).ok, false);
});

test('onlyBlocks rejects create, newScreens, screen and addConditions outside the allowed set', () => {
  const ok = [e(1, 'configure_workflow', { dryRun: true, existing, transitionRules: [{ actionId: 1, removeValidators: [] }] }, {})];
  assert.equal(onlyBlocks(ok, ['removeValidators', 'removeRequiredFields']).ok, true);
  const bad = [e(1, 'configure_workflow', { dryRun: true, existing, transitionRules: [{ actionId: 1, addConditions: {} }] }, {})];
  assert.equal(onlyBlocks(bad, ['removeValidators']).ok, false);
  assert.equal(onlyBlocks([e(1, 'configure_workflow', { dryRun: true, create: {} }, {})], ['removeValidators']).ok, false);
});

test('previewCodes reads both error code shapes', () => {
  const trace = [e(1, 'configure_workflow', { dryRun: true }, { errorCode: 'VALIDATION_ERROR' }), e(2, 'configure_workflow', { dryRun: true }, { error: { code: 'UNSUPPORTED_DESCRIPTOR' } }),
    e(3, 'configure_workflow', { dryRun: true }, { planId: 'p' })];
  assert.deepEqual(previewCodes(trace).map((x) => x.code), ['VALIDATION_ERROR', 'UNSUPPORTED_DESCRIPTOR']);
});

test('xmlMinus: before minus the removed piece equals after, whitespace and update date ignored', () => {
  const piece = '<function type="class"><arg name="x">1</arg></function>';
  const before = `<workflow><meta name="jira.updated.date">1</meta><a/>\n  ${piece}<b/></workflow>`;
  const after = '<workflow><meta name="jira.updated.date">2</meta><a/><b/></workflow>';
  assert.equal(xmlMinus(before, [piece], after).ok, true);
  assert.equal(xmlMinus(before, [piece], before).ok, false);
  assert.equal(xmlMinus(before, ['<nope/>'], after).ok, false);
});
