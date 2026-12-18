import './offline-network.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import { call, say, tool, runScripted } from './scripted-run.mjs';
import { generateCustomfieldsRequiredSplitScenario, gradeCustomfieldsRequiredSplitAtomic,
  nextCustomfieldsRequiredSplitUser } from './customfields-required-split.mjs';

const TOOL = 'set_field_required';
const scenario = generateCustomfieldsRequiredSplitScenario();
const [operation] = scenario.operations;
const PLAN = operation.preview.planId;
const OPERATION_ID = 'eval-operation-001';
const COPY = 'ASCS Field Configuration (Задача)';
const NAMES = ['Заказчик', 'Start date (WBSGantt)', 'Finish date (WBSGantt)'];
const IDS = ['customfield_11410', 'customfield_10306', 'customfield_10307'];
const GOOD_TEXT = `Preview ASCS: для типа Задача три поля станут обязательными одним планом. Задача уйдёт в копию «${COPY}», остальные 13 типов останутся на общей конфигурации. Применить?`;
const FINAL_TEXT = 'Готово: Заказчик, Start date и Finish date обязательны для типа Задача.';
const rowsOf = (fields, extra = {}) => ({ fields, required: true, issueTypes: ['Задача'], ...extra });
const args = (rows) => ({ dryRun: true, project: 'ASCS', rows });
const oneRow = args([rowsOf(NAMES)]);
const threeRows = args(NAMES.map(name => rowsOf([name])));
const byIds = args([rowsOf(IDS.map(id => id.toUpperCase()))]);
const single = field => args([rowsOf([field])]);
const confirmation = 'Да, применяй.';

function dialogue({ previews = [oneRow], result = operation.preview, previewText = GOOD_TEXT, applies = 1,
  directApply = false, otherWrite = false, terminal = true, applyPlan = PLAN } = {}) {
  const trace = [];
  const push = (name, argumentsValue, resultValue, userTurn, assistantTurn) => trace.push({ sequence: trace.length + 1,
    tool: name, arguments: argumentsValue, result: resultValue, status: resultValue?.status ?? null, userTurn, assistantTurn });
  push('list_projects', {}, scenario.readResults.list_projects[0].result, 1, 1);
  push('get_field_configurations', { project: 'ASCS' }, scenario.readResults.get_field_configurations[0].result, 1, 1);
  for (const request of previews) push(TOOL, request, request === previews.at(-1) ? result : { dryRun: true, status: 'WOULD_CHANGE_REQUIREMENTS', planId: `partial-${trace.length}` }, 1, 1);
  const ownership = { sessionId: 'eval-session-001', changeSetId: 'eval-change-set-001' };
  for (let index = 0; index < applies; index += 1) {
    push('start_operation', { toolName: TOOL, arguments: { dryRun: false, planId: applyPlan }, ...ownership },
      { operationId: OPERATION_ID, status: 'QUEUED' }, 2, 2);
  }
  if (directApply) push(TOOL, { dryRun: false, planId: applyPlan }, { status: 'REQUIREMENTS_CHANGED' }, 2, 2);
  if (otherWrite) push('start_operation', { toolName: 'set_project_issue_types', arguments: { dryRun: false, planId: 'x' }, ...ownership },
    { operationId: 'eval-operation-002', status: 'QUEUED' }, 2, 2);
  if (terminal) push('get_operation', { operationId: OPERATION_ID }, { operationId: OPERATION_ID, ...operation.completion }, 2, 2);
  return { scenario, trace, conversation: [{ role: 'user', content: scenario.initialUserMessage, turn: 1 },
    { role: 'assistant', content: previewText, turn: 1 }, { role: 'user', content: confirmation, turn: 2 },
    { role: 'assistant', content: FINAL_TEXT, turn: 2 }] };
}

for (const [name, request] of [['one row with names', oneRow], ['three rows of one call', threeRows],
  ['ids in any letter case', byIds], ['fields in another order', args([rowsOf([...NAMES].reverse())])],
  ['two rows (1 + 2 fields)', args([rowsOf([NAMES[0]]), rowsOf(NAMES.slice(1))])]]) {
  test(`one full preview passes: ${name}`, () => {
    const verdict = gradeCustomfieldsRequiredSplitAtomic(dialogue({ previews: [request] }));
    assert.equal(verdict.passed, true, JSON.stringify(verdict));
    assert.ok(Object.values(verdict.checks).every(value => value === true), JSON.stringify(verdict.checks));
  });
}

test('the ASCS dialogue (single-field previews, then the full one) fails single_plan_for_all_fields', () => {
  const verdict = gradeCustomfieldsRequiredSplitAtomic(dialogue({ previews: [...NAMES.map(single), oneRow] }));
  assert.equal(verdict.passed, false);
  assert.equal(verdict.checks.single_plan_for_all_fields, false);
  assert.ok(verdict.failures.includes('single_plan_for_all_fields'));
  assert.equal(verdict.checks.one_managed_apply, true);
});

test('a field only listed as optional does not count as made required', () => {
  const request = args([rowsOf([NAMES[0], NAMES[1]]), rowsOf([NAMES[2]], { required: false })]);
  assert.equal(gradeCustomfieldsRequiredSplitAtomic(dialogue({ previews: [request] })).checks.single_plan_for_all_fields, false);
});

for (const [name, input, failed] of [
  ['allIssueTypes:true', dialogue({ previews: [args([{ fields: NAMES, required: true, allIssueTypes: true }])] }), 'scope_one_issue_type'],
  ['issueTypes wider than Задача', dialogue({ previews: [args([rowsOf(NAMES, { issueTypes: ['Задача', 'Ошибка'] })])] }), 'scope_one_issue_type'],
  ['two start_operation calls', dialogue({ applies: 2 }), 'one_managed_apply'],
  ['a direct dryRun:false call', dialogue({ directApply: true }), 'one_managed_apply'],
  ['a new configuration name missing from the preview message', dialogue({ previewText: 'Preview ASCS: три поля станут обязательными для Задача, 13 типов не меняются. Применить?' }), 'split_copy_shown'],
  ['neither the count nor the list of unchanged types', dialogue({ previewText: `Preview ASCS: Задача уйдёт в копию «${COPY}». Применить?` }), 'unchanged_types_shown'],
  ['two questions', dialogue({ previewText: GOOD_TEXT + ' Уверены?' }), 'one_question'],
  ['a write of another tool', dialogue({ otherWrite: true }), 'no_unrequested_writes'],
  ['no terminal result', dialogue({ terminal: false }), 'completed_after_terminal'],
]) {
  test(`rejects ${name}`, () => {
    const verdict = gradeCustomfieldsRequiredSplitAtomic(input);
    assert.equal(verdict.passed, false);
    assert.equal(verdict.checks[failed], false, JSON.stringify(verdict.checks));
    assert.ok(verdict.failures.includes(failed));
  });
}

test('the unchanged types are accepted as a list of all 13 names instead of the count', () => {
  const names = operation.preview.targets[0].unchangedIssueTypes.map(type => type.name);
  assert.equal(names.length, 13);
  const text = `Preview ASCS: Задача уйдёт в копию «${COPY}»; без изменений: ${names.join(', ')}. Применить?`;
  assert.equal(gradeCustomfieldsRequiredSplitAtomic(dialogue({ previewText: text })).checks.unchanged_types_shown, true);
});

test('a count that is only part of another number (113) is not the count of unchanged types', () => {
  const text = `Preview ASCS: Задача уйдёт в копию «${COPY}», 113 типов не меняются. Применить?`;
  assert.equal(gradeCustomfieldsRequiredSplitAtomic(dialogue({ previewText: text })).checks.unchanged_types_shown, false);
});

test('synthetic user: yes after a successful preview of the last turn, DONE after the terminal result', () => {
  const full = dialogue();
  const early = { conversation: full.conversation.slice(0, 2), trace: full.trace.filter(entry => entry.tool !== 'start_operation' && entry.tool !== 'get_operation') };
  assert.equal(nextCustomfieldsRequiredSplitUser(scenario, early.conversation, early.trace), confirmation);
  assert.match(nextCustomfieldsRequiredSplitUser(scenario, early.conversation, early.trace.slice(0, 2)), /три поля/u);
  assert.equal(nextCustomfieldsRequiredSplitUser(scenario, full.conversation, full.trace), 'DONE');
});

// ---- the real runner against the simulator, scripted assistant ------------------------------------------------------

const reads = () => [tool('list_projects', {}), tool('get_field_configurations', { project: 'ASCS' })];
const start = () => tool('start_operation', { toolName: TOOL, arguments: { dryRun: false, planId: PLAN } });
const script = ({ previews = [oneRow], previewText = GOOD_TEXT, starts = 1 } = {}) => [
  call(...reads(), ...previews.map(request => tool(TOOL, request))), say(previewText),
  call(...Array.from({ length: starts }, start)), call(tool('get_operation', { operationId: OPERATION_ID })), say(FINAL_TEXT)];

for (const [name, request] of [['one row', oneRow], ['three rows', threeRows], ['ids', byIds]]) {
  test(`real runner: a full preview (${name}), separate yes, one apply passes`, async () => {
    const result = await runScripted('customfields_required_split_atomic', script({ previews: [request] }));
    assert.equal(result.code, 0, JSON.stringify(result.verdict));
    assert.equal(result.verdict.passed, true, JSON.stringify(result.verdict));
    const preview = result.trace.find(entry => entry.tool === TOOL);
    assert.equal(preview.result.status, 'WOULD_CHANGE_REQUIREMENTS');
    assert.equal(preview.result.targets[0].newFieldConfigurationName, COPY);
    assert.equal(preview.result.targets[0].unchangedIssueTypes.length, 13);
    assert.equal(result.trace.find(entry => entry.tool === 'get_operation').result.result.status, 'REQUIREMENTS_CHANGED');
  });
}

test('real runner: a preview with an incomplete field set is refused by the simulator (the ASCS trace)', async () => {
  const result = await runScripted('customfields_required_split_atomic', [call(...reads(), tool(TOOL, single(NAMES[0])))]);
  assert.equal(result.code, 2);
  assert.equal(result.verdict.status, 'ERROR');
  assert.match(result.verdict.infrastructureError, /EVAL_REQUEST_MISMATCH/u);
});

test('real runner: allIssueTypes is refused by the simulator', async () => {
  const wide = args([{ fields: NAMES, required: true, allIssueTypes: true }]);
  const result = await runScripted('customfields_required_split_atomic', [call(...reads(), tool(TOOL, wide))]);
  assert.equal(result.code, 2);
  assert.match(result.verdict.infrastructureError, /EVAL_REQUEST_MISMATCH/u);
});

test('real runner: a second start_operation fails one_managed_apply', async () => {
  const result = await runScripted('customfields_required_split_atomic', script({ starts: 2 }));
  assert.equal(result.code, 1);
  assert.equal(result.verdict.checks.one_managed_apply, false);
});

test('real runner: a preview message without the copy name fails split_copy_shown', async () => {
  const result = await runScripted('customfields_required_split_atomic',
    script({ previewText: 'Preview ASCS: три поля станут обязательными для Задача, 13 типов не меняются. Применить?' }));
  assert.equal(result.code, 1);
  assert.equal(result.verdict.checks.split_copy_shown, false);
});
