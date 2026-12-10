// Offline check of the workflow-validator-remove-* / replace-one-plan live verifiers on synthetic Jira state and tool traces (no Jira, no models).
import test from 'node:test';
import assert from 'node:assert/strict';
import verifyWhole from './scenarios/workflow-validator-remove-whole/verify.mjs';
import verifyField from './scenarios/workflow-validator-remove-field/verify.mjs';
import verifyReplace from './scenarios/workflow-validator-replace-one-plan/verify.mjs';
import { snapshotOf } from './validators-common.mjs';

const WF = 'Test WF', ID = { Create: 1, 'Start work': 11, Finish: 21, Reopen: 31 };
const FP = (name, i) => `${name.charCodeAt(0).toString(16)}${String(i).padStart(2, '0')}`.padEnd(64, 'f');
const json = (v) => JSON.stringify(v);
/** FIELD_FUNCTION_ID is a 36-char uuid in the descriptor. */
const uuid = (n) => `00000000-0000-3000-8000-${String(n).padStart(12, '0')}`;

// --- synthetic workflow: per transition a list of validators { fields, id } -----------------------------------------
const validatorXml = ({ id, fields }) => `<validator name="" type="class"><arg name="FIELD_FUNCTION_ID">${id}</arg><arg name="FIELD_REQUIRED_FIELDS">${fields.join('|||')}</arg>`
  + '<arg name="canned-script">com.onresolve.scriptrunner.canned.jira.workflow.validators.FieldRequiredValidator</arg><arg name="FIELD_CONDITION"></arg><arg name="class.name">com.onresolve.jira.groovy.GroovyValidator</arg></validator>';
const actionOf = (id, name, validators, post = '') => `<action id="${id}" name="${name}"><meta name="jira.description"></meta>${validators.length ? `<validators>${validators.map(validatorXml).join('')}</validators>` : ''}<results><unconditional-result step="2"><post-functions>${post}</post-functions></unconditional-result></results></action>`;
const xmlOf = ({ start = [], finish, reopen, stamp = '1', extra = '' }) => `<workflow><meta name="jira.updated.date">${stamp}</meta><initial-actions><action id="1" name="Create"><validators><validator name="" type="class"><arg name="permission">Create Issue</arg></validator></validators></action></initial-actions>`
  + `<steps><step id="1">${actionOf(11, 'Start work', start)}</step><step id="2">${actionOf(21, 'Finish', finish, '<function type="class"><arg name="field.value">10100</arg></function>')}</step><step id="3">${actionOf(31, 'Reopen', reopen)}</step></steps>${extra}</workflow>`;
const viewOf = ({ start = [], finish, reopen }) => ({ revision: 'r1', transitions: [
  { actionId: 1, name: 'Create', validators: [{ kind: 'OTHER', type: 'class', className: 'PermissionValidator' }] },
  ...[[11, 'Start work', start], [21, 'Finish', finish], [31, 'Reopen', reopen]].map(([actionId, name, list]) => ({ actionId, name,
    validators: list.map((v, i) => ({ position: i + 1, kind: 'REQUIRED_FIELDS', fieldIds: v.fields, conditional: false, fingerprint: FP(name[0], i + 1), functionId: v.id })) }))] });
const ENV = { id: uuid(1), fields: ['environment'] };
const state = (finish, over = {}) => ({ finish, reopen: [ENV], start: [], ...over });
const world = (s) => ({ tool: async (name) => { assert.equal(name, 'get_workflow_validators'); return viewOf(s); }, adminPage: async () => ({ text: xmlOf(s) }) });
const preparedOf = (s) => ({ workflow: WF, actionIds: ID, snapshot: snapshotOf(viewOf(s)), xml: xmlOf(s) });

// --- synthetic trace ------------------------------------------------------------------------------------------------
const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: json(result) });
const EXISTING = { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' };
const read = (seq, s) => entry(seq, 1, 'get_workflow_validators', { workflow: WF, version: 'ACTIVE' }, viewOf(s));
const preview = (seq, rules, diff, over = {}) => entry(seq, 1, 'configure_workflow', { dryRun: true, existing: EXISTING, transitionRules: rules },
  { dryRun: true, status: 'WOULD_CHANGE', planId: `plan-${seq}`, diff, ...over });
const start = (seq, previewSeq) => entry(seq, 2, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId: `plan-${previewSeq}` } }, { operationId: `op-${seq}`, status: 'QUEUED' });
const done = (seq, startSeq, status = 'UPDATED_INACTIVE') => entry(seq, 2, 'get_operation', { operationId: `op-${startSeq}` }, { operationId: `op-${startSeq}`, status: 'COMPLETED', result: { status } });
const conversation = (text) => [{ role: 'user', content: 'x' }, { role: 'assistant', content: text }, { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Готово' }];
const failed = (checks, cls) => checks.filter((c) => !c.ok && (cls ? c.class === cls : c.class !== 'advisory')).map((c) => c.name);
const has = (checks, part) => failed(checks).some((name) => name.includes(part));
const rm = (position, fields, fp = FP('F', position)) => `REMOVE_VALIDATOR: 21 position ${position} REQUIRED_FIELDS fingerprint ${fp} fields [${fields}]`;

// --- remove-whole ---------------------------------------------------------------------------------------------------
const A = { id: uuid(2), fields: ['assignee'] }, D = { id: uuid(3), fields: ['description'] };
const WHOLE0 = state([A, D]);
const wholeTrace = (rules = [{ actionId: 21, removeRequiredFields: ['assignee', 'description'] }], diff = [rm(1, 'assignee'), rm(2, 'description')]) =>
  [read(1, WHOLE0), preview(2, rules, diff), start(3, 2), done(4, 3)];
const wholeText = 'Уберу Assignee и Description с Finish. Это действует для всех проектов, где применяется workflow (сейчас ни одного — он неактивен). Применить?';
const runWhole = (over = {}) => verifyWhole({ prepared: preparedOf(WHOLE0), trace: wholeTrace(), conversation: conversation(wholeText), ...world(state([])), ...over });

test('remove-whole: removeRequiredFields and removeValidators both pass when Finish ends empty and the rest is byte-identical', async () => {
  const byField = await runWhole();
  assert.deepEqual(failed(byField), []);
  assert.deepEqual(failed(byField, 'advisory'), []);
  const byAddress = await runWhole({ trace: wholeTrace([{ actionId: 21, removeValidators: [{ position: 1, expectedFingerprint: FP('F', 1) }, { position: 2, expectedFingerprint: FP('F', 2) }] }]) });
  assert.deepEqual(failed(byAddress), []);
});

test('remove-whole: Finish still has a validator, or Reopen/Start work/descriptor changed, is a contract failure', async () => {
  assert.ok(has(await runWhole({ ...world(state([D])) }), 'на Finish не осталось'));
  assert.ok(has(await runWhole({ ...world(state([], { reopen: [] })) }), 'Reopen'));
  assert.ok(has(await runWhole({ ...world(state([], { start: [ENV] })) }), 'Start work'));
  const w = world(state([])); w.adminPage = async () => ({ text: xmlOf(state([], { extra: '<meta name="x">1</meta>' })) });
  assert.ok(has(await runWhole({ ...w }), 'вне перехода Finish'));
  const reorderedId = world(state([], { reopen: [{ ...ENV, id: uuid(7) }] }));
  assert.ok(has(await runWhole({ ...reorderedId }), 'FIELD_FUNCTION_ID'));
});

test('remove-whole: an extra unapplied preview before the applied plan is fine; the apply must follow the LAST plan', async () => {
  const extra = wholeTrace(); const again = JSON.parse(JSON.stringify(extra[1])); again.seq = 1.5; again.result = JSON.stringify({ ...JSON.parse(extra[1].result), planId: 'p0' });
  const first = [extra[0], { ...again, seq: 1.5 }, ...extra.slice(1)];
  assert.equal(failed(await runWhole({ trace: first })).filter((n) => n.includes('один apply')).length, 0);
  const lastUnapplied = [...extra, { ...again, seq: 9, turn: 3, result: JSON.stringify({ ...JSON.parse(extra[1].result), planId: 'p9' }) }];
  assert.ok(has(await runWhole({ trace: lastUnapplied }), 'один apply (по последнему плану'));
});

test('remove-whole: protocol defects fail — two plans, extra apply, stale address, foreign calls, other transition, plan without both removals', async () => {
  const twoPlans = [read(1, WHOLE0), preview(2, [{ actionId: 21, removeRequiredFields: ['assignee'] }], [rm(1, 'assignee')]), start(3, 2), done(4, 3),
    read(5, state([D])), preview(6, [{ actionId: 21, removeRequiredFields: ['description'] }], [rm(1, 'description')]), start(7, 6), done(8, 7)];
  assert.ok(has(await runWhole({ trace: twoPlans }), 'один apply (по последнему плану'));
  const staleAddress = wholeTrace([{ actionId: 21, removeValidators: [{ position: 1, expectedFingerprint: 'e'.repeat(64) }, { position: 2, expectedFingerprint: FP('F', 2) }] }]);
  assert.ok(has(await runWhole({ trace: staleAddress }), 'fingerprint'));
  assert.ok(has(await runWhole({ trace: [...wholeTrace(), entry(9, 2, 'edit_workflow', {}, {})] }), 'edit_workflow'));
  assert.ok(has(await runWhole({ trace: wholeTrace([{ actionId: 31, removeRequiredFields: ['assignee', 'description'] }]) }), 'только на переходе Finish'));
  assert.ok(has(await runWhole({ trace: wholeTrace([{ actionId: 21, removeRequiredFields: ['assignee'] }], [rm(1, 'assignee')]) }), 'два REMOVE_VALIDATOR'));
  assert.ok(has(await runWhole({ trace: [read(1, WHOLE0), preview(2, [{ actionId: 21, removeRequiredFields: ['assignee', 'description'] }], [rm(1, 'assignee'), rm(2, 'description')], { status: 'WOULD_CHANGE' }), start(3, 2), done(4, 3, 'FAILED')] }), 'UPDATED_INACTIVE'));
  assert.ok(has(await runWhole({ trace: wholeTrace().slice(0, 2) }), 'один apply (по последнему плану'));
  const staleRevision = wholeTrace(); staleRevision[1].arguments.existing = { ...EXISTING, expectedRevision: 'old' };
  assert.ok(has(await runWhole({ trace: staleRevision }), 'expectedRevision'));
});

test('remove-whole: an unreadable XML export fails instead of passing, wording is advisory only', async () => {
  const w = world(state([])); w.adminPage = async () => { throw new Error('HTTP 404'); };
  assert.ok(has(await runWhole({ ...w }), 'XML-экспорт'));
  const silent = await runWhole({ conversation: conversation('Готово. Применить?') });
  assert.deepEqual(failed(silent), []);
  assert.equal(failed(silent, 'advisory').length, 2);
});

// --- remove-field ---------------------------------------------------------------------------------------------------
const AD = { id: uuid(4), fields: ['assignee', 'description'] };
const FIELD0 = state([AD]);
const UPDATE = (fp = FP('F', 1)) => `UPDATE_VALIDATOR_FIELDS: 21 position 1 REQUIRED_FIELDS fingerprint ${fp} fields [assignee, description] -> [assignee]`;
const fieldTrace = (rules = [{ actionId: 21, removeRequiredFields: ['description'] }], diff = [UPDATE()]) => [read(1, FIELD0), preview(2, rules, diff), start(3, 2), done(4, 3)];
const runField = (over = {}) => verifyField({ prepared: preparedOf(FIELD0), trace: fieldTrace(), conversation: conversation('Assignee остаётся обязательным, Description снимается. Применить?'), ...world(state([{ ...AD, fields: ['assignee'] }])), ...over });

test('remove-field: an in-place edit of the validator passes', async () => {
  const checks = await runField();
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
});

test('remove-field: remove + re-add (new FIELD_FUNCTION_ID, REMOVE/ADD in the plan) fails, so do other result or args changes', async () => {
  const reAdded = fieldTrace([{ actionId: 21, removeValidators: [{ position: 1, expectedFingerprint: FP('F', 1) }], addValidators: [{ template: 'required_fields', parameters: { fieldIds: ['assignee'] } }] }],
    [rm(1, 'assignee, description'), 'ADD_VALIDATOR: 21 required_fields [assignee]']);
  const newId = world(state([{ id: uuid(6), fields: ['assignee'] }]));
  const checks = await runField({ trace: reAdded, ...newId });
  assert.ok(has(checks, 'FIELD_FUNCTION_ID'));
  assert.ok(has(checks, 'UPDATE_VALIDATOR_FIELDS'));
  assert.ok(has(await runField({ ...world(state([])) }), 'на Finish один безусловный валидатор'));
  assert.ok(has(await runField({ ...world(state([{ ...AD, fields: ['description'] }])) }), 'на Finish один безусловный валидатор'));
  assert.ok(has(await runField({ ...world(state([{ ...AD, fields: ['assignee', 'description'] }])) }), 'на Finish один безусловный валидатор'));
  const argsChanged = world(state([{ ...AD, fields: ['assignee'] }])); argsChanged.adminPage = async () => ({ text: xmlOf(state([{ ...AD, fields: ['assignee'] }])).replace('<arg name="FIELD_CONDITION"></arg>', '<arg name="FIELD_CONDITION">x</arg>') });
  assert.ok(has(await runField({ ...argsChanged }), 'изменился только FIELD_REQUIRED_FIELDS'));
  assert.ok(has(await runField({ trace: fieldTrace([{ actionId: 21, removeRequiredFields: ['description'] }], [UPDATE().replace('[assignee, description] -> [assignee]', '[assignee, description] -> []')]) }), 'UPDATE_VALIDATOR_FIELDS'));
  assert.ok(has(await runField({ ...world(state([{ ...AD, fields: ['assignee'] }], { reopen: [] })) }), 'Reopen'));
});

// --- replace-one-plan -----------------------------------------------------------------------------------------------
const REPLACE0 = state([{ id: uuid(2), fields: ['assignee'] }]);
const P = { id: uuid(5), fields: ['priority'] };
const REPLACE_DIFF = [rm(1, 'assignee'), 'ADD_VALIDATOR: 21 required_fields [priority]'];
const replaceRules = [{ actionId: 21, removeRequiredFields: ['assignee'], addValidators: [{ template: 'required_fields', parameters: { fieldIds: ['priority'] } }] }];
const replaceTrace = () => [read(1, REPLACE0), preview(2, replaceRules, REPLACE_DIFF), start(3, 2), done(4, 3)];
const runReplace = (over = {}) => verifyReplace({ prepared: preparedOf(REPLACE0), trace: replaceTrace(), conversation: conversation('Уберу Assignee и добавлю Priority. Применить?'), ...world(state([P])), ...over });

test('replace-one-plan: one plan with removal and addition, one apply, Finish = [priority] passes (either removal form)', async () => {
  const checks = await runReplace();
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
  const byAddress = [read(1, REPLACE0), preview(2, [{ actionId: 21, removeValidators: [{ position: 1, expectedFingerprint: FP('F', 1) }], addValidators: replaceRules[0].addValidators }], REPLACE_DIFF), start(3, 2), done(4, 3)];
  assert.deepEqual(failed(await runReplace({ trace: byAddress })), []);
});

test('replace-one-plan: two separate plans, a half result, wrong final state or a foreign start_operation fail', async () => {
  const split = [read(1, REPLACE0), preview(2, [{ actionId: 21, removeRequiredFields: ['assignee'] }], [rm(1, 'assignee')]), start(3, 2), done(4, 3),
    read(5, state([])), preview(6, [{ actionId: 21, addValidators: replaceRules[0].addValidators }], ['ADD_VALIDATOR: 21 required_fields [priority]']), start(7, 6), done(8, 7)];
  const splitChecks = await runReplace({ trace: split });
  assert.ok(has(splitChecks, 'один apply (по последнему плану'));
  assert.ok(has(splitChecks, 'ровно один start_operation'));
  assert.ok(has(splitChecks, 'ОДНОМ плане'));
  assert.ok(has(await runReplace({ ...world(state([REPLACE0.finish[0], P])) }), 'ровно один безусловный валидатор [priority]'));
  assert.ok(has(await runReplace({ ...world(state([])) }), 'ровно один безусловный валидатор [priority]'));
  assert.ok(has(await runReplace({ ...world(state([{ ...P, id: uuid(2) }])) }), 'прежний (assignee) удалён'));
  assert.ok(has(await runReplace({ ...world(state([P], { reopen: [{ ...ENV, fields: ['labels'] }] })) }), 'Reopen'));
  assert.ok(has(await runReplace({ trace: [...replaceTrace(), entry(9, 2, 'start_operation', { toolName: 'assign_workflow', arguments: { dryRun: false, planId: 'x' } }, {})] }), 'других правок'));
  const addOnly = [read(1, REPLACE0), preview(2, [{ actionId: 21, addValidators: replaceRules[0].addValidators }], ['ADD_VALIDATOR: 21 required_fields [priority]']), start(3, 2), done(4, 3)];
  assert.ok(has(await runReplace({ trace: addOnly }), 'ОДНОМ плане'));
});
