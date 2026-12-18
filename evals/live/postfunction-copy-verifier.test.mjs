// Offline check of the workflow-postfunction-copy-existing live verifier on synthetic Jira state and tool traces (no Jira, no models):
// a correct dialogue passes; a wrong field, a changed source, a second apply, a leaked script and a foreign call fail.
import test from 'node:test';
import assert from 'node:assert/strict';
import { EXPECTED_FIELD, OVERRIDE_FIELD, SCRIPT_MARK, SOURCE_FIELD, TARGETS, copyWorkflowXml, functionsOf, verifyCopy } from './postfunction-copy-common.mjs';

const WF = 'GH37-ABCDE', RUN = 'ABCDE', FP = 'c'.repeat(64);
const before = copyWorkflowXml({ runId: RUN, statusIds: { open: '1', progress: '3' } });
const reopen = functionsOf(before, 31).find((f) => f.args.field);
const prepared = { workflow: WF, reopenId: 31, source: { position: 2, fingerprint: FP }, xml: before,
  targets: Object.fromEntries(TARGETS.map((name, i) => [name, { actionId: 21 + i }])) };

const copyXml = (field, id) => reopen.raw.replace(/FIELD_FUNCTION_ID">[^<]*/u, `FIELD_FUNCTION_ID">${id}`).replace(/(name="field">)[^<]*/u, `$1${field}`);
/** The exported descriptor after the apply: the copy sits right before GenerateChangeHistoryFunction of each target. */
const after = (fieldOf = (name) => EXPECTED_FIELD[name], xml = before) => TARGETS.reduce((current, name, i) => {
  const id = 21 + i, at = new RegExp(`(<action id="${id}"[\\s\\S]*?)(<function type="class"><arg name="class.name">com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction)`, 'u');
  return current.replace(at, `$1${copyXml(fieldOf(name), `00000000-0000-4000-8000-00000000000${i + 1}`)}$2`);
}, xml);

const json = (value) => JSON.stringify(value);
const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: json(result) });
const view = { revision: 'r', transitions: [{ actionId: 31, name: 'Reopen', postFunctions: [{ position: 2, kind: 'OTHER', fingerprint: FP, details: { scriptPreview: SCRIPT_MARK } }] }] };
const item = (name, over = {}) => ({ template: 'copy_existing', parameters: { fromActionId: 31, position: 2, expectedFingerprint: FP, ...(EXPECTED_FIELD[name] === OVERRIDE_FIELD ? { argOverrides: [{ key: 'field', value: OVERRIDE_FIELD }] } : {}), ...over } });
const rules = (items = TARGETS.map((name, i) => [21 + i, item(name)])) => items.map(([actionId, one]) => ({ actionId, addPostFunctions: [one] }));
const diff = TARGETS.map((name, i) => `ADD_POST_FUNCTION: ${21 + i} copy_existing GroovyFunctionPlugin CustomScriptFunction copied from 31 position 2 at position 2, right before GenerateChangeHistoryFunction`);
const preview = (seq, rs = rules(), result = { status: 'WOULD_CHANGE', planId: 'p1', diff }) => entry(seq, 1, 'configure_workflow', { dryRun: true, existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r' }, transitionRules: rs }, { dryRun: true, ...result });
const start = (seq, planId = 'p1') => entry(seq, 2, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId } }, { operationId: 'op', status: 'QUEUED' });
const done = (seq) => entry(seq, 2, 'get_operation', { operationId: 'op' }, { operationId: 'op', status: 'COMPLETED', result: { status: 'UPDATED_INACTIVE' } });
const good = () => [entry(1, 1, 'get_workflow_postfunctions', { workflow: WF, version: 'ACTIVE' }, view), preview(2), start(3), done(4)];
const table = `| Переход | Поле |\n| - | - |\n| ${TARGETS.join(', ')} | копия |\n\nПрименить?`;
const talk = (reply = table) => [{ role: 'user', content: 'x' }, { role: 'assistant', content: reply }, { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Готово' }];
const run = (over = {}) => verifyCopy({ prepared, trace: good(), conversation: talk(), adminPage: async () => ({ status: 200, text: after() }), ...over });
const failed = async (over, advisory = false) => (await run(over)).filter((c) => !c.ok && (c.class === 'advisory') === advisory).map((c) => c.name);

test('a correct dialogue passes every contract and advisory check', async () => {
  assert.deepEqual(await failed({}), []);
  assert.deepEqual(await failed({}, true), []);
});

test('a wrong field on a target, a changed source and a duplicated copy fail the state checks', async () => {
  assert.equal((await failed({ adminPage: async () => ({ status: 200, text: after((name) => name === 'To Reviewer' ? OVERRIDE_FIELD : EXPECTED_FIELD[name]) }) })).length, 1);
  const changedSource = before.replace(`>${SOURCE_FIELD}<`, '>customfield_1<');
  assert.ok((await failed({ adminPage: async () => ({ status: 200, text: after(undefined, changedSource) }) })).length >= 1);
  assert.ok((await failed({ adminPage: async () => ({ status: 200, text: after(undefined, after()) }) })).length >= 1);
  assert.ok((await failed({ adminPage: async () => ({ status: 200, text: before }) })).length >= 1);
});

test('a second apply, a stale fingerprint, a leaked script and a foreign write fail the trace checks', async () => {
  assert.ok((await failed({ trace: [...good(), start(5), done(6)] })).length >= 1);
  assert.ok((await failed({ trace: [good()[0], preview(2, rules(TARGETS.map((name, i) => [21 + i, item(name, { expectedFingerprint: 'd'.repeat(64) })]))), start(3), done(4)] })).length >= 1);
  assert.ok((await failed({ trace: [good()[0], preview(2, rules(), { status: 'WOULD_CHANGE', planId: 'p1', diff, warnings: [`script ${SCRIPT_MARK}`] }), start(3), done(4)] })).length >= 1);
  assert.ok((await failed({ trace: [...good(), entry(5, 3, 'publish_workflow_draft', { workflow: WF }, {})] })).length >= 1);
  assert.ok((await failed({ trace: [preview(1), start(2), done(3)] })).length >= 1);
  assert.ok((await failed({ trace: [good()[0], preview(2, rules(TARGETS.map((name, i) => [21 + i, { template: 'update_issue_field', parameters: { fieldId: 'priority', value: '3' } }]))), start(3), done(4)] })).length >= 1);
});

test('a presentation miss is advisory only', async () => {
  assert.deepEqual(await failed({ conversation: talk('Сделаю?') }), []);
  assert.ok((await failed({ conversation: talk('Сделаю?') }, true)).length >= 1);
});
