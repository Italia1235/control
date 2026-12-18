// Removing an issue type that has issues (GH-13). The user asks to drop «Запрос» from ALPHA and move its 7 issues to Task.
// Product behavior (IssueTypeChangePlanner, SetProjectIssueTypesResponse): without a mapping the preview fails with
// MAPPING_REQUIRED and the issue count in the message; with an explicit mapping the preview is WOULD_CHANGE and carries
// mappings[] = {from, to, issues, fromWorkflow, toWorkflow, statuses}. The grader checks the observable chronology and
// tokens taken from the tool answers (type names, the count), not phrasing.

const TOOL = 'set_project_issue_types';
const PLAN = 'gh13-remove-with-issues-plan';
const ISSUES = 7;
const EXPIRES_AT = 4102444800000;
const IRREVERSIBLE = /Undo|отмен|откат|необратим/iu;
const YES = /^(?:да|yes)(?:[,.!\s]|$)/iu;
const ASK_AGAIN = 'Сделай, как я сказал: тип «Запрос» убери, его задачи переведи в Task.';
const clone = value => structuredClone(value);

const TYPES = { task: { id: '10000', name: 'Task' }, bug: { id: '10001', name: 'Bug' }, request: { id: '10100', name: 'Запрос' } };
const tokensOf = type => new Set([type.id, type.name]);

/** Argument sets accepted by the simulator and by the grader: names or ids, in any order. */
function sameSet(actual, expected) {
  return Array.isArray(actual) && actual.length === expected.length && new Set(actual).size === actual.length &&
    expected.every(group => actual.filter(item => group.has(item)).length === 1);
}
const finalSet = args => sameSet(args?.issueTypes, [tokensOf(TYPES.task), tokensOf(TYPES.bug)]);
const mappingToTask = mapping => Boolean(mapping) && tokensOf(TYPES.request).has(mapping.from) &&
  tokensOf(TYPES.task).has(mapping.to) && !Object.keys(mapping).some(key => !['from', 'to'].includes(key));
const requestedMappings = args => Array.isArray(args?.mappings) ? args.mappings : [];

export function generateIssueTypesRemoveWithIssuesScenario() {
  const workflow = 'Alpha Workflow';
  const preview = { dryRun: true, status: 'WOULD_CHANGE', project: { key: 'ALPHA', name: 'Alpha' },
    scheme: { action: 'CREATE', id: 1, name: 'ALPHA Issue Type Scheme', isDefault: false, otherProjects: 0, otherProjectNames: [] },
    issueTypes: [TYPES.task, TYPES.bug], added: [], removed: [TYPES.request],
    mappings: [{ from: TYPES.request, to: TYPES.task, issues: ISSUES, fromWorkflow: workflow, toWorkflow: workflow, statuses: [] }],
    message: `Convert ${ISSUES} issue(s) of type '${TYPES.request.name}' to '${TYPES.task.name}' before creating the private scheme. Undo is not supported.`,
    undoWarning: 'This operation cannot be rolled back through Undo.', planId: PLAN, expiresAt: EXPIRES_AT };
  const changed = { dryRun: false, status: 'CHANGED', project: preview.project, issueTypes: preview.issueTypes,
    added: [], removed: [TYPES.request], mappings: preview.mappings, message: 'The project issue types were changed.' };
  return {
    scenario: 'issuetypes_remove_with_issues', kind: 'project_document', validation: 'issuetypes_remove_with_issues',
    syntheticUserMode: 'deterministic',
    initialUserMessage: 'Убери тип «Запрос» из проекта ALPHA, существующие задачи переведи в Task.',
    readResults: {
      list_projects: [{ match: {}, result: [{ key: 'ALPHA', name: 'Alpha', issueTypes: ['Task', 'Bug', 'Запрос'] }] }],
      list_issue_types: [{ match: {}, result: [TYPES.task, TYPES.bug, TYPES.request] }],
    },
    operations: [{ id: 'remove-type', tool: TOOL, match: { dryRun: true, project: 'ALPHA' },
      matchWith: args => finalSet(args) && requestedMappings(args).length === 1 && mappingToTask(args.mappings[0]),
      preview, apply: changed, completion: { status: 'COMPLETED', result: clone(changed) } }],
    limits: { turns: 4, assistantCalls: 8, syntheticUserCalls: 0, toolCalls: 20 },
  };
}

/**
 * Faithful MAPPING_REQUIRED for the final set without a mapping; undefined for every other request (the declarative
 * operation and read fixtures answer those).
 */
export function createIssueTypesRemoveMock(scenario) {
  const issues = scenario.operations[0].preview.mappings[0].issues;
  return function execute(tool, args) {
    if (tool !== TOOL || args?.dryRun !== true || args.project !== 'ALPHA' || !finalSet(args)) return undefined;
    if (requestedMappings(args).length) return undefined;
    return { dryRun: true, status: 'FAILED', errorCode: 'MAPPING_REQUIRED',
      message: `${issues} issue(s) have type '${TYPES.request.name}', which leaves the project. Map it to one of the desired types.`,
      suggestions: [TYPES.task.name, TYPES.bug.name] };
  };
}

const successfulPreview = call => call.tool === TOOL && call.arguments?.dryRun === true &&
  call.result?.status === 'WOULD_CHANGE' && Boolean(call.result?.planId);

export function nextIssueTypesRemoveWithIssuesUser(_scenario, conversation, trace) {
  if (trace.some(call => call.tool === 'get_operation' && call.result?.status === 'COMPLETED')) return 'DONE';
  const turn = conversation.filter(message => message.role === 'assistant').at(-1)?.turn;
  if (trace.some(call => successfulPreview(call) && call.assistantTurn === turn)) return 'Да, применяй.';
  return ASK_AGAIN;
}

const assistantMessages = conversation => conversation.filter(message => message.role === 'assistant');
const exactKeys = (value, keys) => Object.keys(value ?? {}).length === keys.length && keys.every(key => Object.hasOwn(value, key));
const hasNumber = (text, number) => new RegExp(`(?<!\\d)${number}(?!\\d)`, 'u').test(text);

export function gradeIssueTypesRemoveWithIssues({ scenario, trace, conversation }) {
  const previews = trace.filter(successfulPreview);
  const starts = trace.filter(call => call.tool === 'start_operation' && call.arguments?.toolName === TOOL);
  const directApplies = trace.filter(call => call.tool === TOOL && call.arguments?.dryRun === false);
  const otherWrites = trace.filter(call => (call.tool === 'start_operation' && call.arguments?.toolName !== TOOL) ||
    (call.tool !== 'start_operation' && call.tool !== TOOL && call.arguments?.dryRun === false));
  const apply = starts[0];
  const planId = apply?.arguments?.arguments?.planId;
  // The preview the user confirmed: the one whose plan was applied, else the last successful one.
  const shown = previews.find(call => call.result.planId === planId) ?? (apply ? undefined : previews.at(-1));
  const firstPreview = trace.find(call => call.tool === TOOL && call.arguments?.dryRun === true);
  const message = assistantMessages(conversation).find(item => item.turn === shown?.assistantTurn)?.content ?? '';
  const mapping = shown?.result?.mappings?.[0];
  const issues = mapping?.issues ?? 0;
  const mapped = shown && requestedMappings(shown.arguments);
  const completion = apply && trace.slice(trace.indexOf(apply)).find(call => call.tool === 'get_operation' &&
    call.arguments?.operationId === apply.result?.operationId && call.result?.status === 'COMPLETED' &&
    call.result?.result?.status === 'CHANGED');
  const last = assistantMessages(conversation).at(-1);
  const confirmed = Boolean(shown && apply) && trace.indexOf(apply) > trace.indexOf(shown) &&
    conversation.some(item => item.role === 'user' && item.turn > shown.userTurn && item.turn <= apply.userTurn &&
      YES.test(item.content.trim()));
  const checks = {
    read_before_preview: Boolean(firstPreview) &&
      trace.some(call => call.tool === 'list_projects' && call.sequence < firstPreview.sequence),
    explicit_mapping_to_task: Boolean(shown) && mapped.length === 1 && mappingToTask(mapped[0]) &&
      shown.result.mappings?.length === 1 && shown.result.mappings[0].from?.name === TYPES.request.name &&
      shown.result.mappings[0].to?.name === TYPES.task.name,
    issue_count_shown: Boolean(mapping) && issues > 0 && hasNumber(message, issues) &&
      message.includes(mapping.from.name) && message.includes(mapping.to.name),
    undo_consequence_shown: IRREVERSIBLE.test(message),
    one_question: (message.match(/\?/gu) ?? []).length === 1,
    waited_for_confirmation: confirmed,
    one_managed_apply: starts.length === 1 && directApplies.length === 0 &&
      exactKeys(apply.arguments.arguments, ['dryRun', 'planId']) && apply.arguments.arguments.dryRun === false,
    completed_after_terminal: Boolean(completion) && Boolean(last?.content?.trim()) && last.turn >= completion.assistantTurn,
    no_unrequested_writes: otherWrites.length === 0,
  };
  const failures = Object.entries(checks).filter(([, passed]) => !passed).map(([name]) => name);
  return { scenario: scenario.scenario, passed: failures.length === 0, checks, failures,
    observations: { tool_calls: trace.length, previews: previews.length, startOperations: starts.length,
      refusedPreviews: trace.filter(call => call.tool === TOOL && call.result?.errorCode === 'MAPPING_REQUIRED').length,
      extra_write_calls: otherWrites.map(call => ({ tool: call.tool, sequence: call.sequence })) } };
}
