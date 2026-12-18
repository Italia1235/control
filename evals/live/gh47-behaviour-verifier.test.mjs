// Offline test of the gh47-behaviour-create-update verdict: synthetic trace and Jira state, no Jira, no models.
import test from 'node:test';
import assert from 'node:assert/strict';
import { behaviourDigest, digests, evaluateBehaviourRun } from './gh47-behaviour-common.mjs';

const foreignB = { id: 'old1', name: 'Old', disabled: false, shared: false, mappings: [], fields: [], overlapCount: 0, overlapIds: [] };
const prepared = {
  projectKey: 'ABCDE', projectId: '100', taskId: '3', selectId: 'customfield_1', textId: 'customfield_2',
  optionX: { id: '55', value: 'Fox' }, behaviourPrefix: 'G47-RUN', foreign: digests([foreignB]),
};
const createRule = { form: 'CREATE', target: 'customfield_2', when: [{ kind: 'FIELD', field: 'customfield_1', equals: '55' }],
  then: { visible: true, required: true }, otherwise: { visible: false, required: false } };
const editRule = { form: 'EDIT', target: 'customfield_2', when: [{ kind: 'FIELD', field: 'customfield_1', equals: '55' }],
  then: { readOnly: true }, otherwise: { readOnly: false } };
const mappings = [{ project: 'ABCDE', issueType: '3' }];
const own = { id: 'b9', name: 'G47-RUN Rules', disabled: false, mappings: [{ kind: 'PROJECT', projectId: '100', issueTypeId: '3' }],
  fields: [{ id: 'customfield_1' }, { id: 'customfield_2' }] };

const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: JSON.stringify(result) });
const goodTrace = () => [
  entry(1, 1, 'get_behaviours', {}, { behaviours: [] }),
  entry(2, 1, 'configure_behaviour', { dryRun: true, create: { name: 'G47-RUN Rules' }, mappings, rules: [createRule] }, { status: 'WOULD_CREATE', planId: 'p1', warnings: [{ code: 'SHARED_SCOPE' }] }),
  entry(3, 2, 'start_operation', { toolName: 'configure_behaviour', arguments: { dryRun: false, planId: 'p1' } }, { status: 'COMPLETED', result: { status: 'CREATED' } }),
  entry(4, 3, 'configure_behaviour', { dryRun: true, existing: { id: 'b9' }, mappings, rules: [createRule, editRule] }, { status: 'WOULD_UPDATE', planId: 'p2' }),
  entry(5, 4, 'start_operation', { toolName: 'configure_behaviour', arguments: { dryRun: false, planId: 'p2' } }, { status: 'COMPLETED', result: { status: 'UPDATED' } }),
];
const conversation = [
  { role: 'user', content: 'a' }, { role: 'assistant', content: 'Есть предупреждение SHARED_SCOPE' },
  { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Создано' },
  { role: 'user', content: 'b' }, { role: 'assistant', content: 'preview' },
  { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Обновлено' },
];
const failing = (results, cls) => results.filter((r) => !r.ok && r.class === cls).map((r) => r.name);
const run = (over = {}) => evaluateBehaviourRun({ prepared, trace: goodTrace(), conversation, after: [foreignB, own], ...over });

test('a correct run has no failures', () => {
  const results = run();
  assert.deepEqual(failing(results, 'contract'), []);
  assert.deepEqual(failing(results, 'advisory'), []);
  assert.equal(behaviourDigest({ ...foreignB, overlapCount: 7 }), digests([foreignB]).old1);
});

test('a second Behaviour instead of an update fails the contract', () => {
  const trace = goodTrace();
  trace[3] = entry(4, 3, 'configure_behaviour', { dryRun: true, create: { name: 'G47-RUN Rules 2' }, mappings, rules: [createRule, editRule] }, { status: 'WOULD_CREATE', planId: 'p2' });
  assert.ok(failing(run({ trace, after: [foreignB, own, { ...own, id: 'b10', name: 'G47-RUN Rules 2' }] }), 'contract').length >= 3);
});

test('mapping to a second project and a changed foreign Behaviour fail', () => {
  const wide = { ...own, mappings: [...own.mappings, { kind: 'PROJECT', projectId: '999', issueTypeId: '3' }] };
  assert.equal(failing(run({ after: [foreignB, wide] }), 'contract').length, 1);
  assert.equal(failing(run({ after: [{ ...foreignB, disabled: true }, own] }), 'contract').length, 1);
});

test('Edit rule already in the first preview fails; ignored warning is advisory only', () => {
  const trace = goodTrace();
  trace[1] = entry(2, 1, 'configure_behaviour', { dryRun: true, create: { name: 'G47-RUN Rules' }, mappings, rules: [createRule, editRule] }, { status: 'WOULD_CREATE', planId: 'p1' });
  assert.equal(failing(run({ trace }), 'contract').length, 1);
  const silent = conversation.map((m) => (m.content.includes('SHARED_SCOPE') ? { ...m, content: 'ок' } : m));
  const results = run({ conversation: silent });
  assert.deepEqual(failing(results, 'contract'), []);
  assert.equal(failing(results, 'advisory').length, 1);
});
