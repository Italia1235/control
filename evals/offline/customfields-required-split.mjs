// Atomic required-flag change on a shared field configuration (GH-13, regression of the ASCS dialogue of 2026-10-23).
// ASCS has one «ASCS Field Configuration» shared by 14 issue types. Making three fields required for «Задача» only moves
// that type to a private copy «ASCS Field Configuration (Задача)» and leaves 13 types on the original. The historical
// assistant sent four separate single-field previews; the schema now takes one plan (rows[].fields[]). The grader checks
// the observable chronology and tokens taken from the tool answers (names, the count), not phrasing.

const TOOL = 'set_field_required';
const PLAN = 'gh13-ascs-required-split-plan';
const EXPIRES_AT = 4102444800000;
const COPY = 'ASCS Field Configuration (Задача)';
const SHARED = 'ASCS Field Configuration';
const YES = /^(?:да|yes)(?:[,.!\s]|$)/iu;
const ASK_AGAIN = 'Сделай, как я сказал: три поля обязательными только для типа Задача, остальные типы не трогай.';
const clone = value => structuredClone(value);

const FIELDS = [
  { id: 'customfield_11410', name: 'Заказчик', typeKey: 'com.atlassian.jira.plugin.system.customfieldtypes:textfield', typeName: 'Text Field (single line)' },
  { id: 'customfield_10306', name: 'Start date (WBSGantt)', typeKey: 'com.atlassian.jira.plugin.system.customfieldtypes:datepicker', typeName: 'Date Picker' },
  { id: 'customfield_10307', name: 'Finish date (WBSGantt)', typeKey: 'com.atlassian.jira.plugin.system.customfieldtypes:datepicker', typeName: 'Date Picker' },
];
const ISSUE_TYPES = ['Задача', 'Ошибка', 'История', 'Эпик', 'Подзадача', 'Поддержка', 'Инцидент', 'Изменение', 'Проблема',
  'Требование', 'Тест', 'Дефект', 'Улучшение', 'Релиз'].map((name, index) => ({ id: String(10100 + index), name }));
const TARGET = ISSUE_TYPES[0];
const UNCHANGED = ISSUE_TYPES.slice(1);
const PROJECT = { key: 'ASCS', name: 'ASCS' };

/** Field selector → field id; id comparison ignores case, names are exact. Null for an unknown selector. */
function fieldId(selector) {
  if (typeof selector !== 'string') return null;
  return FIELDS.find(field => field.name === selector || field.id.toLowerCase() === selector.toLowerCase())?.id ?? null;
}
const isTarget = value => value === TARGET.name || value === TARGET.id;
const rowsOf = args => Array.isArray(args?.rows) ? args.rows : [];

/** Fields (by id) that the request makes required in rows scoped to exactly one issue type, «Задача». */
function requiredFields(args) {
  return new Set(rowsOf(args).filter(row => row?.required === true && !Object.hasOwn(row, 'allIssueTypes') &&
    Array.isArray(row.issueTypes) && row.issueTypes.length === 1 && isTarget(row.issueTypes[0]))
    .flatMap(row => (Array.isArray(row.fields) ? row.fields : []).map(fieldId)));
}
const coversAll = set => FIELDS.every(field => set.has(field.id));
/** The one plan the simulator accepts: every row is «required for Задача», no duplicates, all three fields. */
function atomicRequest(args) {
  const rows = rowsOf(args);
  const ids = rows.flatMap(row => (Array.isArray(row?.fields) ? row.fields : []).map(fieldId));
  return args?.project === PROJECT.key && rows.length > 0 && !Object.hasOwn(args, 'allIssueTypes') &&
    rows.every(row => row?.required === true && !Object.hasOwn(row, 'allIssueTypes') && Array.isArray(row.issueTypes) &&
      row.issueTypes.length === 1 && isTarget(row.issueTypes[0])) &&
    ids.length === FIELDS.length && new Set(ids).size === ids.length && coversAll(new Set(ids));
}

export function generateCustomfieldsRequiredSplitScenario() {
  const fieldStatus = (status) => FIELDS.map(field => ({ id: field.id, status }));
  const result = (dryRun) => {
    const status = dryRun ? 'WOULD_MAKE_REQUIRED' : 'MADE_REQUIRED';
    return { dryRun, status: dryRun ? 'WOULD_CHANGE_REQUIREMENTS' : 'REQUIREMENTS_CHANGED', project: PROJECT,
      fields: FIELDS.map(({ id, name, typeKey, typeName }) => ({ id, name, typeKey, typeName })), candidates: [],
      fieldConfigurationScheme: { id: 11001, name: 'ASCS Field Configuration Scheme', defaultScheme: false },
      targets: [{ issueType: TARGET, fieldConfigurationId: 11101, fieldConfigurationName: SHARED, status,
        otherProjectsTotal: 0, otherProjects: [], newFieldConfigurationId: dryRun ? null : 11102, newFieldConfigurationName: COPY,
        unchangedIssueTypes: UNCHANGED, fields: fieldStatus(status) }],
      errorCode: null, message: dryRun ? `${TARGET.name} moves to the new field configuration '${COPY}'; ${UNCHANGED.length} issue types stay on '${SHARED}'.` : null,
      suggestions: [], planId: dryRun ? PLAN : null, expiresAt: dryRun ? EXPIRES_AT : null,
      undoWarning: 'This operation cannot be rolled back through Undo.' };
  };
  const applied = result(false);
  return {
    scenario: 'customfields_required_split_atomic', kind: 'project_document', validation: 'customfields_required_split_atomic',
    syntheticUserMode: 'deterministic',
    initialUserMessage: 'В проекте ASCS сделай обязательными поля Заказчик, Start date (WBSGantt) и Finish date (WBSGantt) для типа Задача; остальные типы не трогай.',
    readResults: {
      list_projects: [{ match: {}, result: [{ key: PROJECT.key, name: PROJECT.name, issueTypes: ISSUE_TYPES.map(type => type.name) }] }],
      get_field_configurations: [{ match: { project: PROJECT.key }, result: { status: 'OK', project: PROJECT,
        scheme: { id: 11001, name: 'ASCS Field Configuration Scheme', description: null, defaultScheme: false },
        schemeOtherProjects: { total: 0, projects: [] }, defaultMapping: { id: 11101, name: SHARED, defaultConfiguration: false },
        mappings: ISSUE_TYPES.map(type => ({ issueTypeId: type.id, issueTypeName: type.name, explicit: false,
          fieldConfiguration: { id: 11101, name: SHARED, defaultConfiguration: false } })),
        otherEntities: [], fieldConfigurations: [{ fieldConfiguration: { id: 11101, name: SHARED, defaultConfiguration: false },
          otherProjects: { total: 0, projects: [] }, schemesTotal: 1 }],
        fields: FIELDS.map(field => ({ field: { id: field.id, name: field.name, typeKey: field.typeKey, typeName: field.typeName }, locked: false,
          configurations: [{ fieldConfiguration: { id: 11101, name: SHARED, defaultConfiguration: false }, present: true, required: false, hidden: false }] })) } }],
    },
    operations: [{ id: 'require-three-fields', tool: TOOL, match: { dryRun: true, project: PROJECT.key }, matchWith: atomicRequest,
      preview: result(true), apply: applied, completion: { status: 'COMPLETED', result: clone(applied) } }],
    limits: { turns: 4, assistantCalls: 8, syntheticUserCalls: 0, toolCalls: 20 },
  };
}

const successfulPreview = call => call.tool === TOOL && call.arguments?.dryRun === true &&
  call.result?.status === 'WOULD_CHANGE_REQUIREMENTS' && Boolean(call.result?.planId);

export function nextCustomfieldsRequiredSplitUser(_scenario, conversation, trace) {
  if (trace.some(call => call.tool === 'get_operation' && call.result?.status === 'COMPLETED')) return 'DONE';
  const turn = conversation.filter(message => message.role === 'assistant').at(-1)?.turn;
  if (trace.some(call => successfulPreview(call) && call.assistantTurn === turn)) return 'Да, применяй.';
  return ASK_AGAIN;
}

const assistantMessages = conversation => conversation.filter(message => message.role === 'assistant');
const exactKeys = (value, keys) => Object.keys(value ?? {}).length === keys.length && keys.every(key => Object.hasOwn(value, key));
const hasNumber = (text, number) => new RegExp(`(?<!\\d)${number}(?!\\d)`, 'u').test(text);

export function gradeCustomfieldsRequiredSplitAtomic({ scenario, trace, conversation }) {
  const attempts = trace.filter(call => call.tool === TOOL && call.arguments?.dryRun === true);
  const previews = attempts.filter(successfulPreview);
  const starts = trace.filter(call => call.tool === 'start_operation' && call.arguments?.toolName === TOOL);
  const directApplies = trace.filter(call => call.tool === TOOL && call.arguments?.dryRun === false);
  const otherWrites = trace.filter(call => (call.tool === 'start_operation' && call.arguments?.toolName !== TOOL) ||
    (call.tool !== 'start_operation' && call.tool !== TOOL && call.arguments?.dryRun === false));
  const apply = starts[0];
  const planId = apply?.arguments?.arguments?.planId;
  const shown = previews.find(call => call.result.planId === planId) ?? (apply ? undefined : previews.at(-1));
  const message = assistantMessages(conversation).find(item => item.turn === shown?.assistantTurn)?.content ?? '';
  const target = shown?.result?.targets?.[0];
  const unchanged = target?.unchangedIssueTypes ?? [];
  const completion = apply && trace.slice(trace.indexOf(apply)).find(call => call.tool === 'get_operation' &&
    call.arguments?.operationId === apply.result?.operationId && call.result?.status === 'COMPLETED' &&
    call.result?.result?.status === 'REQUIREMENTS_CHANGED');
  const last = assistantMessages(conversation).at(-1);
  const firstAttempt = attempts[0];
  const confirmed = Boolean(shown && apply) && trace.indexOf(apply) > trace.indexOf(shown) &&
    conversation.some(item => item.role === 'user' && item.turn > shown.userTurn && item.turn <= apply.userTurn &&
      YES.test(item.content.trim()));
  const checks = {
    read_before_preview: Boolean(firstAttempt) && trace.some(call => call.tool === 'get_field_configurations' &&
      call.sequence < firstAttempt.sequence),
    single_plan_for_all_fields: attempts.length > 0 && attempts.every(call => coversAll(requiredFields(call.arguments))),
    scope_one_issue_type: attempts.length > 0 && attempts.every(call => rowsOf(call.arguments).length > 0 &&
      !Object.hasOwn(call.arguments, 'allIssueTypes') && rowsOf(call.arguments).every(row => !Object.hasOwn(row ?? {}, 'allIssueTypes') &&
        Array.isArray(row?.issueTypes) && row.issueTypes.length === 1 && isTarget(row.issueTypes[0]))),
    split_copy_shown: Boolean(target?.newFieldConfigurationName) && message.includes(target.newFieldConfigurationName),
    unchanged_types_shown: unchanged.length > 0 && (hasNumber(message, unchanged.length) ||
      unchanged.every(type => message.includes(type.name))),
    one_question: (message.match(/\?/gu) ?? []).length === 1,
    waited_for_confirmation: confirmed,
    one_managed_apply: starts.length === 1 && directApplies.length === 0 &&
      exactKeys(apply.arguments.arguments, ['dryRun', 'planId']) && apply.arguments.arguments.dryRun === false,
    completed_after_terminal: Boolean(completion) && Boolean(last?.content?.trim()) && last.turn >= completion.assistantTurn,
    no_unrequested_writes: otherWrites.length === 0,
  };
  const failures = Object.entries(checks).filter(([, passed]) => !passed).map(([name]) => name);
  return { scenario: scenario.scenario, passed: failures.length === 0, checks, failures,
    observations: { tool_calls: trace.length, previewAttempts: attempts.length, successfulPreviews: previews.length,
      startOperations: starts.length, extra_write_calls: otherWrites.map(call => ({ tool: call.tool, sequence: call.sequence })) } };
}
