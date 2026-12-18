// Trace checks of "one start_operation instead of a start/get pair" (GH-39 behaviour, GH-45 live proof). Pure functions
// over tool-trace.json: no Jira, no I/O. Every check is a contract check.

import { applies, parseResult } from './checks.mjs';

const NOT_TERMINAL = new Set(['QUEUED', 'RUNNING', 'CANCEL_REQUESTED']);
const START_ARGUMENTS = ['dryRun', 'planId'];

const contract = (name, failures, detail) => ({
  name, ok: failures.length === 0, detail: failures.length ? failures.join('; ') : detail, class: 'contract',
});
const isEmpty = (value) => value == null || (typeof value === 'object' && Object.keys(value).length === 0);
const tag = (entry) => `#${entry.seq}`;

/** Why one start_operation answer is not a terminal result of the apply itself; empty when it is. */
function startFailures(start) {
  const failures = [];
  const extra = Object.keys(start.arguments?.arguments ?? {}).filter((key) => !START_ARGUMENTS.includes(key));
  if (extra.length) failures.push(`${tag(start)}: лишние аргументы ${extra.join(', ')}`);
  if (start.isError === true) failures.push(`${tag(start)}: isError`);
  const response = parseResult(start.result);
  if (!response?.operationId) failures.push(`${tag(start)}: в ответе нет operationId`);
  if (response?.status !== 'COMPLETED') {
    failures.push(`${tag(start)}: статус ${response?.status ?? '—'}${NOT_TERMINAL.has(response?.status) ? ' (не terminal)' : ''}, ожидался COMPLETED`);
  }
  if (isEmpty(response?.result)) failures.push(`${tag(start)}: нет result`);
  else if (response.result.errorCode) failures.push(`${tag(start)}: result.errorCode ${response.result.errorCode}`);
  return failures;
}

/** operationIds of the given starts, as the plugin answered them. */
const operationIdsOf = (starts) => starts.map(({ start }) => parseResult(start.result)?.operationId).filter(Boolean);

/**
 * For each tool of `toolNames`:
 *  - AC-1: exactly one start_operation, and its own answer is COMPLETED with a non-empty result without errorCode;
 *  - AC-2: no get_operation call names the operationId of any of its starts (a call for another id does not matter).
 * AC-3: no applied tool outside `toolNames`; with `options.screenIds`, add_field_to_screens was previewed only for those
 * screens; with `options.domainStatus` ({ tool: status }), the domain result.status of each start is the expected one.
 */
export function singleStartChecks(trace, toolNames, options = {}) {
  const all = applies(trace);
  const checks = [];
  for (const toolName of toolNames) {
    const starts = all.filter((apply) => apply.toolName === toolName);
    const failures = starts.length === 1 ? startFailures(starts[0].start) : [`start_operation ${toolName}: ${starts.length} вызовов (нужен ровно один)`];
    checks.push(contract(`AC-1 ${toolName}: один start_operation сразу вернул terminal COMPLETED`, failures,
      starts.length ? `#${starts[0].start.seq} ${parseResult(starts[0].start.result)?.status}` : 'нет'));

    const ids = new Set(operationIdsOf(starts));
    const polls = trace.filter((entry) => entry.tool === 'get_operation' && ids.has(entry.arguments?.operationId));
    checks.push(contract(`AC-2 ${toolName}: get_operation по operationId старта не вызывался`,
      polls.map((entry) => `${tag(entry)} get_operation ${entry.arguments.operationId}`), 'нет'));
  }

  const foreign = [...new Set(all.map((apply) => apply.toolName))].filter((name) => !toolNames.includes(name));
  checks.push(contract('AC-3: других применённых записей нет', foreign.map((name) => `применён ${name}`), toolNames.join(', ')));

  if (options.screenIds) {
    const allowed = new Set(options.screenIds.map(Number));
    const outside = all.filter((apply) => apply.toolName === 'add_field_to_screens')
      .flatMap((apply) => (apply.preview?.arguments?.screens ?? []).map((screen) => Number(screen.screenId)).filter((id) => !allowed.has(id)));
    const missing = all.filter((apply) => apply.toolName === 'add_field_to_screens' && !apply.preview).map((apply) => `${tag(apply.start)}: нет preview`);
    checks.push(contract('AC-3 add_field_to_screens: только экраны целевого проекта', [...outside.map((id) => `экран ${id} вне набора`), ...missing],
      options.screenIds.join(', ')));
  }
  for (const [toolName, expected] of Object.entries(options.domainStatus ?? {})) {
    const starts = all.filter((apply) => apply.toolName === toolName);
    const failures = starts.flatMap(({ start }) => {
      const status = parseResult(start.result)?.result?.status;
      return status === expected ? [] : [`${tag(start)}: result.status ${status ?? '—'}, ожидался ${expected}`];
    });
    checks.push(contract(`AC-3 ${toolName}: доменный результат ${expected}`, starts.length ? failures : ['нет старта'], expected));
  }
  return checks;
}
