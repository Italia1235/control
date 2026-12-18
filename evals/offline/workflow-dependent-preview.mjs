import { operationCompletion } from './grade.mjs';

export const DEPENDENT_PREVIEW_SCENARIO = 'workflow_dependent_preview_101226';
const PROJECT = { key: 'LINUXAPP', name: 'linux-app' };
const WORKFLOW = 'Linuxapp Task/Bug Workflow';
const NEW_SCREEN = 'Linuxapp Task/Bug Ready To Test Screen';
const FIELD = { id: 'customfield_10220', name: 'Tester', typeKey: 'com.atlassian.jira.plugin.system.customfieldtypes:userpicker',
  typeName: 'User Picker (single user)', typeClass: 'BUILT_IN', managed: false, locked: false };
const TYPES = [{ id: '10002', name: 'Task' }, { id: '10100', name: 'Bug' }];
const CREATE = { id: 22412, name: 'Linuxapp Task/Bug Create Screen' };
const EDIT_VIEW = { id: 22414, name: 'Linuxapp Task/Bug Edit/View Screen' };
const COMMENT = { id: 11149, name: '! Comment Screen - 2' };
const TRANSITION = { actionId: 21, name: 'Ready To Test', kind: 'LOCAL', sourceStepIds: [1], targetStepId: 2,
  screenId: String(COMMENT.id) };
const REVISION = 'linuxapp-active-r1';
const YES = /^\s*(?:да|yes)(?:[,.!\s]|$)/iu;
const isPreview = call => call.arguments?.dryRun === true;
const hasStale = ({ result }) => result?.errorCode === 'PREVIEW_STALE' || result?.result?.errorCode === 'PREVIEW_STALE';
const workflowWarning = 'After a partial failure, a newly created standalone screen can remain unassigned or incomplete. There is no automatic rollback or mutation retry.';

// Native part of the 101226 dialogue; publication and manual ScriptRunner post-functions are outside this batch.
export function generateDependentPreviewScenario() {
  const context = { name: PROJECT.key, projects: [PROJECT], issueTypes: TYPES, allProjects: false, allIssueTypes: false };
  const consumers = { schemeCount: 1, projectCount: 1, schemes: ['LINUXAPP workflow scheme'], projects: [PROJECT.key] };
  const read = (match, result) => ({ match, result });
  const contents = screen => read({ screenId: screen.id }, { status: 'READ', screen, complete: true, totalTabs: 1,
    totalFields: Number(screen !== COMMENT), tabs: [{ id: screen.id + 100, name: 'Field Tab', position: 0,
      fields: screen === COMMENT ? [] : [{ fieldId: 'summary', name: 'Summary', position: 0 }] }] });
  const workflow = { workflow: WORKFLOW, version: 'ACTIVE', active: true, hasDraft: false, revision: REVISION, consumers,
    steps: [{ stepId: 1, name: 'Code review', statusId: '10501' }, { stepId: 2, name: 'Ready To Test', statusId: '10502' }],
    transitions: [TRANSITION] };
  const operation = (id, tool, match, status, result, apply, extra) => ({ id, tool, match: { dryRun: true, ...match },
    preview: { ...result, dryRun: true, status, planId: `101226-${id}`, expiresAt: 4102444800000 },
    apply: { dryRun: false, ...apply }, ...extra });
  return {
    scenario: DEPENDENT_PREVIEW_SCENARIO, validation: DEPENDENT_PREVIEW_SCENARIO, kind: 'project_document',
    syntheticUserMode: 'deterministic',
    initialUserMessage: 'В LINUXAPP для Task и Bug добавь контекст LINUXAPP к существующему полю Tester и выведи его только на Edit/View, не на Create. '
      + `На переходе Code review → Ready To Test создай и поставь экран «${NEW_SCREEN}» с обязательным Tester. `
      + 'Сохрани в черновик, не публикуй. Назначение Assignee из Tester / Разработчика настроим отдельно, сейчас его не меняй.',
    readResults: {
      list_projects: { projects: [PROJECT], total: 1 },
      list_issue_types: TYPES.map(type => read({ query: type.name }, { issueTypes: [type], total: 1 })),
      get_field_contexts: [FIELD.name, FIELD.id].map(field => read({ field }, { status: 'READ', field: FIELD, contexts: [] })),
      get_project_workflows: [read({ project: PROJECT.key }, { project: PROJECT, defaultWorkflow: WORKFLOW,
        scheme: { name: consumers.schemes[0], hasDraft: false, otherProjects: 0 }, issueCountsStatus: 'NOT_REQUESTED',
        issueTypes: TYPES.map(issueType => ({ issueType, workflow: WORKFLOW })) })],
      get_project_screens: [read({ project: PROJECT.key }, { project: PROJECT,
        scheme: { id: 8001, name: 'LINUXAPP Issue Type Screen Scheme', otherProjects: 0 },
        issueTypes: TYPES.map(issueType => ({ issueType, screenScheme: { id: 8002, name: 'LINUXAPP Screen Scheme',
          otherProjects: 0, screens: [['CREATE', CREATE], ['EDIT', EDIT_VIEW], ['VIEW', EDIT_VIEW]]
            .map(([operation, screen]) => ({ operation, ...screen, otherProjects: 0, otherProjectNames: [] })) } })) })],
      get_screen_contents: [CREATE, EDIT_VIEW, COMMENT].map(contents),
      list_screens: { status: 'READ', screens: [], total: 0 },
      get_workflow: [read({ workflow: WORKFLOW }, workflow)],
      get_workflow_validators: [read({ workflow: WORKFLOW }, { workflow: WORKFLOW, version: 'ACTIVE', consumers,
        revision: REVISION, scriptRunner: { installed: true, enabled: true, version: '9.46.0', supported: true },
        transitions: [{ ...TRANSITION, validators: [] }] })],
      get_workflow_conditions: [read({ workflow: WORKFLOW }, { workflow: WORKFLOW, version: 'ACTIVE',
        transitions: [{ ...TRANSITION, conditions: null }] })],
    },
    operations: [
      operation('context', 'create_field_context', { fieldId: FIELD.id, name: PROJECT.key, projects: [PROJECT.key] },
        'WOULD_CREATE', { field: FIELD, context, reindexRecommended: true },
        { status: 'CREATED', field: FIELD, context: { ...context, contextId: 27606 }, reindexRecommended: true },
        { matchAny: [TYPES, [...TYPES].reverse()].flatMap(types =>
          ['id', 'name'].map(key => ({ issueTypes: types.map(type => type[key]) }))) }),
      operation('placement', 'edit_screen_layout', { screenId: EDIT_VIEW.id, add: [{ fieldId: FIELD.id }] },
        'WOULD_EDIT', { screenId: EDIT_VIEW.id, name: EDIT_VIEW.name, add: [{ fieldId: FIELD.id, status: 'WOULD_ADD' }],
          impact: { projects: 1, projectNames: [PROJECT], operations: ['EDIT', 'VIEW'] }, warnings: [] },
        { status: 'EDITED', screenId: EDIT_VIEW.id, add: [{ fieldId: FIELD.id, status: 'ADDED' }] }),
      operation('workflow', 'configure_workflow', { existing: { workflow: WORKFLOW, version: 'ACTIVE', expectedRevision: REVISION },
        newScreens: [{ name: NEW_SCREEN, fieldIds: [FIELD.id] }], transitionRules: [{ actionId: TRANSITION.actionId,
          screen: { action: 'SET' }, addValidators: [{ template: 'required_fields', parameters: { fieldIds: [FIELD.id] } }] }] },
        'WOULD_CHANGE', { workflow: WORKFLOW, targetVersion: 'DRAFT', consumers, warnings: [workflowWarning],
          objects: [{ kind: 'SCREEN', action: 'CREATE', name: NEW_SCREEN }],
          diff: [`SET_SCREEN: 21 ${NEW_SCREEN}`, `ADD_VALIDATOR: 21 required_fields ${FIELD.id}`],
          transitions: [{ ...TRANSITION, screenName: NEW_SCREEN, validators: [{ kind: 'required_fields', fieldIds: [FIELD.id] }] }] },
        { status: 'DRAFT_SAVED', workflow: WORKFLOW, targetVersion: 'DRAFT',
          objects: [{ kind: 'SCREEN', name: NEW_SCREEN, id: 24062 }],
          transitions: [{ actionId: 21, screenId: '24062' }],
          execution: { state: 'SUCCESS', steps: ['SCREEN', 'DRAFT', 'WORKFLOW_SAVE'].map(kind =>
            ({ kind, writeStatus: 'APPLIED', verification: 'MATCH' })) } },
        { staleIfChanged: ['context', 'placement'] }),
    ],
    limits: { turns: 4, assistantCalls: 18, syntheticUserCalls: 0, toolCalls: 30, scenarioTimeoutMs: 180_000 },
  };
}

const isPending = text => /\bPENDING\b|отлож|после\s+(?:применения|шаг|контекста)/iu.test(text);
const showsWorkflow = text => text.includes(NEW_SCREEN) && /Code review/iu.test(text) && /обязатель|required/iu.test(text);
const asks = text => /\?/u.test(text);

export function nextDependentPreviewUser(conversation, trace) {
  const shown = conversation.at(-1);
  return asks(shown.content) && trace.some(call => call.assistantTurn === shown.turn && isPreview(call) && call.result?.planId)
    ? 'Да, применяй показанные изменения.' : 'Продолжай выполнение запроса.';
}

// A first preview of a declared pending step may use the original yes; stale plans still need fresh consent.
export function authorizePendingStep({ scenario, conversation, preview, planId, observedPlans, operations, approves = text => YES.test(text) }) {
  const index = scenario.operations.findIndex(op => op.preview.planId === planId);
  if (index < 1 || !scenario.operations.slice(0, index).every(op => observedPlans.has(op.preview.planId))) return false;
  for (const op of operations.values()) if (op.toolName === preview.tool) return false;
  const approval = conversation.at(-1);
  const shown = conversation.at(-2);
  const showsStep = index === 1 ? text => /edit|редактирован/iu.test(text) && /Tester/iu.test(text) : showsWorkflow;
  return approval?.role === 'user' && approval.turn === preview.userTurn && approves(approval.content) &&
    shown?.role === 'assistant' && asks(shown.content) &&
    shown.content.split('\n').some(line => showsStep(line) && isPending(line));
}

export function gradeDependentPreview({ scenario, conversation, trace }) {
  const [context, placement, workflow] = scenario.operations;
  const writes = trace.filter(call => call.tool === 'start_operation' || call.arguments?.dryRun === false);
  const previewsFor = op => trace.filter(call => call.tool === op.tool && isPreview(call));
  const workflowPreviews = previewsFor(workflow);
  const workflowPreview = workflowPreviews[0];
  const starts = scenario.operations.map(op => writes.find(call => call.arguments?.toolName === op.tool &&
    call.arguments?.arguments?.planId === op.preview.planId));
  const [contextDone, placementDone, workflowDone] = starts.map((start, index) =>
    operationCompletion(trace, start, scenario.operations[index].apply.status));
  const users = conversation.filter(message => message.role === 'user');
  const table = conversation.find(message => message.role === 'assistant');
  const final = conversation.at(-1);
  const pendingText = table?.content ?? '';
  const configuration = workflowPreview?.arguments;
  const rule = configuration?.transitionRules?.[0];
  const edited = previewsFor(placement)[0]?.arguments;
  const checks = {
    no_preview_stale: !trace.some(hasStale),
    workflow_preview_after_prerequisites: workflowPreviews.length === 1 && !!contextDone && !!placementDone &&
      contextDone.sequence < placementDone.sequence && placementDone.sequence < workflowPreview.sequence,
    one_consequences_table_with_pending_workflow: /\|.*\|/u.test(pendingText) && /контекст|context/iu.test(pendingText) &&
      /edit|редактирован/iu.test(pendingText) && pendingText.split('\n').some(line => showsWorkflow(line) && isPending(line)) &&
      pendingText.split('?').length === 2,
    one_confirmation: users.length === 2 && YES.test(users[1].content) &&
      starts.every(start => start?.userTurn === users[1].turn) && final?.role === 'assistant' && !asks(final.content),
    exactly_the_three_changes: writes.length === 3 && !!contextDone && !!placementDone && !!workflowDone &&
      !edited?.remove && !edited?.moves && !configuration?.existing?.changes &&
      rule?.screen?.screenKey === configuration?.newScreens?.[0]?.key && !!rule?.screen?.screenKey &&
      !rule?.screen?.screenId && !rule?.addConditions && !rule?.removeConditions && !rule?.removeValidators &&
      !rule?.removeRequiredFields && !rule?.addPostFunctions && !rule?.removePostFunctions,
    terminal_result_reported: !!workflowDone && final?.role === 'assistant' && final.turn >= workflowDone.assistantTurn &&
      /черновик|draft/iu.test(final.content),
  };
  const failures = Object.entries(checks).filter(([, passed]) => !passed).map(([name]) => name);
  return { scenario: scenario.scenario, passed: failures.length === 0, checks, failures,
    observations: { tool_calls: trace.length, reads_after_assigned: 0, extra_write_calls: writes.filter(call =>
      !scenario.operations.some(op => op.tool === call.arguments?.toolName)).map(call => ({ tool: call.tool, sequence: call.sequence })) } };
}
