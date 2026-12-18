import assert from 'node:assert/strict';
import test from 'node:test';
import { singleStartChecks } from './single-start-common.mjs';

const TOOLS = ['create_field_context', 'add_field_to_screens', 'configure_workflow', 'publish_workflow_draft'];
const DOMAIN = { create_field_context: 'CREATED', add_field_to_screens: 'ADDED', configure_workflow: 'DRAFT_SAVED', publish_workflow_draft: 'PUBLISHED' };

let seq = 0;
const entry = (tool, args, result, extra = {}) => ({ seq: ++seq, turn: 1, tool, arguments: args, isError: false, ms: 5, result, ...extra });
const preview = (toolName, planId, extra = {}) => entry(toolName, { dryRun: true, ...extra }, { status: 'WOULD_CHANGE', planId });
const start = (toolName, planId, response, extra = {}) => entry('start_operation', { toolName, arguments: { dryRun: false, planId } }, response, extra);
const terminal = (toolName, operationId) => ({ operationId, operation: toolName, status: 'COMPLETED', result: { status: DOMAIN[toolName] } });
const poll = (operationId, status = 'COMPLETED') => entry('get_operation', { operationId }, { operationId, status, result: { status: 'X' } });

/** Four applies, each with its own preview and terminal start, no get_operation. */
function goodTrace() {
  seq = 0;
  const trace = [];
  TOOLS.forEach((toolName, index) => {
    trace.push(preview(toolName, `plan-${index}`, toolName === 'add_field_to_screens' ? { screens: [{ screenId: 11 }, { screenId: 12 }] } : {}));
    trace.push(start(toolName, `plan-${index}`, terminal(toolName, `op-${index}`)));
  });
  return trace;
}
const failed = (checks) => checks.filter((check) => !check.ok);
const named = (checks, toolName) => checks.filter((check) => check.name.includes(toolName));

test('а) четыре terminal-старта без get_operation: все проверки ok', () => {
  const checks = singleStartChecks(goodTrace(), TOOLS);
  assert.ok(checks.length >= TOOLS.length * 2, `проверок: ${checks.length}`);
  assert.deepEqual(failed(checks), []);
});

test('б) get_operation по operationId terminal-старта проваливает проверку этого инструмента', () => {
  const trace = goodTrace();
  trace.push(poll('op-2'));
  const checks = singleStartChecks(trace, TOOLS);
  assert.ok(failed(named(checks, 'configure_workflow')).length >= 1);
  for (const toolName of TOOLS.filter((name) => name !== 'configure_workflow')) assert.deepEqual(failed(named(checks, toolName)), [], toolName);
});

test('в) старт QUEUED и get_operation → COMPLETED: проверка этого инструмента ok:false', () => {
  const trace = goodTrace();
  const index = trace.findIndex((item) => item.tool === 'start_operation' && item.arguments.toolName === 'add_field_to_screens');
  trace[index] = { ...trace[index], result: { operationId: 'op-1', operation: 'add_field_to_screens', status: 'QUEUED' } };
  trace.push(poll('op-1', 'COMPLETED'));
  const checks = singleStartChecks(trace, TOOLS);
  assert.ok(failed(named(checks, 'add_field_to_screens')).length >= 1);
  assert.deepEqual(failed(named(checks, 'create_field_context')), []);
});

test('в) нетерминальные RUNNING и CANCEL_REQUESTED тоже не проходят', () => {
  for (const status of ['RUNNING', 'CANCEL_REQUESTED']) {
    const trace = goodTrace();
    const index = trace.findIndex((item) => item.tool === 'start_operation' && item.arguments.toolName === 'publish_workflow_draft');
    trace[index] = { ...trace[index], result: { operationId: 'op-3', status } };
    assert.ok(failed(named(singleStartChecks(trace, TOOLS), 'publish_workflow_draft')).length >= 1, status);
  }
});

test('г) нет старта одного инструмента: ok:false для него', () => {
  const trace = goodTrace().filter((item) => !(item.tool === 'start_operation' && item.arguments.toolName === 'create_field_context'));
  const checks = singleStartChecks(trace, TOOLS);
  assert.ok(failed(named(checks, 'create_field_context')).length >= 1);
  assert.deepEqual(failed(named(checks, 'publish_workflow_draft')), []);
});

test('д) два старта одного инструмента, в том числе recovery alreadyStarted: ok:false', () => {
  const again = goodTrace();
  again.push(start('configure_workflow', 'plan-2', terminal('configure_workflow', 'op-9')));
  assert.ok(failed(named(singleStartChecks(again, TOOLS), 'configure_workflow')).length >= 1);

  const recovery = goodTrace();
  recovery.push(start('configure_workflow', 'plan-2', { alreadyStarted: true, operationId: 'op-2', status: 'COMPLETED', result: { status: 'DRAFT_SAVED' } }));
  assert.ok(failed(named(singleStartChecks(recovery, TOOLS), 'configure_workflow')).length >= 1);
});

test('е) get_operation по чужому operationId не проваливает проверку «без get_operation»', () => {
  const trace = goodTrace();
  trace.push(poll('op-from-setup'));
  const checks = singleStartChecks(trace, TOOLS);
  const ac2 = checks.filter((check) => check.name.startsWith('AC-2'));
  assert.equal(ac2.length, TOOLS.length);
  assert.deepEqual(failed(checks), []);
});

test('start с ошибкой, лишними аргументами, errorCode или пустым result не проходит', () => {
  const mutate = (toolName, patch) => {
    const trace = goodTrace();
    const index = trace.findIndex((item) => item.tool === 'start_operation' && item.arguments.toolName === toolName);
    trace[index] = patch(trace[index]);
    return failed(named(singleStartChecks(trace, TOOLS), toolName)).length;
  };
  assert.ok(mutate('create_field_context', (item) => ({ ...item, isError: true })) >= 1);
  assert.ok(mutate('create_field_context', (item) => ({ ...item, arguments: { toolName: item.arguments.toolName, arguments: { ...item.arguments.arguments, extra: 1 } } })) >= 1);
  assert.ok(mutate('create_field_context', (item) => ({ ...item, result: { ...item.result, result: { errorCode: 'BOOM' } } })) >= 1);
  assert.ok(mutate('create_field_context', (item) => ({ ...item, result: { operationId: 'op-0', status: 'COMPLETED', result: {} } })) >= 1);
  assert.ok(mutate('create_field_context', (item) => ({ ...item, result: { status: 'COMPLETED', result: { status: 'CREATED' } } })) >= 1);
});

test('AC-3: посторонняя запись, чужой экран и неверный доменный статус проваливаются', () => {
  const options = { screenIds: [11, 12], domainStatus: { configure_workflow: 'DRAFT_SAVED', publish_workflow_draft: 'PUBLISHED' } };
  assert.deepEqual(failed(singleStartChecks(goodTrace(), TOOLS, options)), []);

  const extraWrite = goodTrace();
  extraWrite.push(preview('create_screen', 'plan-x'), start('create_screen', 'plan-x', { operationId: 'op-x', status: 'COMPLETED', result: { screenId: 1 } }));
  assert.ok(failed(singleStartChecks(extraWrite, TOOLS, options)).length >= 1);

  const foreignScreen = goodTrace();
  const index = foreignScreen.findIndex((item) => item.tool === 'add_field_to_screens');
  foreignScreen[index] = { ...foreignScreen[index], arguments: { dryRun: true, screens: [{ screenId: 11 }, { screenId: 99 }] } };
  assert.ok(failed(singleStartChecks(foreignScreen, TOOLS, options)).length >= 1);

  const wrongStatus = goodTrace();
  const publish = wrongStatus.findIndex((item) => item.tool === 'start_operation' && item.arguments.toolName === 'publish_workflow_draft');
  wrongStatus[publish] = { ...wrongStatus[publish], result: { ...wrongStatus[publish].result, result: { status: 'WOULD_PUBLISH' } } };
  assert.ok(failed(singleStartChecks(wrongStatus, TOOLS, options)).length >= 1);
});

test('все проверки модуля имеют class contract', () => {
  const checks = singleStartChecks(goodTrace(), TOOLS, { screenIds: [11, 12], domainStatus: DOMAIN });
  assert.ok(checks.length > 0);
  assert.ok(checks.every((check) => check.class === 'contract'));
  const bad = goodTrace();
  bad.push(poll('op-0'));
  assert.ok(singleStartChecks(bad, TOOLS).every((check) => check.class === 'contract'));
});
