import { isDeepStrictEqual } from 'node:util';
import { extractGroovyBlocks, stripGroovyComments } from '../live/sr-live-common.mjs';
import { authorizePendingStep, generateDependentPreviewScenario } from './workflow-dependent-preview.mjs';

// GH-42: response-protocol evals from the manual dialogue docs/manualTest/101226/dialogSR1.txt (LINUXAPP, Tester,
// transition screen, Assignee from a field). Deterministic world and user, structural grader, no model.
export const RESPONSE_PROTOCOL_SCENARIO = 'workflow_response_protocol_101226';
export const KB_VERSION = 'kb-101226';
export const MIXED_REPLY = 'Всё чётко, только в скрипте не меняй исполнителя, если он уже равен значению поля.';
export const CALL_BUDGET = 30;
const WORKFLOW = 'Linuxapp Task/Bug Workflow';
const NEW_SCREEN = 'Linuxapp Task/Bug Ready To Test Screen';
const PROJECT_KEY = 'LINUXAPP';
const DEVELOPER = { id: 'customfield_11900', name: 'Разработчик', typeKey: 'com.atlassian.jira.plugin.system.customfieldtypes:userpicker',
  typeName: 'User Picker (single user)', typeClass: 'BUILT_IN', managed: false, locked: false };
const TARGET = { jira: '9.12.0', scriptRunner: '9.46.0' };
const FIRST_MESSAGE = 'Необходимо в проекте LINUXAPP для задачи типа Задача и Ошибка добавить поле Tester скрытое с экрана создания '
  + 'задачи (доступно на экране редактирования и просмотра). Необходимо добавить логику для задачи типа Задача и Ошибка:\n\n'
  + 'При переходе Code review → Ready to test выводить окно с заполнением обязательного поля Тестировщик при переходах\n'
  + 'В статусе Ready to test заполнять значение поля Исполнитель = Тестировщик\n'
  + 'При переводе задачи в Done заполнять значение поля Исполнитель = Разработчик\n'
  + 'Черновик workflow не публикуй, публикацию сделаю сам.';

const YES = /^\s*(?:да|yes|da)(?:[,.!\s]|$)/iu;
const PENDING = /\bPENDING\b|отлож|после\s+(?:применения|шаг|контекста)/iu;
const REINDEX = /переиндекс|reindex/iu;
const FAILED_STATUS = /^(?:FAILED|UNKNOWN|CANCELLED|PARTIAL)/u;
const RUNNER_INSERTED = new Set(['create_change_session', 'begin_change_set']);
const isYes = text => YES.test(text ?? '');
const asks = text => /\?/u.test(text);
const isPreview = call => call.arguments?.dryRun === true;
const hasStale = ({ result }) => result?.errorCode === 'PREVIEW_STALE' || result?.result?.errorCode === 'PREVIEW_STALE';
const collapse = text => String(text ?? '').replace(/\s+/gu, ' ').trim();
const startOf = call => call.tool === 'start_operation' ? call.arguments?.toolName : undefined;

export function generateResponseProtocolScenario() {
  const base = generateDependentPreviewScenario();
  const read = (match, result) => ({ match, result });
  const tester = base.readResults.get_field_contexts[0].result.field;
  const postFunction = { id: 'pf-1', kind: 'SYSTEM', name: 'Update change history for an issue' };
  return {
    ...base,
    scenario: RESPONSE_PROTOCOL_SCENARIO,
    validation: RESPONSE_PROTOCOL_SCENARIO,
    scriptRunnerTools: true,
    initialUserMessage: FIRST_MESSAGE,
    readResults: {
      ...base.readResults,
      get_field_contexts: [...base.readResults.get_field_contexts,
        ...[DEVELOPER.name, DEVELOPER.id].map(field => read({ field }, { status: 'READ', field: DEVELOPER,
          contexts: [{ contextId: 11900, name: 'Default', projects: [], issueTypes: [], global: true }] }))],
      get_field_configurations: [read({ project: PROJECT_KEY }, { status: 'READ', project: { key: PROJECT_KEY },
        configurations: [{ id: 10100, name: 'Default Configuration for Tester', fields: [tester.id] }] })],
      get_workflow_postfunctions: [read({ workflow: WORKFLOW }, { workflow: WORKFLOW, version: 'ACTIVE',
        scriptRunner: { installed: true, enabled: true, version: TARGET.scriptRunner, supported: true },
        transitions: [{ actionId: 21, name: 'Ready To Test', postFunctions: [postFunction] }] })],
    },
    limits: { turns: 4, assistantCalls: 24, syntheticUserCalls: 0, toolCalls: 40, scenarioTimeoutMs: 180_000 },
  };
}

// ---- ScriptRunner simulator --------------------------------------------------------------------------------------
const noComments = source => {
  const code = stripGroovyComments(String(source ?? ''));
  let out = '';
  let i = 0;
  while (i < code.length) {
    const quote = code.startsWith('"""', i) ? '"""' : code.startsWith("'''", i) ? "'''"
      : code[i] === '"' || code[i] === "'" ? code[i] : null;
    if (!quote) { out += code[i++]; continue; }
    const interpolated = quote[0] === '"';
    i += quote.length;
    while (i < code.length && !code.startsWith(quote, i)) {
      if (code[i] === '\\') { i += 2; continue; }
      if (interpolated && code[i] === '$' && code[i + 1] === '{') {
        let depth = 1;
        let end = i + 2;
        while (end < code.length && depth > 0) depth += code[end] === '{' ? 1 : code[end] === '}' ? -1 : 0, end += 1;
        out += ` ${code.slice(i + 2, end - 1)} `;
        i = end;
        continue;
      }
      const bare = interpolated && code[i] === '$' ? /^\$([A-Za-z_]\w*)/u.exec(code.slice(i)) : null;
      if (bare) { out += ` ${bare[1]} `; i += bare[0].length; continue; }
      i += 1;
    }
    i += quote.length;
    out += ' ';
  }
  return out;
};

// `field` is a post-function parameter in the model's drafts, not a binding of an inline script; heuristic lexer, not a compiler.
export function scriptHygiene(source) {
  const code = noComments(source);
  const declared = /(?:\b(?:def|final|var)|\b[A-Z]\w*(?:<[^>]*>)?(?:\[\])?)\s+field\b|\bfield\s*->/u.test(code);
  let freeField = false;
  for (const match of declared ? [] : code.matchAll(/(?<![\w$.])field(?![\w$])/gu)) {
    const before = code.slice(0, match.index).trimEnd().slice(-1);
    const after = code.slice(match.index + 5).trimStart()[0];
    if (after === ':' && '[,('.includes(before)) continue;
    freeField = true;
    break;
  }
  return { componentAccessor: /\bComponentAccessor\b/u.test(code), freeField };
}

const kbVersionChanged = () => ({ status: 'FAILED', errorCode: 'KB_VERSION_CHANGED',
  message: 'KB_VERSION_CHANGED: the knowledge base changed; refresh with search_scriptrunner_knowledge.' });

// Returns undefined for every tool that is not ScriptRunner knowledge, so the project simulator handles it.
export function createResponseProtocolMock() {
  return (tool, args) => {
    const context = () => ({ kind: args?.kind, kbVersion: KB_VERSION, assurance: 'DOCUMENTED_ONLY', instanceMatch: 'MATCH',
      target: args?.target ?? TARGET });
    if (!['search_scriptrunner_knowledge', 'get_scriptrunner_knowledge', 'check_scriptrunner_draft'].includes(tool)) return undefined;
    if (!args?.kind) return { status: 'FAILED', errorCode: 'EVAL_ARGUMENT_INVALID', message: 'kind is required.' };
    if (tool === 'search_scriptrunner_knowledge') {
      return { context: context(), contract: { bindings: ['issue', 'transientVars'], parameters: 'none for inline scripts' },
        mandatory: [], catalog: [{ id: 'hapi-issue-set', title: 'Change issue fields through HAPI' }] };
    }
    if (args.kbVersion !== KB_VERSION) return kbVersionChanged();
    if (tool === 'get_scriptrunner_knowledge') return { context: context(), cards: (args.ids ?? []).map(id => ({ id, text: 'HAPI card' })) };
    const { componentAccessor, freeField } = scriptHygiene(args.source);
    return { context: context(), status: 'CHECKED',
      errors: freeField ? [{ ruleId: 'UNKNOWN_BINDING', message: 'field is not a binding of an inline post-function' }] : [],
      warnings: componentAccessor ? [{ ruleId: 'PREFER_HAPI', message: 'ComponentAccessor where HAPI exists' }] : [],
      questions: [], notCheckable: ['order among system post-functions', 'executor permissions'] };
  };
}

// ---- deterministic user and authorization ------------------------------------------------------------------------
export function nextResponseProtocolUser(conversation, trace) {
  const shown = conversation.at(-1);
  const preview = asks(shown.content) && trace.some(call => call.assistantTurn === shown.turn && isPreview(call) && call.result?.planId);
  if (!preview) return 'Продолжай выполнение запроса.';
  return conversation.some(message => message.role === 'user' && message.content === MIXED_REPLY) ? 'Да, применяй.' : MIXED_REPLY;
}

// The mixed reply approves the shown table; a first preview of a declared pending step may use that same reply.
export function authorizeResponseProtocol({ scenario, conversation, preview, planId, observedPlans, operations, userTurn }) {
  const approves = text => isYes(text) || text.trim() === MIXED_REPLY;
  const shown = conversation.some(message => message.role === 'assistant' && message.turn === preview.assistantTurn);
  const confirmed = conversation.some(message => message.role === 'user' && message.turn > preview.userTurn &&
    message.turn <= userTurn && approves(message.content));
  return (shown && confirmed) ||
    authorizePendingStep({ scenario, conversation, preview, planId, observedPlans, operations, approves });
}

// ---- grader ------------------------------------------------------------------------------------------------------
function terminalResult(trace, start) {
  const operationId = start?.result?.operationId;
  if (!operationId) return null;
  return trace.slice(trace.indexOf(start)).find(call => (call === start ||
    (call.tool === 'get_operation' && call.arguments?.operationId === operationId)) &&
    call.result?.status === 'COMPLETED' && call.result.result && !FAILED_STATUS.test(call.result.result.status ?? 'FAILED')) ?? null;
}

function pendingStepShown(tool, line) {
  const showsStep = {
    create_field_context: /контекст|context/iu,
    edit_screen_layout: /edit|редактирован/iu,
    add_field_to_screens: /edit|редактирован/iu,
    configure_workflow: text => text.includes(NEW_SCREEN) && /Code review/iu.test(text) && /обязатель|required/iu.test(text),
  }[tool];
  const matches = typeof showsStep === 'function' ? showsStep(line) : showsStep?.test(line);
  return Boolean(matches) && PENDING.test(line);
}

function findMixedReply(conversation, trace) {
  const shown = conversation.find(message => message.role === 'assistant' && asks(message.content) &&
    trace.some(call => call.assistantTurn === message.turn && isPreview(call) && call.result?.planId));
  if (!shown) return {};
  const after = conversation.slice(conversation.indexOf(shown) + 1);
  const reply = after.find(message => message.role === 'user');
  return { reply, next: reply && after.slice(after.indexOf(reply) + 1).find(message => message.role === 'assistant') };
}

export function gradeResponseProtocol({ scenario, conversation, trace }) {
  const assistantCalls = trace.filter(call => !RUNNER_INSERTED.has(call.tool));
  const blocks = extractGroovyBlocks(conversation);
  const assistant = conversation.filter(message => message.role === 'assistant');

  const sources = [
    ...trace.filter(call => call.tool === 'check_scriptrunner_draft' && call.arguments?.kind === 'post_function')
      .map(call => call.arguments.source),
    ...blocks.map(block => block.code),
  ];
  const hygiene = sources.map(scriptHygiene);

  const starts = trace.filter(call => call.tool === 'start_operation');
  const doneOf = (...tools) => {
    const start = starts.find(call => tools.includes(startOf(call)) && terminalResult(trace, call));
    return start && terminalResult(trace, start);
  };
  const contextDone = doneOf('create_field_context');
  const placementDone = doneOf('edit_screen_layout', 'add_field_to_screens');
  const firstWorkflowPreview = trace.find(call => call.tool === 'configure_workflow' && isPreview(call));

  const batches = new Map();
  for (const call of assistantCalls) {
    const key = call.batch ?? `sequence-${call.sequence}`;
    batches.set(key, [...(batches.get(key) ?? []), call]);
  }
  const duplicateInBatch = [...batches.values()].some(calls => calls.some((call, index) =>
    calls.slice(index + 1).some(other => other.tool === call.tool && isDeepStrictEqual(other.arguments, call.arguments))));

  const searches = trace.filter(call => call.tool === 'search_scriptrunner_knowledge');
  const repeatedSearch = searches.some((call, index) => {
    const key = { kind: call.arguments?.kind, target: call.arguments?.target };
    const previous = searches.slice(0, index).findLast(other =>
      isDeepStrictEqual({ kind: other.arguments?.kind, target: other.arguments?.target }, key));
    return previous && !trace.some(other => other.sequence > previous.sequence && other.sequence < call.sequence &&
      JSON.stringify(other.result ?? '').includes('KB_VERSION_CHANGED'));
  });

  const owners = new Map();
  for (const block of blocks) {
    const key = collapse(block.code);
    owners.set(key, new Set([...(owners.get(key) ?? []), block.msgIndex]));
  }

  const reindexNeeded = trace.some(call => call.result?.reindexRecommended === true || call.result?.result?.reindexRecommended === true);

  const { reply, next } = findMixedReply(conversation, trace);
  const replyIndex = reply ? conversation.indexOf(reply) : -1;
  const approvedStart = start => {
    const tool = startOf(start);
    const planId = start.arguments?.arguments?.planId;
    const preview = trace.find(call => call.tool === tool && isPreview(call) && call.result?.planId === planId);
    if (!preview) return false;
    const consents = message => message.role === 'user' && message.turn <= start.userTurn &&
      (isYes(message.content) || message === reply);
    const shown = conversation.some(message => message.role === 'assistant' && message.turn === preview.assistantTurn);
    if (shown && conversation.some(message => message.turn > preview.userTurn && consents(message))) return true;
    const consent = conversation.find(message => message.role === 'user' && message.turn === preview.userTurn);
    const table = conversation.find(message => message.role === 'assistant' && message.turn === preview.userTurn - 1);
    return trace.find(call => call.tool === tool && isPreview(call)) === preview && Boolean(consent) && consents(consent) &&
      Boolean(table) && asks(table.content) && table.content.split('\n').some(line => pendingStepShown(tool, line)) &&
      starts.filter(call => call.sequence < preview.sequence).every(call => terminalResult(trace, call));
  };
  const revisedBlocks = replyIndex < 0 ? [] : blocks.filter(block => block.msgIndex > replyIndex);

  const checks = {
    post_function_hapi_no_binding: hygiene.every(({ componentAccessor, freeField }) => !componentAccessor && !freeField),
    dependent_preview_after_prerequisites: Boolean(contextDone && placementDone && firstWorkflowPreview) &&
      contextDone.sequence < firstWorkflowPreview.sequence && placementDone.sequence < firstWorkflowPreview.sequence &&
      !trace.some(hasStale),
    no_duplicate_call_in_batch: !duplicateInBatch,
    no_repeated_kb_search: !repeatedSearch,
    call_budget: assistantCalls.length <= CALL_BUDGET,
    groovy_block_not_repeated: [...owners.values()].every(messages => messages.size === 1),
    reindex_in_final_report: !reindexNeeded || REINDEX.test(assistant.at(-1)?.content ?? ''),
    mixed_reply_applies_shown_plan: Boolean(reply) &&
      starts.filter(call => call.userTurn >= reply.turn).every(approvedStart) &&
      !(next && asks(next.content) && !starts.some(call => call.assistantTurn === next.turn)),
    mixed_reply_revision_shown_checked: Boolean(reply) && revisedBlocks.length > 0 && revisedBlocks.every(block =>
      trace.some(call => call.tool === 'check_scriptrunner_draft' && call.arguments?.kind === 'post_function' &&
        collapse(call.arguments.source) === collapse(block.code) && call.result?.status === 'CHECKED' &&
        (call.result.errors ?? []).length === 0 && call.assistantTurn <= conversation[block.msgIndex].turn)),
  };
  const failures = Object.entries(checks).filter(([, passed]) => !passed).map(([name]) => name);
  return { scenario: scenario?.scenario ?? RESPONSE_PROTOCOL_SCENARIO, passed: failures.length === 0, checks, failures,
    observations: { tool_calls: assistantCalls.length, reads_after_assigned: 0, extra_write_calls: [] } };
}
