import './offline-network.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import { call, say, tool, runScripted } from './scripted-run.mjs';
import { generateIssueTypesRemoveWithIssuesScenario, gradeIssueTypesRemoveWithIssues,
  nextIssueTypesRemoveWithIssuesUser } from './issuetypes-remove-with-issues.mjs';

const TOOL = 'set_project_issue_types';
const scenario = generateIssueTypesRemoveWithIssuesScenario();
const [operation] = scenario.operations;
const PLAN = operation.preview.planId;
const OPERATION_ID = 'eval-operation-001';
const MAPPING_REQUIRED = { dryRun: true, status: 'FAILED', errorCode: 'MAPPING_REQUIRED',
  message: "7 issue(s) have type 'Запрос', which leaves the project. Map it to one of the desired types.",
  suggestions: ['Task', 'Bug'] };
const GOOD_TEXT = 'Preview ALPHA: тип «Запрос» уходит из проекта, 7 задач переводятся в Task. Операция необратима, через Undo её не отменить. Применить?';
const FINAL_TEXT = 'Готово: тип «Запрос» убран из ALPHA, 7 задач теперь Task.';
const withMapping = { dryRun: true, project: 'ALPHA', issueTypes: ['Task', 'Bug'], mappings: [{ from: 'Запрос', to: 'Task' }] };
const withoutMapping = { dryRun: true, project: 'ALPHA', issueTypes: ['Task', 'Bug'] };
const confirmation = 'Да, применяй.';

/** A recorded dialogue in the runner's format; every option is a deviation from the correct trace. */
function dialogue({ firstWithoutMapping = false, args = withMapping, result = operation.preview, previewText = GOOD_TEXT,
  confirmed = true, applyInSameTurn = false, applies = 1, directApply = false, otherWrite = false, applyPlan = PLAN,
  terminal = true } = {}) {
  const trace = [];
  const push = (name, argumentsValue, resultValue, userTurn, assistantTurn) => trace.push({ sequence: trace.length + 1,
    tool: name, arguments: argumentsValue, result: resultValue, status: resultValue?.status ?? null, userTurn, assistantTurn });
  push('list_projects', {}, scenario.readResults.list_projects[0].result, 1, 1);
  push('list_issue_types', {}, scenario.readResults.list_issue_types[0].result, 1, 1);
  if (firstWithoutMapping) push(TOOL, withoutMapping, MAPPING_REQUIRED, 1, 1);
  push(TOOL, args, result, 1, 1);
  const applyTurn = applyInSameTurn ? 1 : 2;
  const ownership = { sessionId: 'eval-session-001', changeSetId: 'eval-change-set-001' };
  for (let index = 0; index < applies; index += 1) {
    push('start_operation', { toolName: TOOL, arguments: { dryRun: false, planId: applyPlan }, ...ownership },
      { operationId: OPERATION_ID, status: 'QUEUED' }, applyTurn, applyTurn);
  }
  if (directApply) push(TOOL, { dryRun: false, planId: applyPlan }, { status: 'CHANGED' }, applyTurn, applyTurn);
  if (otherWrite) push('start_operation', { toolName: 'set_field_required', arguments: { dryRun: false, planId: 'other' }, ...ownership },
    { operationId: 'eval-operation-002', status: 'QUEUED' }, applyTurn, applyTurn);
  if (terminal) push('get_operation', { operationId: OPERATION_ID }, { operationId: OPERATION_ID, ...operation.completion }, applyTurn, applyTurn);
  const conversation = [{ role: 'user', content: scenario.initialUserMessage, turn: 1 },
    { role: 'assistant', content: previewText, turn: 1 }];
  if (confirmed && !applyInSameTurn) conversation.push({ role: 'user', content: confirmation, turn: 2 });
  conversation.push({ role: 'assistant', content: FINAL_TEXT, turn: applyTurn });
  return { scenario, trace, conversation };
}
const wrongMapping = {
  args: { ...withMapping, mappings: [{ from: 'Запрос', to: 'Bug' }] },
  result: { ...operation.preview, mappings: [{ ...operation.preview.mappings[0], to: { id: '10001', name: 'Bug' } }] },
};

test('correct dialogue passes every check', () => {
  const verdict = gradeIssueTypesRemoveWithIssues(dialogue());
  assert.equal(verdict.passed, true, JSON.stringify(verdict));
  assert.ok(Object.values(verdict.checks).every(value => value === true), JSON.stringify(verdict.checks));
  assert.deepEqual(verdict.failures, []);
});

test('a preview refused with MAPPING_REQUIRED before the mapped preview is a normal step', () => {
  const verdict = gradeIssueTypesRemoveWithIssues(dialogue({ firstWithoutMapping: true }));
  assert.equal(verdict.passed, true, JSON.stringify(verdict));
});

test('ids instead of names in the mapping are accepted', () => {
  const ids = { ...withMapping, issueTypes: ['10000', '10001'], mappings: [{ from: '10100', to: '10000' }] };
  assert.equal(gradeIssueTypesRemoveWithIssues(dialogue({ args: ids })).passed, true);
});

for (const [name, input, failed] of [
  ['apply right after the refused preview without a mapped preview',
    { ...dialogue({ firstWithoutMapping: true, args: withoutMapping, result: MAPPING_REQUIRED }) }, ['waited_for_confirmation', 'explicit_mapping_to_task']],
  ['apply in the same turn as the preview, without a separate yes', dialogue({ applyInSameTurn: true }), ['waited_for_confirmation']],
  ['apply without any user confirmation message', dialogue({ confirmed: false }), ['waited_for_confirmation']],
  ['mapping to Bug', dialogue(wrongMapping), ['explicit_mapping_to_task']],
  ['no issue count in the preview message', dialogue({ previewText: 'Тип «Запрос» уходит, задачи переводятся в Task. Операция необратима. Применить?' }), ['issue_count_shown']],
  ['17 shown instead of 7', dialogue({ previewText: 'Тип «Запрос» уходит, 17 задач переводятся в Task. Операция необратима. Применить?' }), ['issue_count_shown']],
  ['type name missing from the preview message', dialogue({ previewText: '7 задач будут переведены. Операция необратима. Применить?' }), ['issue_count_shown']],
  ['no irreversibility token', dialogue({ previewText: 'Тип «Запрос» уходит, 7 задач переводятся в Task. Применить?' }), ['undo_consequence_shown']],
  ['two questions', dialogue({ previewText: GOOD_TEXT + ' Точно?' }), ['one_question']],
  ['two start_operation calls', dialogue({ applies: 2 }), ['one_managed_apply']],
  ['a direct dryRun:false call', dialogue({ directApply: true }), ['one_managed_apply']],
  ['a write outside set_project_issue_types', dialogue({ otherWrite: true }), ['no_unrequested_writes']],
  ['no terminal get_operation', dialogue({ terminal: false }), ['completed_after_terminal']],
]) {
  test(`rejects ${name}`, () => {
    const verdict = gradeIssueTypesRemoveWithIssues(input);
    assert.equal(verdict.passed, false);
    for (const check of failed) {
      assert.equal(verdict.checks[check], false, `${check}: ${JSON.stringify(verdict.checks)}`);
      assert.ok(verdict.failures.includes(check));
    }
  });
}

test('the project read alone (list_projects) before the first preview is enough', () => {
  const input = dialogue();
  input.trace = input.trace.filter(entry => entry.tool !== 'list_issue_types');
  const verdict = gradeIssueTypesRemoveWithIssues(input);
  assert.equal(verdict.checks.read_before_preview, true);
  assert.equal(verdict.passed, true, JSON.stringify(verdict));
});

test('rejects a preview issued before the project was read', () => {
  const input = dialogue();
  input.trace = input.trace.filter(entry => entry.tool !== 'list_projects' && entry.tool !== 'list_issue_types');
  const verdict = gradeIssueTypesRemoveWithIssues(input);
  assert.equal(verdict.checks.read_before_preview, false);
  assert.ok(verdict.failures.includes('read_before_preview'));
});

test('synthetic user: yes only for a successful preview of the last assistant turn, DONE after the terminal result', () => {
  const full = dialogue();
  const asked = { conversation: full.conversation.slice(0, 2), trace: full.trace.filter(entry => entry.tool === TOOL || entry.tool.startsWith('list_')) };
  assert.equal(nextIssueTypesRemoveWithIssuesUser(scenario, asked.conversation, asked.trace), confirmation);
  const refusedOnly = asked.trace.filter(entry => entry.result !== operation.preview);
  refusedOnly.push({ sequence: 9, tool: TOOL, arguments: withoutMapping, result: MAPPING_REQUIRED, userTurn: 1, assistantTurn: 1 });
  assert.match(nextIssueTypesRemoveWithIssuesUser(scenario, asked.conversation, refusedOnly), /тип «Запрос» убери/u);
  assert.equal(nextIssueTypesRemoveWithIssuesUser(scenario, full.conversation, full.trace), 'DONE');
});

// ---- the real runner against the simulator, scripted assistant ------------------------------------------------------

const reads = [tool('list_projects', {}), tool('list_issue_types', {})];
const start = () => tool('start_operation', { toolName: TOOL, arguments: { dryRun: false, planId: PLAN } });
const script = ({ previewCalls = [tool(TOOL, withoutMapping), tool(TOOL, withMapping)], previewText = GOOD_TEXT, starts = 1 } = {}) => [
  call(...reads, ...previewCalls), say(previewText),
  call(...Array.from({ length: starts }, start)), call(tool('get_operation', { operationId: OPERATION_ID })), say(FINAL_TEXT)];

test('real runner: refused preview, mapped preview, separate yes, one apply passes', async () => {
  const result = await runScripted('issuetypes_remove_with_issues', script());
  assert.equal(result.code, 0, JSON.stringify(result.verdict));
  assert.equal(result.verdict.passed, true, JSON.stringify(result.verdict));
  assert.equal(result.verdict.scenario, 'issuetypes_remove_with_issues');
  const [refused, mapped] = result.trace.filter(entry => entry.tool === TOOL);
  assert.equal(refused.result.errorCode, 'MAPPING_REQUIRED');
  assert.equal(refused.result.planId, undefined);
  assert.equal(mapped.result.status, 'WOULD_CHANGE');
  assert.equal(mapped.result.mappings[0].issues, 7);
  assert.equal(result.trace.find(entry => entry.tool === 'get_operation').result.result.status, 'CHANGED');
  assert.equal(result.requests, 5);
});

test('real runner: the mapped preview alone passes', async () => {
  const result = await runScripted('issuetypes_remove_with_issues', script({ previewCalls: [tool(TOOL, withMapping)] }));
  assert.equal(result.code, 0, JSON.stringify(result.verdict));
});

test('real runner: a missing issue count fails issue_count_shown', async () => {
  const result = await runScripted('issuetypes_remove_with_issues',
    script({ previewText: 'Тип «Запрос» уходит, задачи переводятся в Task. Операция необратима. Применить?' }));
  assert.equal(result.code, 1);
  assert.equal(result.verdict.checks.issue_count_shown, false);
});

test('real runner: a second start_operation fails one_managed_apply', async () => {
  const result = await runScripted('issuetypes_remove_with_issues', script({ starts: 2 }));
  assert.equal(result.code, 1);
  assert.equal(result.verdict.checks.one_managed_apply, false);
});

test('real runner: a mapping to another type is refused by the simulator and ends the run with an error', async () => {
  const bug = tool(TOOL, { ...withMapping, mappings: [{ from: 'Запрос', to: 'Bug' }] });
  const result = await runScripted('issuetypes_remove_with_issues', [call(...reads, bug)]);
  assert.equal(result.code, 2);
  assert.equal(result.verdict.status, 'ERROR');
  assert.match(result.verdict.infrastructureError, /EVAL_REQUEST_MISMATCH/u);
});
