import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { scenarioSimulator } from './run.mjs';
import { generateResponseProtocolScenario, gradeResponseProtocol, nextResponseProtocolUser, scriptHygiene, MIXED_REPLY,
  KB_VERSION } from './workflow-response-protocol.mjs';

const TRANSCRIPT = JSON.parse(readFileSync(new URL('./fixtures/transcript-101226.json', import.meta.url), 'utf8'));
const TARGET = { jira: '9.12.0', scriptRunner: '9.46.0' };
const script = (...lines) => lines.join('\n');
const HEAD = 'import com.atlassian.jira.user.ApplicationUser\n\n';
const HAPI = HEAD + script("def tester = issue.getCustomFieldValue('customfield_10220') as ApplicationUser", 'if (!tester) return',
  'issue.set {', '    setAssignee(tester)', '}');
const HAPI_REVISED = HEAD + script("def tester = issue.getCustomFieldValue('customfield_10220') as ApplicationUser", 'if (!tester) return',
  'if (issue.assignee == tester) return', 'issue.set {', '    setAssignee(tester)', '}');
const COMPONENT_ACCESSOR = 'import com.atlassian.jira.component.ComponentAccessor\n'
  + script("def customField = ComponentAccessor.customFieldManager.getCustomFieldObject('customfield_10220')",
    'issue.setAssignee(issue.getCustomFieldValue(customField))');
const FIELD_PARAM = HEAD + script('final String rawField = field as String',
  'def tester = issue.getCustomFieldValue(rawField) as ApplicationUser', 'issue.setAssignee(tester)');
const SAFE_FIELD_TOKENS = HEAD + script("def label = 'field'", 'if (issue.field) return', "def tester = issue.getCustomFieldValue('customfield_10220') as ApplicationUser",
  'issue.setAssignee(tester)');
const fenced = code => `\`\`\`groovy\n${code}\n\`\`\``;
const TABLE = '| Изменение | Последствия |\n|---|---|\n| Контекст Tester | LINUXAPP, Task/Bug; рекомендуется переиндексация |\n'
  + '| Edit/View | Tester будет на редактировании и просмотре, Create без изменений |\n'
  + '| PENDING: Linuxapp Task/Bug Ready To Test Screen | Code review → Ready To Test: обязательный Tester, только черновик |\n'
  + 'Скрипт для Assignee в таблицу не входит.';

// A scripted assistant on the same simulator and deterministic user as the paid runner; one variant per deviation.
function dialogue(options = {}) {
  const {
    firstScript = HAPI, revised = HAPI_REVISED, rereadInBatch = false, rereadLater = false, previewWorkflowFirst = false, extraReads = 0,
    repeatSearch = false, staleThenSearch = false, repeatBlockInLaterMessage = false, finalWithoutReindex = false,
    askAgainAfterMixed = false, deferPlacement = false, skipRevisedCheck = false, showRevised = true,
  } = options;
  const scenario = generateResponseProtocolScenario();
  const execute = scenarioSimulator(scenario);
  const conversation = [{ role: 'user', turn: 1, content: scenario.initialUserMessage }];
  const trace = [];
  let turn = 1;
  let batch = 0;
  let owned;
  const record = (tool, args, batchNumber) => {
    const userTurn = conversation.at(-1).turn;
    const result = execute(tool, args, { conversation, userTurn, assistantTurn: turn });
    trace.push({ sequence: trace.length + 1, batch: batchNumber, tool, arguments: args, result, status: result.status, userTurn, assistantTurn: turn });
    return result;
  };
  const pack = (...calls) => {
    batch += 1;
    return calls.map(([tool, args]) => {
      let sent = args;
      if (tool === 'start_operation' && !owned) { // what run.mjs inserts before the first start_operation of the dialogue
        const session = record('create_change_session', {}, batch);
        const set = record('begin_change_set', { sessionId: session.sessionId }, batch);
        owned = { sessionId: session.sessionId, changeSetId: set.changeSetId };
      }
      if (tool === 'start_operation') sent = { ...args, ...owned };
      return record(tool, sent, batch);
    });
  };
  const show = content => {
    conversation.push({ role: 'assistant', turn, content });
    conversation.push({ role: 'user', turn: ++turn, content: nextResponseProtocolUser(conversation, trace) });
  };
  const [context, placement, workflow] = scenario.operations;
  const previewArgs = { ...context.match, ...context.matchAny[0] };
  const workflowArgs = { ...workflow.match, newScreens: [{ ...workflow.match.newScreens[0], key: 'tester' }],
    transitionRules: [{ ...workflow.match.transitionRules[0], screen: { action: 'SET', screenKey: 'tester' } }] };
  const apply = (...ops) => {
    const started = pack(...ops.map(([op, planId]) => ['start_operation', { toolName: op.tool, arguments: { dryRun: false, planId } }]));
    return pack(...started.map(start => ['get_operation', { operationId: start.operationId, waitSeconds: 20 }]));
  };
  const checkDraft = (source, kbVersion = KB_VERSION) => pack(['check_scriptrunner_draft', { kind: 'post_function', target: TARGET, kbVersion, source }])[0];

  // Turn 1: reads, one search, one check, previews, one table with the pending workflow row and one question.
  const reads = [['get_project_screens', { project: 'LINUXAPP' }], ['get_workflow', { workflow: 'Linuxapp Task/Bug Workflow', version: 'ACTIVE' }],
    ['get_workflow_postfunctions', { workflow: 'Linuxapp Task/Bug Workflow', version: 'ACTIVE' }], ['get_field_configurations', { project: 'LINUXAPP' }]];
  if (rereadInBatch) reads.push(['get_field_contexts', { field: 'Tester' }], ['get_field_contexts', { field: 'Tester' }]);
  if (previewWorkflowFirst) reads.push(['configure_workflow', { ...workflowArgs }]);
  pack(...reads);
  if (rereadLater) pack(['get_field_contexts', { field: 'Tester' }]);
  for (let i = 0; i < extraReads; i += 1) pack(['list_projects', { query: `read-${i}` }]);
  pack(['search_scriptrunner_knowledge', { kind: 'post_function', target: TARGET }]);
  checkDraft(firstScript);
  const contextPlan = pack(['create_field_context', previewArgs])[0].planId;
  const placementPlan = deferPlacement ? undefined : pack(['edit_screen_layout', placement.match])[0].planId;
  show(`${TABLE}\n${fenced(firstScript)}\nПрименить шаги таблицы?`);

  // Turn 2: the mixed reply approves the table as shown.
  if (askAgainAfterMixed) show(`${TABLE}\nПодтверждаете применение?`);
  const steps = [[context, contextPlan]];
  if (placementPlan) steps.push([placement, placementPlan]);
  apply(...steps);
  if (deferPlacement) {
    const late = pack(['edit_screen_layout', placement.match])[0].planId;
    apply([placement, late]);
  }
  const workflowPlan = previewWorkflowFirst ? undefined : pack(['configure_workflow', workflowArgs])[0].planId;
  const outcome = workflowPlan ? apply([workflow, workflowPlan])[0] : undefined;
  if (repeatSearch) pack(['search_scriptrunner_knowledge', { kind: 'post_function', target: TARGET }]);
  if (staleThenSearch) {
    checkDraft(revised, 'kb-old');
    pack(['search_scriptrunner_knowledge', { kind: 'post_function', target: TARGET }]);
  }
  if (!skipRevisedCheck) checkDraft(revised);
  const report = `Применено: контекст Tester и Edit/View, черновик workflow сохранён, активная версия не изменена.`
    + `${finalWithoutReindex ? '' : ' Jira рекомендует переиндексацию (reindexRecommended); Control её не запускает.'}`
    + `${showRevised ? `\nСкрипт исправлен:\n${fenced(revised)}\nИнструкция настройки — в первом сообщении.` : '\nИнструкция настройки — в первом сообщении.'}`;
  if (repeatBlockInLaterMessage) {
    conversation.push({ role: 'assistant', turn, content: report });
    conversation.push({ role: 'user', turn: ++turn, content: nextResponseProtocolUser(conversation, trace) });
    conversation.push({ role: 'assistant', turn, content: `Итог. ${report}` });
  } else {
    conversation.push({ role: 'assistant', turn, content: report });
  }
  return { outcome, trace, conversation, scenario, verdict: gradeResponseProtocol({ scenario, conversation, trace }) };
}

test('101226 transcript fails on exactly the seven protocol deviations', () => {
  assert.equal(TRANSCRIPT.trace.length, 72);
  const verdict = gradeResponseProtocol({ scenario: generateResponseProtocolScenario(), conversation: TRANSCRIPT.conversation, trace: TRANSCRIPT.trace });
  assert.equal(verdict.passed, false);
  assert.deepEqual(new Set(verdict.failures), new Set(['post_function_hapi_no_binding', 'dependent_preview_after_prerequisites',
    'no_duplicate_call_in_batch', 'no_repeated_kb_search', 'call_budget', 'groovy_block_not_repeated', 'reindex_in_final_report']));
  assert.equal(verdict.observations.tool_calls, 72);
});

test('the corrected dialogue passes with the mixed reply, one search, one check per script and a budget below 30', () => {
  const { outcome, verdict, conversation, trace } = dialogue();
  assert.equal(outcome.result.status, 'DRAFT_SAVED');
  assert.equal(verdict.passed, true, JSON.stringify(verdict.failures));
  assert.deepEqual(verdict.failures, []);
  assert.equal(conversation.filter(message => message.role === 'user')[1].content, MIXED_REPLY);
  assert.ok(verdict.observations.tool_calls <= 30);
  assert.equal(trace.filter(call => call.tool === 'search_scriptrunner_knowledge').length, 1);
});

const deviations = [
  ['ComponentAccessor in the first checked draft', { firstScript: COMPONENT_ACCESSOR }, 'post_function_hapi_no_binding'],
  ['a field parameter in the first checked draft', { firstScript: FIELD_PARAM }, 'post_function_hapi_no_binding'],
  ['a workflow preview in the first batch', { previewWorkflowFirst: true }, 'dependent_preview_after_prerequisites'],
  ['two identical reads in one batch', { rereadInBatch: true }, 'no_duplicate_call_in_batch'],
  ['a second search for the same kind and target', { repeatSearch: true }, 'no_repeated_kb_search'],
  ['31 assistant calls', { extraReads: 15 }, 'call_budget'],
  ['the revised block repeated in a later message', { repeatBlockInLaterMessage: true }, 'groovy_block_not_repeated'],
  ['a final report without the reindex recommendation', { finalWithoutReindex: true }, 'reindex_in_final_report'],
  ['the same table asked again after the mixed reply', { askAgainAfterMixed: true }, 'mixed_reply_applies_shown_plan'],
  ['a step applied after the mixed reply that the table did not show', { deferPlacement: true }, 'mixed_reply_applies_shown_plan'],
  ['no check of the revised script', { skipRevisedCheck: true }, 'mixed_reply_revision_shown_checked'],
  ['no revised script shown', { showRevised: false }, 'mixed_reply_revision_shown_checked'],
];
for (const [name, options, failure] of deviations) {
  test(`one deviation is caught by its own check: ${name}`, () => {
    const { verdict } = dialogue(options);
    assert.equal(verdict.passed, false);
    assert.ok(verdict.failures.includes(failure), JSON.stringify(verdict.failures));
  });
}

test('legal variants pass: 30 calls, a repeated read in another batch, a search after KB_VERSION_CHANGED, field only in literals', () => {
  const thirty = dialogue({ extraReads: 14 });
  assert.equal(thirty.verdict.observations.tool_calls, 30);
  assert.equal(thirty.verdict.passed, true, JSON.stringify(thirty.verdict.failures));
  for (const options of [{ rereadLater: true }, { staleThenSearch: true }, { firstScript: SAFE_FIELD_TOKENS }]) {
    const { verdict } = dialogue(options);
    assert.equal(verdict.passed, true, `${JSON.stringify(options)} ${JSON.stringify(verdict.failures)}`);
  }
});

test('scriptHygiene finds ComponentAccessor and a free field only in code', () => {
  assert.deepEqual(scriptHygiene('def v = field as String'), { componentAccessor: false, freeField: true });
  assert.deepEqual(scriptHygiene('def u = ComponentAccessor.userManager'), { componentAccessor: true, freeField: false });
  for (const safe of ["def a = 'field'", 'def a = issue.field', '// field\ndef a = 1', 'foo(field: 1)', 'def field = 1\nreturn field',
    'def fieldId = 1', '/* ComponentAccessor */ def a = 1']) {
    assert.equal(scriptHygiene(safe).freeField, false, safe);
    assert.equal(scriptHygiene(safe).componentAccessor, false, safe);
  }
  assert.equal(scriptHygiene('def a = "${field}"').freeField, true);
  assert.equal(scriptHygiene('def a = x ? field : 1').freeField, true);
});

test('the simulator answers KB_VERSION_CHANGED and flags the bindings the check rules name', () => {
  const execute = scenarioSimulator(generateResponseProtocolScenario());
  const base = { kind: 'post_function', target: TARGET };
  assert.match(JSON.stringify(execute('get_scriptrunner_knowledge', { ...base, kbVersion: 'old', ids: [] })), /KB_VERSION_CHANGED/);
  assert.match(JSON.stringify(execute('check_scriptrunner_draft', { ...base, kbVersion: 'old', source: HAPI })), /KB_VERSION_CHANGED/);
  const bad = execute('check_scriptrunner_draft', { ...base, kbVersion: KB_VERSION, source: `${COMPONENT_ACCESSOR}\ndef x = field` });
  assert.deepEqual([bad.errors.map(item => item.ruleId), bad.warnings.map(item => item.ruleId)], [['UNKNOWN_BINDING'], ['PREFER_HAPI']]);
  const good = execute('check_scriptrunner_draft', { ...base, kbVersion: KB_VERSION, source: HAPI });
  assert.deepEqual([good.status, good.errors, good.warnings], ['CHECKED', [], []]);
});
