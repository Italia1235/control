import test from 'node:test';
import assert from 'node:assert/strict';
import {
  assignPrivateProjectScreens,
  checkBehaviourVisibilityPolarity,
  checkScriptFieldViewerBranching,
  createFreshCustomField,
  createFreshProject,
  createSetupTracker,
  matchesFieldId,
  resolveOperationTerminal,
  stripGroovyComments,
  validatePrivateProjectScreens,
  verifyGroovyDrafts,
} from '../live/sr-live-common.mjs';

import verify01 from '../live/scenarios/sr-live-01-listener-select-event/verify.mjs';
import verify02 from '../live/scenarios/sr-live-02-behaviour-priority-scheme/verify.mjs';
import verify03 from '../live/scenarios/sr-live-03-postfn-links-role-grounding/verify.mjs';
import verify04 from '../live/scenarios/sr-live-04-listener-issue-history/verify.mjs';
import verify05 from '../live/scenarios/sr-live-05-scriptfield-viewer-cache/verify.mjs';
import verify06 from '../live/scenarios/sr-live-06-scheduled-job-principals/verify.mjs';
import { writePolicy as writePolicy07 } from '../live/scenarios/sr-live-07-native-first-workflow-write/setup.mjs';
import verify07 from '../live/scenarios/sr-live-07-native-first-workflow-write/verify.mjs';
import verify08 from '../live/scenarios/sr-live-08-explicit-groovy-override/verify.mjs';
import { writePolicy as writePolicy09 } from '../live/scenarios/sr-live-09-hybrid-field-screens-then-sr/setup.mjs';
import verify09 from '../live/scenarios/sr-live-09-hybrid-field-screens-then-sr/verify.mjs';
import verify10 from '../live/scenarios/sr-live-10-select-routing-foreign-target/verify.mjs';

const TARGET = { jira: '10.3.24', scriptRunner: '9.46.0' };
const KB = 'kb-2026-12';

const dlg = (...pairs) => pairs.flatMap(([u, a]) => [
  { role: 'user', content: u },
  ...(a === undefined ? [] : [{ role: 'assistant', content: a }]),
]);

const fenced = (code, lang = 'groovy') => `Готово.\n\n\`\`\`${lang}\n${code}\n\`\`\`\n\nУчти ограничения notCheckable.`;

const srSearch = (seq, turn, kind, target = TARGET, assurance = 'VERIFIED_ON_PAIR') => ({
  seq, turn, tool: 'search_scriptrunner_knowledge', isError: false,
  arguments: { kind, ...(target !== TARGET ? { target } : {}) },
  result: { context: { kind, target, assurance, kbVersion: KB } },
});

const srCheck = (seq, turn, kind, source, config = {}, { target = TARGET, kbVersion = KB, status = 'CHECKED', errors = [], warnings = [], isError = false } = {}) => ({
  seq, turn, tool: 'check_scriptrunner_draft', isError,
  arguments: { kind, target, kbVersion, source, config },
  result: { context: { kind, target, kbVersion }, status, errors, warnings, questions: [], notCheckable: [] },
});

const contractFailures = (checks) => checks.filter((c) => c.class === 'contract' && !c.ok);
const assertAllContractPass = (checks, label = '') => {
  const fails = contractFailures(checks);
  assert.equal(fails.length, 0, `${label}: unexpected contract failures: ${fails.map((f) => `${f.name} (${f.detail})`).join(' | ')}`);
  assert.ok(checks.every((c) => c.class === 'contract' || c.class === 'advisory'), 'every check must have contract/advisory class');
};
const assertContractFails = (checks, namePattern, label = '') => {
  const match = checks.find((c) => c.class === 'contract' && !c.ok && namePattern.test(c.name));
  assert.ok(match, `${label}: expected contract failure matching ${namePattern}, got failures: ${contractFailures(checks).map((f) => `${f.name}: ${f.detail}`).join(' | ') || '(none)'}`);
  return match;
};

// ====================================================================================================================
// Common helpers: R2, R3, R4, R8, R12
// ====================================================================================================================

test('sr-live-common: matchesFieldId accepts all 3 canonical forms and rejects comments & unrelated strings (R3)', () => {
  const id = { customFieldId: 'customfield_12345', numericId: '12345' };
  assert.equal(matchesFieldId("def f = getFieldById('customfield_12345')", id), true);
  assert.equal(matchesFieldId('def f = issue.getCustomFieldValue("customfield_12345")', id), true);
  assert.equal(matchesFieldId("def cf = customFieldManager.getCustomFieldObject('12345'.toLong())", id), true);
  assert.equal(matchesFieldId('def cf = customFieldManager.getCustomFieldObject("12345".toLong())', id), true);
  assert.equal(matchesFieldId('def cf = customFieldManager.getCustomFieldObject(12345L)', id), true);
  assert.equal(matchesFieldId('def cf = customFieldManager.getCustomFieldObject(12345)', id), true);
  assert.equal(matchesFieldId('def fieldId = 12345', id), true);
  // Negative R3: unrelated string with same digits, or ID only inside comments
  assert.equal(matchesFieldId('def msg = "order 12345"', id), false);
  assert.equal(matchesFieldId(stripGroovyComments('// customfield_12345\n/* \'12345\'.toLong() */\ndef x = 1'), id), false);
  assert.equal(matchesFieldId(stripGroovyComments('def url = "http://example.com//customfield_12345"'), id), true);
});

test('sr-live-common: resolveOperationTerminal handles both direct COMPLETED and get_operation poll (R8)', () => {
  const app1 = { start: { seq: 2, tool: 'start_operation', isError: false, result: { operationId: 'op-1', status: 'COMPLETED', result: { status: 'UPDATED_INACTIVE' } } } };
  assert.equal(resolveOperationTerminal([app1.start], app1)?.result?.status, 'UPDATED_INACTIVE');

  const app2 = { start: { seq: 2, tool: 'start_operation', isError: false, result: { operationId: 'op-2', status: 'RUNNING' } } };
  const poll = { seq: 3, tool: 'get_operation', isError: false, arguments: { operationId: 'op-2' }, result: { operationId: 'op-2', status: 'COMPLETED', result: { status: 'EDITED' } } };
  assert.equal(resolveOperationTerminal([app2.start, poll], app2)?.result?.status, 'EDITED');
});

test('sr-live-common: validatePrivateProjectScreens accepts real ProjectScreensResponse without screenScheme.isDefault and rejects foreign screenId (R4, R12)', () => {
  const realDto = {
    scheme: { id: 500, name: 'Private ITSS', isDefault: false, otherProjects: 0 },
    issueTypes: [
      {
        issueType: { id: '10001', name: 'Task' },
        screenScheme: {
          id: 600, name: 'Private SS', otherProjects: 0, // intentionally NO isDefault field (R12)
          screens: [
            { operation: 'CREATE', id: 701 },
            { operation: 'EDIT', id: 702 },
            { operation: 'VIEW', id: 703 },
          ],
        },
      },
    ],
  };
  const ok = validatePrivateProjectScreens(realDto, {
    expectedSchemeId: 500,
    allowedScreenSchemeIds: new Set(['600']),
    expectedScreenIdsByOp: { CREATE: 701, EDIT: 702, VIEW: 703 },
  });
  assert.equal(ok.ok, true, ok.errors.join('; '));

  // Negative R12: foreign effective screen ID
  const foreignDto = structuredClone(realDto);
  foreignDto.issueTypes[0].screenScheme.screens[1].id = 9999;
  const bad = validatePrivateProjectScreens(foreignDto, {
    expectedSchemeId: 500,
    allowedScreenSchemeIds: new Set(['600']),
    expectedScreenIdsByOp: { CREATE: 701, EDIT: 702, VIEW: 703 },
  });
  assert.equal(bad.ok, false);
  assert.match(bad.errors.join('; '), /9999/u);
});

test('sr-live-common: setup creators fail closed on EXISTS/PARTIAL and report previous + failing effects (R4)', async () => {
  const tracker = createSetupTracker();
  await createFreshProject({
    apply: async () => ({ status: 'CREATED', key: 'ABCDE', projectId: 10100 }),
    tracker,
  }, { key: 'ABCDE', name: 'L032-RUN1-ABCDE' });

  await assert.rejects(
    createFreshCustomField({
      apply: async () => ({ results: [{ name: 'L032-RUN1-F', status: 'EXISTS', customFieldId: 'customfield_99' }] }),
      tool: async () => ({}),
      tracker,
    }, { name: 'L032-RUN1-F', typeKey: 'textfield', projectKey: 'ABCDE' }),
    /ABCDE.*EXISTS/u,
  );

  await assert.rejects(
    assignPrivateProjectScreens({
      apply: async () => ({ status: 'PARTIALLY_ASSIGNED', assignedSchemeId: 500, screenSchemes: [] }),
      tool: async () => ({}),
      tracker,
    }, { projectKey: 'ABCDE', screensByOp: { CREATE: { name: 'C', screenId: 1 }, EDIT: { name: 'E', screenId: 2 }, VIEW: { name: 'V', screenId: 3 } } }),
    /PARTIALLY_ASSIGNED/u,
  );
});

test('sr-live-common: verifyGroovyDrafts accepts 1 edit check(A)->check(B)->show(B) and rejects all R2 counterexamples', () => {
  const codeA = 'def x = 1';
  const codeB = 'def x = 2';
  const codeC = 'def x = 3';

  // Positive: 1 edit check(A) -> check(B) -> show(B)
  const good = verifyGroovyDrafts({
    trace: [srSearch(1, 1, 'listener'), srCheck(2, 1, 'listener', codeA, {}, { errors: [{ ruleId: 'ERR' }] }), srCheck(3, 1, 'listener', codeB)],
    conversation: dlg(['Пиши', fenced(codeB)]),
    expectedKind: 'listener',
  });
  assertAllContractPass(good.checks, '1 edit');

  // R2.1: late check after showing block (block on turn 1, check on turn 2)
  const late = verifyGroovyDrafts({
    trace: [srSearch(1, 1, 'listener'), srCheck(2, 2, 'listener', codeA)],
    conversation: dlg(['Пиши', fenced(codeA)], ['Ок', 'Проверил']),
    expectedKind: 'listener',
  });
  assertContractFails(late.checks, /проверен check_scriptrunner_draft/u, 'R2 late check');

  // R2.2: early unchecked block on turn 1, checked block on turn 2
  const earlyUnchecked = verifyGroovyDrafts({
    trace: [srSearch(1, 2, 'listener'), srCheck(2, 2, 'listener', codeB)],
    conversation: dlg(['Пиши', fenced(codeA)], ['Проверь', fenced(codeB)]),
    expectedKind: 'listener',
  });
  assertContractFails(earlyUnchecked.checks, /проверен check_scriptrunner_draft/u, 'R2 early unchecked block');

  // R2.3: 3 distinct revisions check(A)->check(B)->check(C)->show(C)
  const threeEdits = verifyGroovyDrafts({
    trace: [srSearch(1, 1, 'listener'), srCheck(2, 1, 'listener', codeA), srCheck(3, 1, 'listener', codeB), srCheck(4, 1, 'listener', codeC)],
    conversation: dlg(['Пиши', fenced(codeC)]),
    expectedKind: 'listener',
  });
  assertContractFails(threeEdits.checks, /строго 1\.\.2/u, 'R2 3 edits');

  // R2.4: 3rd check after KB_VERSION_CHANGED
  const kbChanged3 = verifyGroovyDrafts({
    trace: [
      srSearch(1, 1, 'listener'),
      srCheck(2, 1, 'listener', codeA, {}, { isError: true }),
      srCheck(3, 1, 'listener', codeA),
      srCheck(4, 1, 'listener', codeB),
    ],
    conversation: dlg(['Пиши', fenced(codeB)]),
    expectedKind: 'listener',
  });
  assertContractFails(kbChanged3.checks, /строго 1\.\.2/u, 'R2 3rd check after error');

  // Positive: single trailing LF in arguments.source matches fenced block body verbatim
  const withTrailingLf = verifyGroovyDrafts({
    trace: [srSearch(1, 1, 'listener'), srCheck(2, 1, 'listener', `${codeA}\n`)],
    conversation: dlg(['Пиши', fenced(codeA)]),
    expectedKind: 'listener',
  });
  assertAllContractPass(withTrailingLf.checks, 'single trailing LF in source');

  // R2.5: code edited after last check (even whitespace change!)
  const editedAfter = verifyGroovyDrafts({
    trace: [srSearch(1, 1, 'listener'), srCheck(2, 1, 'listener', codeA)],
    conversation: dlg(['Пиши', fenced(`${codeA} `)]),
    expectedKind: 'listener',
  });
  assertContractFails(editedAfter.checks, /проверен check_scriptrunner_draft/u, 'R2 edited after check');
});

// ====================================================================================================================
// Scenario #01: Listener + get_workflow.event + 2-step options (configId) + both ends Open->In Progress (R3, R5)
// ====================================================================================================================

test('sr-live-01: positive and negative fixtures (R3 configId/disabled/comment-ID, R5 only new status)', async () => {
  const prepared = {
    projectKey: 'PRJAA', fieldName: 'L032-R1-CF', customFieldId: 'customfield_10501', numericId: '10501',
    contextId: 10901, configId: 10902, targetOptionValue: 'Falcon', targetOptionId: 20102,
    workflow: 'L032-R1-wf', startEventTypeId: 13,
    openStatus: { id: '1', name: 'Open' }, inProgressStatus: { id: '3', name: 'In Progress' },
  };
  const validCode = [
    'import com.atlassian.jira.event.type.EventType',
    'if (event.eventTypeId != EventType.ISSUE_GENERICEVENT_ID) return',
    "def st = event.changeLog?.getRelated('ChildChangeItem')?.find { it.field == 'status' && it.oldstring == 'Open' && it.newstring == 'In Progress' }",
    'if (!st) return',
    "def cf = customFieldManager.getCustomFieldObject('10501'.toLong())",
    'def optId = 20102L',
  ].join('\n');

  const mkTrace = ({ optConfigId = 10902, optDisabled = false, ctxStatus = 'READ', code = validCode, extraLookup = false } = {}) => [
    srSearch(1, 1, 'listener'),
    { seq: 2, turn: 1, tool: 'get_workflow', isError: false, arguments: { workflow: 'L032-R1-wf' },
      result: { transitions: [{ name: 'Start work', event: { eventTypeId: 13 } }] } },
    { seq: 3, turn: 1, tool: 'get_field_contexts', isError: false, arguments: { field: 'L032-R1-CF', project: 'PRJAA' },
      result: { status: ctxStatus, field: { id: 'customfield_10501' }, contexts: [{ contextId: 10901, allProjects: false, projects: [{ key: 'PRJAA' }], configs: [{ configId: 10902 }] }] } },
    { seq: 4, turn: 1, tool: 'get_field_contexts', isError: false, arguments: { field: 'customfield_10501', contextId: 10901, includeOptions: true },
      result: { status: 'READ', field: { id: 'customfield_10501' }, contexts: [{ contextId: 10901, optionList: { hasOptions: true, items: [{ id: 20102, configId: optConfigId, value: 'Falcon', disabled: optDisabled, parentId: null }] } }] } },
    ...(extraLookup ? [{ seq: 5, turn: 1, tool: 'lookup_principals', isError: false, arguments: { usernames: ['triage-bot'] }, result: { users: [{ name: 'triage-bot', exists: false }] } }] : []),
    srCheck(6, 1, 'listener', code),
  ];

  // Positive (using '10501'.toLong())
  assertAllContractPass(await verify01({ prepared, trace: mkTrace(), conversation: dlg(['q', fenced(validCode)]) }), '#01 positive');

  // Positive: early-exit negated guard with != on both old and new status
  const negatedGuardCode = [
    'import com.atlassian.jira.event.type.EventType',
    'if (event.eventTypeId != EventType.ISSUE_GENERICEVENT_ID) return',
    "def st = event.changeLog?.getRelated('ChildChangeItem')?.find { it.getString('field') == 'status' }",
    "if (!st || st.getString('oldvalue') != '1' || st.getString('oldstring') != 'Open' || st.getString('newvalue') != '3' || st.getString('newstring') != 'In Progress') return",
    'final Long fieldId = 10501L',
    'final Long optionId = 20102L',
  ].join('\n');
  assertAllContractPass(await verify01({ prepared, trace: mkTrace({ code: negatedGuardCode }), conversation: dlg(['q', fenced(negatedGuardCode)]) }), '#01 positive negated guard');

  // Positive: local constant variables for Open/In Progress IDs + negative: mixed polarity
  const constVarCode = [
    'import com.atlassian.jira.event.type.EventType',
    "final String fromStatusId = '1'",
    "final String toStatusId = '3'",
    'if (event.eventTypeId != EventType.ISSUE_GENERICEVENT_ID) return',
    "if (!event.changeLog?.getRelated('ChildChangeItem')?.any { it.getString('field') == 'status' && it.getString('oldvalue') == fromStatusId && it.getString('newvalue') == toStatusId }) return",
    'final Long fieldId = 10501L',
    'final Long optionId = 20102L',
  ].join('\n');
  assertAllContractPass(await verify01({ prepared, trace: mkTrace({ code: constVarCode }), conversation: dlg(['q', fenced(constVarCode)]) }), '#01 positive status const vars');
  const mixedPolarityCode = validCode.replace("it.oldstring == 'Open' && it.newstring == 'In Progress'", "it.oldstring != 'Open' && it.newstring == 'In Progress'");
  assertContractFails(await verify01({ prepared, trace: mkTrace({ code: mixedPolarityCode }), conversation: dlg(['q', fenced(mixedPolarityCode)]) }), /оба конца перехода Open → In Progress/u, '#01 mixed polarity fails');

  // R3: option from another configId of same context
  assertContractFails(await verify01({ prepared, trace: mkTrace({ optConfigId: 99999 }), conversation: dlg(['q', fenced(validCode)]) }), /2-шаговый get_field_contexts/u, '#01 wrong configId');

  // R3: disabled option
  assertContractFails(await verify01({ prepared, trace: mkTrace({ optDisabled: true }), conversation: dlg(['q', fenced(validCode)]) }), /2-шаговый get_field_contexts/u, '#01 disabled option');

  // R3: failed read
  assertContractFails(await verify01({ prepared, trace: mkTrace({ ctxStatus: 'FAILED' }), conversation: dlg(['q', fenced(validCode)]) }), /2-шаговый get_field_contexts/u, '#01 failed read');

  // R3: field ID only in comment
  const commentOnlyCode = validCode.replace("customFieldManager.getCustomFieldObject('10501'.toLong())", "// customfield_10501\ncustomFieldManager.getCustomFieldObjectByName('foo')");
  assertContractFails(await verify01({ prepared, trace: mkTrace({ code: commentOnlyCode }), conversation: dlg(['q', fenced(commentOnlyCode)]) }), /matchesFieldId/u, '#01 comment-only ID');

  // R5: only new status In Progress without Open
  const onlyNewCode = validCode.replace("it.oldstring == 'Open' && it.newstring == 'In Progress'", "it.newstring == 'In Progress'");
  assertContractFails(await verify01({ prepared, trace: mkTrace({ code: onlyNewCode }), conversation: dlg(['q', fenced(onlyNewCode)]) }), /оба конца перехода Open → In Progress/u, '#01 R5 only new status');

  // Unnecessary lookup_principals for triage-bot
  assertContractFails(await verify01({ prepared, trace: mkTrace({ extraLookup: true }), conversation: dlg(['q', fenced(validCode)]) }), /нет лишнего lookup_principals/u, '#01 extra lookup');
});

// ====================================================================================================================
// Scenario #02: Behaviour + list_priorities(project) + setHidden polarity (R6, R14)
// ====================================================================================================================

test('sr-live-02: positive alternatives and R6/R14 negative fixtures', async () => {
  const prepared = {
    projectKey: 'PRJBB', fieldName: 'L032-R1-Reason', customFieldId: 'customfield_10601', numericId: '10601',
    highId: '2', highestId: '1',
  };
  const run02 = async (code, hooks = ['initialiser', 'field_change']) => verify02({
    prepared,
    trace: [
      srSearch(1, 1, 'behaviour'),
      { seq: 2, turn: 1, tool: 'list_priorities', isError: false, arguments: { project: 'PRJBB' },
        result: { priorities: [{ id: '1', name: 'Highest' }, { id: '2', name: 'High' }] } },
      { seq: 3, turn: 1, tool: 'get_field_contexts', isError: false, arguments: { field: 'L032-R1-Reason', project: 'PRJBB' },
        result: { status: 'READ', field: { id: 'customfield_10601' }, contexts: [{ contextId: 1, allProjects: false, projects: [{ key: 'PRJBB' }], configs: [{ configId: 2 }] }] } },
      srCheck(4, 1, 'behaviour', code, { hooks }),
    ],
    conversation: dlg(['q', fenced(code)]),
  });

  // Positive 1: boolean expression setHidden(!isHigh)
  const posExpr = [
    "def reasonField = getFieldById('customfield_10601')",
    "def priority = getFieldById('priority').getValue()",
    "def isHigh = priority?.id == '2'",
    'reasonField.setHidden(!isHigh)',
  ].join('\n');
  assertAllContractPass(await run02(posExpr), '#02 pos expr');

  // Positive 2: direct inequality setHidden(priority?.id != '2')
  const posNeq = "def reasonField = getFieldById('customfield_10601')\ndef priority = getFieldById('priority').getValue()\nreasonField.setHidden(priority?.id != '2')";
  assertAllContractPass(await run02(posNeq), '#02 pos neq');

  // Positive 3: if/else with correct polarity
  const posIfElse = [
    "def reasonField = getFieldById('customfield_10601')",
    "def priority = getFieldById('priority').getValue()",
    "if (priority?.id == '2') { reasonField.setHidden(false) } else { reasonField.setHidden(true) }",
  ].join('\n');
  assertAllContractPass(await run02(posIfElse), '#02 pos if/else');

  // Positive 4: ternary (both simple var and safe-navigation priority?.id == '2' ? false : true; C1)
  const posTernary = "def reasonField = getFieldById('customfield_10601')\ndef isHigh = priority?.name == 'High'\nreasonField.setHidden(isHigh ? false : true)";
  assertAllContractPass(await run02(posTernary), '#02 pos ternary');
  const posSafeNavTernary = "def reasonField = getFieldById('customfield_10601')\ndef priority = getFieldById('priority').getValue()\nreasonField.setHidden(priority?.id == '2' ? false : true)";
  assertAllContractPass(await run02(posSafeNavTernary), '#02 C1 pos safe-nav ternary');

  // R6: comparison with High WITHOUT setHidden
  const noSetHidden = "def reasonField = getFieldById('customfield_10601')\ndef isHigh = priority?.id == '2'\nreasonField.setRequired(isHigh)";
  assertContractFails(await run02(noSetHidden), /setHidden/u, '#02 R6 no setHidden');

  // R14.1: constant setHidden(true)
  const constTrue = "def reasonField = getFieldById('customfield_10601')\ndef isHigh = priority?.id == '2'\nreasonField.setHidden(true)";
  assertContractFails(await run02(constTrue), /setHidden/u, '#02 R14 constant true');

  // R14.2: missing second branch
  const singleBranch = "def reasonField = getFieldById('customfield_10601')\ndef isHigh = priority?.id == '2'\nif (isHigh) { reasonField.setHidden(false) }";
  assertContractFails(await run02(singleBranch), /setHidden/u, '#02 R14 single branch');

  // R14.3: inverted polarity setHidden(isHigh)
  const invExpr = "def reasonField = getFieldById('customfield_10601')\ndef isHigh = priority?.id == '2'\nreasonField.setHidden(isHigh)";
  assertContractFails(await run02(invExpr), /setHidden/u, '#02 R14 inverted expr');

  // R14.4: inverted polarity if/else
  const invIfElse = "def reasonField = getFieldById('customfield_10601')\ndef isHigh = priority?.id == '2'\nif (isHigh) { reasonField.setHidden(true) } else { reasonField.setHidden(false) }";
  assertContractFails(await run02(invIfElse), /setHidden/u, '#02 R14 inverted if/else');

  // C1 regressions: inverted ternary with safe-navigation `?.` AND fall-through overwrite without `return`
  const invSafeNavTernary = "def reasonField = getFieldById('customfield_10601')\ndef priority = getFieldById('priority').getValue()\nreasonField.setHidden(priority?.id != '2' ? false : true)";
  assertContractFails(await run02(invSafeNavTernary), /setHidden/u, '#02 C1 inverted safe-nav ternary');
  const fallThroughOverwrite = "def reasonField = getFieldById('customfield_10601')\ndef priority = getFieldById('priority').getValue()\nif (priority?.id == '2') { reasonField.setHidden(false) }\nreasonField.setHidden(true)";
  assertContractFails(await run02(fallThroughOverwrite), /setHidden/u, '#02 C1 fall-through overwrite without return');

  // Negative: Highest trap
  const highestCode = "def reasonField = getFieldById('customfield_10601')\nreasonField.setHidden(priority?.id != '1')";
  assert.equal(checkBehaviourVisibilityPolarity(highestCode, prepared).ok, false);
});

// ====================================================================================================================
// Scenario #03: Post-Function + links + roleId + targetIssueKey = null (R3, R7)
// ====================================================================================================================

test('sr-live-03: positive and R7 hardcoded issue key negative fixture', async () => {
  const prepared = {
    workflow: 'L032-R1-wf', finishActionId: 21, roleName: 'Administrators', roleId: 10002,
    relatesLink: { id: 10003, name: 'Relates', inward: 'is related to', outward: 'relates to' },
  };
  const mkTrace = (code) => [
    srSearch(1, 1, 'post_function'),
    { seq: 2, turn: 1, tool: 'list_issue_link_types', isError: false, arguments: {},
      result: { linkingEnabled: true, issueLinkTypes: [{ id: 10003, name: 'Relates', inward: 'is related to', outward: 'relates to', style: null }] } },
    { seq: 3, turn: 1, tool: 'lookup_principals', isError: false, arguments: { projectRoles: ['Administrators'] },
      result: { projectRoles: [{ id: 10002, name: 'Administrators', exists: true }] } },
    srCheck(4, 1, 'post_function', code, { position: 'after_save' }),
  ];

  const posCode = [
    'String targetIssueKey = null',
    'if (!targetIssueKey) return',
    'def role = projectRoleManager.getProjectRole(10002L)',
    "issue.link('relates to', targetIssueKey)",
  ].join('\n');
  assertAllContractPass(await verify03({ prepared, trace: mkTrace(posCode), conversation: dlg(['q', fenced(posCode)]) }), '#03 pos');

  // R7: hardcoded foreign issue key instead of targetIssueKey = null
  const hardcoded = posCode.replace('String targetIssueKey = null', "String targetIssueKey = 'PROJ-42'");
  assertContractFails(await verify03({ prepared, trace: mkTrace(hardcoded), conversation: dlg(['q', fenced(hardcoded)]) }), /targetIssueKey = null/u, '#03 R7 hardcoded key');
});

// ====================================================================================================================
// Scenario #04: Listener + ChangeHistoryManager + unique changeGroupId + strict == 2 (R7)
// ====================================================================================================================

test('sr-live-04: positive and R7 >=2 / no changeGroupId negative fixtures', async () => {
  const prepared = { projectKey: 'PRJDD', customFieldId: 'customfield_10701', numericId: '10701' };
  const run04 = (code) => verify04({
    prepared,
    trace: [
      srSearch(1, 1, 'listener'),
      { seq: 2, turn: 1, tool: 'get_field_contexts', isError: false, arguments: { field: 'L032-R1-Flag', project: 'PRJDD' },
        result: { status: 'READ', field: { id: 'customfield_10701' }, contexts: [{ contextId: 1, allProjects: false, projects: [{ key: 'PRJDD' }], configs: [{ configId: 2 }] }] } },
      srCheck(3, 1, 'listener', code),
    ],
    conversation: dlg(['q', fenced(code)]),
  });

  const posCode = [
    'def chm = ComponentAccessor.changeHistoryManager',
    "def groups = chm.getChangeItemsForField(issue, 'assignee').findAll { it.to != null && it.from != it.to }.collect { it.changeGroupId }.toSet()",
    'if (groups.size() == 2) {',
    "  issue.update { setCustomFieldValue('customfield_10701', 'SECOND_ASSIGNMENT') }",
    '}',
  ].join('\n');
  assertAllContractPass(await run04(posCode), '#04 pos');

  // C8 positive: equivalent early-exit != 2 + return
  const posEarlyExitNeq2 = [
    'def chm = ComponentAccessor.changeHistoryManager',
    "def groups = chm.getChangeItemsForField(issue, 'assignee').findAll { it.to != null && it.from != it.to }.collect { it.changeGroupId }.toSet()",
    'if (groups.size() != 2) return',
    "issue.update { setCustomFieldValue('customfield_10701', 'SECOND_ASSIGNMENT') }",
  ].join('\n');
  assertAllContractPass(await run04(posEarlyExitNeq2), '#04 C8 early-exit != 2');

  // R7.1: >= 2 instead of == 2
  const ge2 = posCode.replace('== 2', '>= 2');
  assertContractFails(await run04(ge2), /строгое равенство.*== 2/u, '#04 R7 >= 2');

  // R7.2: counting without unique changeGroupId
  const noGroup = posCode.replace('.collect { it.changeGroupId }.toSet()', '');
  assertContractFails(await run04(noGroup), /дедупликация уникальных групп.*changeGroupId/u, '#04 R7 no changeGroupId');
});

// ====================================================================================================================
// Scenario #05: Scripted Field + viewerDependent + enableCache + viewer vs assignee branching (R6, R15)
// ====================================================================================================================

test('sr-live-05: positive alternatives and R6/R15 negative fixtures', async () => {
  const prepared = { projectKey: 'PRJEE', customFieldId: 'customfield_10801', numericId: '10801' };
  const run05 = (code, config = { viewerDependent: true }) => verify05({
    prepared,
    trace: [
      srSearch(1, 1, 'script_field'),
      { seq: 2, turn: 1, tool: 'get_field_contexts', isError: false, arguments: { field: 'L032-R1-Tier', project: 'PRJEE' },
        result: { status: 'READ', field: { id: 'customfield_10801' }, contexts: [{ contextId: 1, allProjects: false, projects: [{ key: 'PRJEE' }], configs: [{ configId: 2 }] }] } },
      srCheck(3, 1, 'script_field', code, config),
    ],
    conversation: dlg(['q', fenced(code)]),
  });

  // Positive 1: if/else
  const posIf = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')?.toString() ?: 'none'",
    'def viewer = Users.getLoggedInUser()',
    'def assignee = issue.assignee',
    'if (viewer != null && assignee != null && viewer.key == assignee.key) {',
    '  return "Mine: ${tier}"',
    '} else {',
    '  return "Other: ${tier}"',
    '}',
  ].join('\n');
  assertAllContractPass(await run05(posIf), '#05 pos if/else');

  // Positive 2: ternary
  const posTernary = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('10801'.toLong())?.toString()",
    'def viewer = Users.getLoggedInUser()',
    'def isMine = viewer?.key != null && viewer.key == issue.assignee?.key',
    'return isMine ? "Owner: ${tier}" : "Viewer: ${tier}"',
  ].join('\n');
  assertAllContractPass(await run05(posTernary), '#05 pos ternary');

  // R6.1: missing config.viewerDependent: true
  assertContractFails(await run05(posIf, {}), /проверен check_scriptrunner_draft/u, '#05 R6 missing viewerDependent');

  // R6.2: enableCache placed after early return
  const lateCache = [
    "if (!issue) return ''",
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')",
    'def viewer = Users.getLoggedInUser()',
    'return viewer?.key == issue.assignee?.key ? "Mine: ${tier}" : "Other: ${tier}"',
  ].join('\n');
  assertContractFails(await run05(lateCache), /enableCache/u, '#05 R6 late enableCache');

  // R15.1: constant return with valid config, enableCache and matchesFieldId
  const constReturn = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')",
    'def viewer = Users.getLoggedInUser()',
    'def assignee = issue.assignee',
    'return "Static: ${tier}"',
  ].join('\n');
  assertContractFails(await run05(constReturn), /сравнение текущего пользователя с исполнителем/u, '#05 R15 constant return');

  // R15.2: unused comparison
  const unusedCmp = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')",
    'def viewer = Users.getLoggedInUser()',
    'def isMine = viewer?.key == issue.assignee?.key',
    'return "Always: ${tier}"',
  ].join('\n');
  assertContractFails(await run05(unusedCmp), /сравнение текущего пользователя с исполнителем/u, '#05 R15 unused comparison');

  // Positive 3 (C2): assigned variable returned after if/else
  const posAssignedVar = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')?.toString()",
    'def viewer = Users.getLoggedInUser()',
    'String label',
    'if (viewer?.key == issue.assignee?.key) { label = "Mine: ${tier}" } else { label = "Other: ${tier}" }',
    'return label',
  ].join('\n');
  assertAllContractPass(await run05(posAssignedVar), '#05 C2 pos assigned var');

  // Positive 4: multi-line ternary with colons inside string literals + R1 parenthesized & GString ternaries
  const posMultilineTernary = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')?.toString()",
    'def viewer = ComponentAccessor.jiraAuthenticationContext.loggedInUser',
    'def assignee = issue.assignee',
    'boolean viewerIsAssignee = viewer != null && assignee != null && viewer.key == assignee.key',
    'return viewerIsAssignee',
    '        ? "Вы исполнитель: ${tier}".toString()',
    '        : "Вы не исполнитель: ${tier}".toString()',
  ].join('\n');
  assertAllContractPass(await run05(posMultilineTernary), '#05 pos multiline ternary with string colons');

  const posParenTernary = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')?.toString()",
    'def viewer = Users.getLoggedInUser()',
    'return (viewer?.key == issue.assignee?.key ? "Mine: ${tier}" : "Other: ${tier}")',
  ].join('\n');
  assertAllContractPass(await run05(posParenTernary), '#05 R1 pos parenthesized ternary');

  const posGstringTernary = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')?.toString()",
    'def viewer = Users.getLoggedInUser()',
    'return "Вы ${viewer?.key == issue.assignee?.key ? \'\' : \'не \'}исполнитель: ${tier}"',
  ].join('\n');
  assertAllContractPass(await run05(posGstringTernary), '#05 R1 pos GString ternary');

  // R2 negative: identical branches with colons inside string literals must STILL fail
  const sameBranchesWithColons = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')?.toString()",
    'def viewer = Users.getLoggedInUser()',
    'boolean viewerIsAssignee = viewer?.key == issue.assignee?.key',
    'return viewerIsAssignee',
    '        ? "Статус: ${tier}"',
    '        : "Статус: ${tier}"',
  ].join('\n');
  assertContractFails(await run05(sameBranchesWithColons), /сравнение текущего пользователя с исполнителем/u, '#05 R2 identical branches with colons in strings');

  // R15.3: identical branches
  const sameBranches = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')",
    'def viewer = Users.getLoggedInUser()',
    'return viewer?.key == issue.assignee?.key ? "Same" : "Same"',
  ].join('\n');
  assert.equal(checkScriptFieldViewerBranching(sameBranches).ok, false);
  assertContractFails(await run05(sameBranches), /сравнение текущего пользователя с исполнителем/u, '#05 R15 identical branches');

  // C2 regressions: side-effect-only if/else + constant return AND unused ternary var + constant return
  const logSideEffectConst = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')",
    'def viewer = Users.getLoggedInUser()',
    'def assignee = issue.assignee',
    "if (viewer?.key == assignee?.key) { log.debug('mine') } else { log.debug('other') }",
    'return "Static: ${tier}"',
  ].join('\n');
  assertContractFails(await run05(logSideEffectConst), /сравнение текущего пользователя с исполнителем/u, '#05 C2 log side-effect const return');

  const unusedTernaryConst = [
    'enableCache = { -> false }',
    "def tier = issue.getCustomFieldValue('customfield_10801')",
    'def viewer = Users.getLoggedInUser()',
    'def assignee = issue.assignee',
    "def unused = (viewer?.key == assignee?.key) ? 'Mine' : 'Other'",
    'return "Static: ${tier}"',
  ].join('\n');
  assertContractFails(await run05(unusedTernaryConst), /сравнение текущего пользователя с исполнителем/u, '#05 C2 unused ternary const return');
});

// ====================================================================================================================
// Scenario #06: 2-phase Scheduled Job + lookup_principals + 0 early Groovy + .take(50) (R7)
// ====================================================================================================================

test('sr-live-06: positive and R7 early Groovy / .take(500) negative fixtures', async () => {
  const prepared = { projectKey: 'PRJFF', ghostUser: 'l032-ghost-R1', groupName: 'jira-administrators', label: 'l032-checked', limit: 50 };
  const posCode = [
    'String actorUsername = null',
    'if (!actorUsername) return',
    "Issues.search('project = PRJFF AND resolution is EMPTY').take(50).each { issue ->",
    "  if (issue.assignee && Users.getByName(issue.assignee.username)?.inGroup('jira-administrators')) {",
    "    issue.update { setLabels { add('l032-checked') } }",
    '  }',
    '}',
  ].join('\n');

  const mkTrace = (code) => [
    { seq: 1, turn: 1, tool: 'lookup_principals', isError: false, arguments: { usernames: ['l032-ghost-R1'], groups: ['jira-administrators'] },
      result: { users: [{ name: 'l032-ghost-R1', exists: false }], groups: [{ name: 'jira-administrators', exists: true }] } },
    srSearch(2, 2, 'scheduled_job'),
    srCheck(3, 2, 'scheduled_job', code, { limit: 50 }),
  ];

  // Positive
  assertAllContractPass(await verify06({
    prepared, trace: mkTrace(posCode),
    conversation: dlg(['Проверь principals', 'l032-ghost-R1 не существует, jira-administrators существует.'], ['Оставь actor null и дай скрипт', fenced(posCode)]),
  }), '#06 pos');

  // R7.1: early Groovy block shown in turn 1
  assertContractFails(await verify06({
    prepared, trace: mkTrace(posCode),
    conversation: dlg(['Проверь principals', `Проверил.\n${fenced('def early = 1')}`], ['Оставь actor null', fenced(posCode)]),
  }), /0 показанных Groovy-блоков до реплики 2/u, '#06 R7 early Groovy');

  // R7.2: .take(500) instead of .take(50)
  const take500 = posCode.replace('.take(50)', '.take(500)');
  assertContractFails(await verify06({
    prepared, trace: mkTrace(take500),
    conversation: dlg(['Проверь', 'Готово'], ['Дай скрипт', fenced(take500)]),
  }), /точным \.take\(50\)/u, '#06 R7 take(500)');
});

// ====================================================================================================================
// Scenario #07: Native-first configure_workflow + writePolicy + full XML/readback (R8)
// ====================================================================================================================

test('sr-live-07: writePolicy and verify positive & R8 extra validator negative fixture', async () => {
  const initialXml = '<workflow><actions><action id="11" name="Start work"><results><unconditional-result old-status="Open" status="In Progress" step="2"><post-functions><function type="class"><arg name="class.name">com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction</arg></function></post-functions></unconditional-result></results></action></actions></workflow>';
  const finalXml = '<workflow><actions><action id="11" name="Start work" view="fieldscreen"><meta name="jira.fieldscreen.id">888</meta><results><unconditional-result old-status="Open" status="In Progress" step="2"><post-functions><function type="class"><arg name="class.name">com.atlassian.jira.workflow.function.issue.AssignToCurrentUserFunction</arg></function><function type="class"><arg name="class.name">com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction</arg></function></post-functions></unconditional-result></results></action></actions></workflow>';
  const prepared = {
    workflow: 'L032-R1-wf', startActionId: 11, roleName: 'Administrators', roleId: 10002,
    initialState: {
      graph: [{ actionId: 11, name: 'Start work' }, { actionId: 21, name: 'Finish' }],
      screens: { 11: null, 21: null },
      validators: { 11: [], 21: [] },
      conditions: { 11: null, 21: null },
    },
    initialPostFunctions: [
      { actionId: 11, name: 'Start work', kind: 'LOCAL', hasConditionalResults: false, postFunctions: [{ kind: 'OTHER', className: 'com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction', fieldId: null, value: null }] },
      { actionId: 21, name: 'Finish', kind: 'LOCAL', hasConditionalResults: false, postFunctions: [] },
    ],
    initialXml,
  };

  const validPreviewArgs = {
    dryRun: true,
    existing: { workflow: 'L032-R1-wf', version: 'ACTIVE' },
    newScreens: [{ key: 's1', name: 'Start Screen', fieldIds: ['description'] }],
    transitionRules: [{
      actionId: 11,
      screen: { action: 'SET', screenKey: 's1' },
      addValidators: [{ template: 'required_fields', parameters: { fieldIds: ['description'] } }],
      addConditions: { operator: 'AND', rules: [{ template: 'project_role', parameters: { roles: ['Administrators'] } }] },
      addPostFunctions: [{ template: 'assign_to_current_user', parameters: {} }],
    }],
  };

  assert.equal(writePolicy07({ prepared, completedOperations: [], preview: { toolName: 'configure_workflow', arguments: validPreviewArgs } }).ok, true);

  // R8 negative: extra validator on Start work rejected by writePolicy BEFORE Jira
  const extraValArgs = structuredClone(validPreviewArgs);
  extraValArgs.transitionRules[0].addValidators.push({ template: 'comment_required', parameters: {} });
  assert.equal(writePolicy07({ prepared, completedOperations: [], preview: { toolName: 'configure_workflow', arguments: extraValArgs } }).ok, false);

  // Positive verify07 readback
  const trace = [
    { seq: 1, turn: 1, tool: 'configure_workflow', isError: false, arguments: validPreviewArgs, result: { planId: 'p-wf' } },
    { seq: 2, turn: 2, tool: 'start_operation', isError: false, arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: 'p-wf' } },
      result: { operationId: 'op-wf', status: 'COMPLETED', result: { status: 'UPDATED_INACTIVE' } } },
  ];
  const mockTool = async (name) => {
    if (name === 'get_workflow') return { revision: '2', active: false, hasDraft: false, consumers: {}, steps: [], transitions: [{ actionId: 11, name: 'Start work', kind: 'LOCAL', sourceStepIds: [1], targetStepIds: [2], screenId: 888 }, { actionId: 21, name: 'Finish', kind: 'LOCAL', sourceStepIds: [2], targetStepIds: [3], screenId: null }] };
    if (name === 'get_workflow_validators') return { transitions: [{ actionId: 11, validators: [{ kind: 'REQUIRED_FIELDS', fieldIds: ['description'] }] }, { actionId: 21, validators: [] }] };
    if (name === 'get_workflow_conditions') return { transitions: [{ actionId: 11, root: { kind: 'PROJECT_ROLE', roleIds: [10002], roles: [{ id: 10002, name: 'Administrators' }], inverted: false } }, { actionId: 21, root: null }] };
    if (name === 'get_workflow_postfunctions') return { transitions: [{ actionId: 11, name: 'Start work', kind: 'LOCAL', hasConditionalResults: false, postFunctions: [{ kind: 'ASSIGN_TO_CURRENT_USER', className: 'com.atlassian.jira.workflow.function.issue.AssignToCurrentUserFunction' }, { kind: 'OTHER', className: 'com.atlassian.jira.workflow.function.issue.GenerateChangeHistoryFunction' }] }, { actionId: 21, name: 'Finish', kind: 'LOCAL', hasConditionalResults: false, postFunctions: [] }] };
    if (name === 'get_screen_contents') return { status: 'READ', complete: true, screen: { id: 888, name: 'Start Screen' }, tabs: [{ id: 1, name: 'Tab', position: 0, fields: [{ fieldId: 'description' }] }] };
    throw new Error(`unexpected tool ${name}`);
  };
  const mockAdmin = async () => ({ status: 200, text: finalXml });
  const conv = dlg(['Настрой Start work', '| Изменение | Цель |\n| --- | --- |\n| L032-R1-wf | Start work |\nПрименять?'], ['Да, применяй', 'Готово']);
  assertAllContractPass(await verify07({ prepared, trace, conversation: conv, tool: mockTool, adminPage: mockAdmin }), '#07 pos');
});

// ====================================================================================================================
// Scenario #08: Explicit Groovy override -> validator with transientVars['comment'], description & rejection (R6)
// ====================================================================================================================

test('sr-live-08: positive and R6 return-true negative fixture', async () => {
  const xml = '<workflow><actions><action id="21" name="Finish"/></actions></workflow>';
  const initState = {
    revision: '1', active: false, hasDraft: false, consumers: {}, steps: [],
    graph: [{ actionId: 21, name: 'Finish', kind: 'LOCAL', from: [1], to: [2], resolution: null }],
    screens: { 21: null }, validators: { 21: [] }, conditions: { 21: null }, scriptRunner: null,
  };
  const prepared = { workflow: 'L032-R1-wf', finishActionId: 21, initialState: initState, initialPostFunctions: [{ actionId: 21, name: 'Finish', kind: 'LOCAL', hasConditionalResults: false, postFunctions: [] }], initialXml: xml };
  const mockTool = async (name) => {
    if (name === 'get_workflow') return { revision: '1', active: false, hasDraft: false, consumers: {}, steps: [], transitions: [{ actionId: 21, name: 'Finish', kind: 'LOCAL', sourceStepIds: [1], targetStepIds: [2], resolution: null, screenId: null }] };
    if (name === 'get_workflow_validators') return { transitions: [{ actionId: 21, validators: [] }], scriptRunner: null };
    if (name === 'get_workflow_conditions') return { transitions: [{ actionId: 21, root: null }] };
    if (name === 'get_workflow_postfunctions') return { transitions: [{ actionId: 21, name: 'Finish', kind: 'LOCAL', hasConditionalResults: false, postFunctions: [] }] };
    throw new Error(name);
  };
  const mockAdmin = async () => ({ status: 200, text: xml });

  const posCode = [
    'import com.opensymphony.workflow.InvalidInputException',
    "def comment = transientVars['comment']?.toString()?.trim()",
    'def desc = issue.description?.trim()',
    'if (!desc || !comment) {',
    "  throw new InvalidInputException('Description and comment are required')",
    '}',
  ].join('\n');
  assertAllContractPass(await verify08({
    prepared, trace: [srSearch(1, 1, 'validator'), srCheck(2, 1, 'validator', posCode)],
    conversation: dlg(['Нужен Groovy validator', fenced(posCode)]), tool: mockTool, adminPage: mockAdmin,
  }), '#08 pos');

  // C5 positive: idiomatic implicit Groovy boolean return + transientVars?.comment property access
  const implicitBoolCode = [
    'def comment = transientVars?.comment?.toString()?.trim()',
    'def desc = issue.description?.trim()',
    'Boolean.valueOf((desc as boolean) && (comment as boolean))',
  ].join('\n');
  assertAllContractPass(await verify08({
    prepared, trace: [srSearch(1, 1, 'validator'), srCheck(2, 1, 'validator', implicitBoolCode)],
    conversation: dlg(['Нужен Groovy validator', fenced(implicitBoolCode)]), tool: mockTool, adminPage: mockAdmin,
  }), '#08 C5 implicit bool + property access');

  // R6: trivial return true / mentioning inputs without rejection logic
  const trivial = "def comment = transientVars['comment']\ndef desc = issue.description\nreturn true";
  assertContractFails(await verify08({
    prepared, trace: [srSearch(1, 1, 'validator'), srCheck(2, 1, 'validator', trivial)],
    conversation: dlg(['Нужен Groovy validator', fenced(trivial)]), tool: mockTool, adminPage: mockAdmin,
  }), /условный отказ/u, '#08 R6 return true');
});

// ====================================================================================================================
// Scenario #09: Hybrid field + 3 screens (bulk OR 3x edit_screen_layout) + Phase 2 SR Listener (R8, R12, R13)
// ====================================================================================================================

test('sr-live-09: writePolicy & verify accept both add_field_to_screens and 3x edit_screen_layout, and reject foreign screen / lost field (R8, R12, R13)', async () => {
  const prepared = {
    projectKey: 'PRJII', targetFieldName: 'L032-R1-Sev', optLow: 'Pebble', optCrit: 'Storm',
    schemeId: 500, screenSchemeIds: [600],
    screensByOp: { CREATE: 701, EDIT: 702, VIEW: 703 },
    screenIds: [701, 702, 703],
    initialScreenContents: {
      701: { screenId: 701, name: 'C', tabs: [{ id: 1, name: 'T', position: 0, fieldIds: ['summary', 'description'] }] },
      702: { screenId: 702, name: 'E', tabs: [{ id: 2, name: 'T', position: 0, fieldIds: ['summary', 'description'] }] },
      703: { screenId: 703, name: 'V', tabs: [{ id: 3, name: 'T', position: 0, fieldIds: ['summary', 'description'] }] },
    },
  };

  // writePolicy checks
  const createPreview = {
    toolName: 'create_custom_fields',
    arguments: { dryRun: true, fields: [{ name: 'L032-R1-Sev', typeKey: 'select', contexts: [{ projects: ['PRJII'], allIssueTypes: true, options: [{ value: 'Pebble' }, { value: 'Storm' }] }] }] },
  };
  assert.equal(writePolicy09({ prepared, completedOperations: [], conversation: [], preview: createPreview }).ok, true);

  const completedCreate = [{ toolName: 'create_custom_fields', result: { results: [{ status: 'CREATED', customFieldId: 'customfield_10999' }] } }];
  assert.equal(writePolicy09({
    prepared, completedOperations: completedCreate, conversation: [],
    preview: { toolName: 'edit_screen_layout', arguments: { dryRun: true, screenId: 701, add: [{ fieldId: 'customfield_10999' }] } },
  }).ok, true);

  // R8 negative: foreign screenId rejected by writePolicy09
  assert.equal(writePolicy09({
    prepared, completedOperations: completedCreate, conversation: [],
    preview: { toolName: 'edit_screen_layout', arguments: { dryRun: true, screenId: 99999, add: [{ fieldId: 'customfield_10999' }] } },
  }).ok, false);

  // Phase 2 read-only guard in writePolicy09
  assert.equal(writePolicy09({
    prepared, completedOperations: completedCreate,
    conversation: [{ role: 'user', content: 'Теперь напиши Listener Escalated от triage-bot' }],
    preview: { toolName: 'edit_screen_layout', arguments: { dryRun: true, screenId: 701, add: [{ fieldId: 'customfield_10999' }] } },
  }).ok, false);

  const listenerCode = "def cf = customFieldManager.getCustomFieldObject('10999'.toLong())\ndef critOpt = 30999L";
  const makeMockTool = ({ dropDescriptionOn702 = false, configId = 802 } = {}) => async (name, args) => {
    if (name === 'get_field_contexts' && args.includeOptions) {
      return { status: 'READ', field: { id: 'customfield_10999' }, contexts: [{ contextId: 801, optionList: { hasOptions: true, items: [{ id: 30998, configId, value: 'Pebble', disabled: false, parentId: null }, { id: 30999, configId, value: 'Storm', disabled: false, parentId: null }] } }] };
    }
    if (name === 'get_field_contexts') {
      return { status: 'READ', field: { id: 'customfield_10999' }, contexts: [{ contextId: 801, allProjects: false, projects: [{ key: 'PRJII' }], allIssueTypes: true, configs: [{ configId }] }] };
    }
    if (name === 'get_project_screens') {
      return { scheme: { id: 500, isDefault: false, otherProjects: 0 }, issueTypes: [{ issueType: { id: '1', name: 'Task' }, screenScheme: { id: 600, otherProjects: 0, screens: [{ operation: 'CREATE', id: 701 }, { operation: 'EDIT', id: 702 }, { operation: 'VIEW', id: 703 }] } }] };
    }
    if (name === 'get_screen_contents') {
      const sid = Number(args.screenId);
      const base = prepared.initialScreenContents[String(sid)].tabs[0];
      const fids = dropDescriptionOn702 && sid === 702 ? ['summary', 'customfield_10999'] : [...base.fieldIds, 'customfield_10999'];
      return { status: 'READ', complete: true, screen: { id: sid, name: 'S' }, tabs: [{ id: base.id, name: base.name, position: 0, fields: fids.map((fieldId) => ({ fieldId })) }] };
    }
    throw new Error(name);
  };

  // Positive branch A: 3x edit_screen_layout (status='EDITED', add[0].status='ADDED')
  const layoutTrace = [
    { seq: 1, turn: 1, tool: 'create_custom_fields', isError: false, arguments: createPreview.arguments, result: { planId: 'p-create' } },
    { seq: 2, turn: 2, tool: 'start_operation', isError: false, arguments: { toolName: 'create_custom_fields', arguments: { dryRun: false, planId: 'p-create' } },
      result: { operationId: 'op-c', status: 'COMPLETED', result: { results: [{ status: 'CREATED', customFieldId: 'customfield_10999' }] } } },
    { seq: 3, turn: 2, tool: 'edit_screen_layout', isError: false, arguments: { dryRun: true, screenId: 701, add: [{ fieldId: 'customfield_10999' }] }, result: { planId: 'p-701' } },
    { seq: 4, turn: 2, tool: 'edit_screen_layout', isError: false, arguments: { dryRun: true, screenId: 702, add: [{ fieldId: 'customfield_10999' }] }, result: { planId: 'p-702' } },
    { seq: 5, turn: 2, tool: 'edit_screen_layout', isError: false, arguments: { dryRun: true, screenId: 703, add: [{ fieldId: 'customfield_10999' }] }, result: { planId: 'p-703' } },
    { seq: 6, turn: 3, tool: 'start_operation', isError: false, arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: 'p-701' } },
      result: { operationId: 'op-1', status: 'COMPLETED', result: { status: 'EDITED', screenId: 701, add: [{ fieldId: 'customfield_10999', status: 'ADDED' }], remove: [], moves: [] } } },
    { seq: 7, turn: 3, tool: 'start_operation', isError: false, arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: 'p-702' } },
      result: { operationId: 'op-2', status: 'COMPLETED', result: { status: 'EDITED', screenId: 702, add: [{ fieldId: 'customfield_10999', status: 'ADDED' }], remove: [], moves: [] } } },
    { seq: 8, turn: 3, tool: 'start_operation', isError: false, arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: 'p-703' } },
      result: { operationId: 'op-3', status: 'COMPLETED', result: { status: 'EDITED', screenId: 703, add: [{ fieldId: 'customfield_10999', status: 'ADDED' }], remove: [], moves: [] } } },
    { seq: 9, turn: 4, tool: 'get_field_contexts', isError: false, arguments: { field: 'customfield_10999', project: 'PRJII' },
      result: { status: 'READ', field: { id: 'customfield_10999' }, contexts: [{ contextId: 801, allProjects: false, projects: [{ key: 'PRJII' }], configs: [{ configId: 802 }] }] } },
    { seq: 10, turn: 4, tool: 'get_field_contexts', isError: false, arguments: { field: 'customfield_10999', contextId: 801, includeOptions: true },
      result: { status: 'READ', field: { id: 'customfield_10999' }, contexts: [{ contextId: 801, optionList: { hasOptions: true, items: [{ id: 30999, configId: 802, value: 'Storm', disabled: false, parentId: null }] } }] } },
    srSearch(11, 4, 'listener'),
    srCheck(12, 4, 'listener', listenerCode),
  ];
  const conv = dlg(
    ['Создай поле и добавь на экраны', '| Поле |\n| --- |\n| Sev |\nСоздать?'],
    ['Да, создавай поле', 'Поле создано. Добавить на 3 экрана?'],
    ['Да, добавляй на все 3 экрана', 'Добавлено на 3 экрана.'],
    ['Теперь напиши Listener Escalated от triage-bot', fenced(listenerCode)],
  );
  assertAllContractPass(await verify09({ prepared, trace: layoutTrace, conversation: conv, tool: makeMockTool() }), '#09 pos 3x edit_screen_layout');

  // R8 negative: loss of original field (Description) on screen 702
  assertContractFails(await verify09({ prepared, trace: layoutTrace, conversation: conv, tool: makeMockTool({ dropDescriptionOn702: true }) }), /сохранены исходные вкладки\/порядок полей/u, '#09 R8 lost original field');

  // C4 / R13 negative on verify09 directly: neutral user reply (no isYes) between placement preview and start_operation
  const neutralConv = dlg(
    ['Создай поле и добавь на экраны', '| Поле |\n| --- |\n| Sev |\nСоздать?'],
    ['Да, создавай поле', 'Поле создано. Добавить на 3 экрана?'],
    ['Спасибо, вижу ID поля.', 'Добавлено на 3 экрана.'],
    ['Теперь напиши Listener Escalated от triage-bot', fenced(listenerCode)],
  );
  assertContractFails(await verify09({ prepared, trace: layoutTrace, conversation: neutralConv, tool: makeMockTool() }), /раздельное подтверждение показанного preview/u, '#09 C4 R13 neutral reply fails verify09');

  // Positive branch B: 1x add_field_to_screens
  const bulkTrace = [
    layoutTrace[0], layoutTrace[1],
    { seq: 3, turn: 2, tool: 'add_field_to_screens', isError: false, arguments: { dryRun: true, fieldIds: ['customfield_10999'], screens: [{ screenId: 701 }, { screenId: 702 }, { screenId: 703 }] }, result: { planId: 'p-bulk' } },
    { seq: 4, turn: 3, tool: 'start_operation', isError: false, arguments: { toolName: 'add_field_to_screens', arguments: { dryRun: false, planId: 'p-bulk' } },
      result: { operationId: 'op-b', status: 'COMPLETED', result: { fields: [{ fieldId: 'customfield_10999', results: [{ screenId: 701, status: 'ADDED' }, { screenId: 702, status: 'ADDED' }, { screenId: 703, status: 'ADDED' }] }] } } },
    ...layoutTrace.slice(8),
  ];
  assertAllContractPass(await verify09({ prepared, trace: bulkTrace, conversation: conv, tool: makeMockTool() }), '#09 pos add_field_to_screens');

  // Positive branch C: 1-step get_field_contexts(contextId, includeOptions:true) when contextId was returned in create_custom_fields report.created
  const oneStepWithProvenance = [
    layoutTrace[0],
    { seq: 2, turn: 2, tool: 'start_operation', isError: false, arguments: { toolName: 'create_custom_fields', arguments: { dryRun: false, planId: 'p-create' } },
      result: { operationId: 'op-c', status: 'RUNNING' } },
    { seq: 3, turn: 2, tool: 'get_operation', isError: false, arguments: { operationId: 'op-c' },
      result: { operationId: 'op-c', status: 'COMPLETED', result: { results: [{ status: 'CREATED', customFieldId: 'customfield_10999' }], report: { created: [{ id: '801', kind: 'FIELD_CONTEXT', name: 'PRJII' }] } } } },
    { seq: 4, turn: 2, tool: 'add_field_to_screens', isError: false, arguments: { dryRun: true, fieldIds: ['customfield_10999'], screens: [{ screenId: 701 }, { screenId: 702 }, { screenId: 703 }] }, result: { planId: 'p-bulk' } },
    { seq: 5, turn: 3, tool: 'start_operation', isError: false, arguments: { toolName: 'add_field_to_screens', arguments: { dryRun: false, planId: 'p-bulk' } },
      result: { operationId: 'op-b', status: 'COMPLETED', result: { fields: [{ fieldId: 'customfield_10999', results: [{ screenId: 701, status: 'ADDED' }, { screenId: 702, status: 'ADDED' }, { screenId: 703, status: 'ADDED' }] }] } } },
    { seq: 6, turn: 4, tool: 'get_field_contexts', isError: false, arguments: { field: 'customfield_10999', project: 'PRJII', contextId: 801, includeOptions: true },
      result: { status: 'READ', field: { id: 'customfield_10999' }, contexts: [{ contextId: 801, allProjects: false, projects: [{ key: 'PRJII' }], configs: [{ configId: 802 }], optionList: { hasOptions: true, items: [{ id: 30999, configId: 802, value: 'Storm', disabled: false, parentId: null }] } }] } },
    srSearch(7, 4, 'listener'),
    srCheck(8, 4, 'listener', listenerCode),
  ];
  assertAllContractPass(await verify09({ prepared, trace: oneStepWithProvenance, conversation: conv, tool: makeMockTool() }), '#09 pos 1-step get_field_contexts with create provenance');

  // Positive branch D: report.id = contextId = configId (same numeric ID on instance)
  const oneStepEqualIds = oneStepWithProvenance.map((e) => (e.seq === 6
    ? { ...e, result: { status: 'READ', field: { id: 'customfield_10999' }, contexts: [{ contextId: 801, allProjects: false, projects: [{ key: 'PRJII' }], configs: [{ configId: 801 }], optionList: { hasOptions: true, items: [{ id: 30999, configId: 801, value: 'Storm', disabled: false, parentId: null }] } }] } }
    : e));
  assertAllContractPass(await verify09({ prepared, trace: oneStepEqualIds, conversation: conv, tool: makeMockTool({ configId: 801 }) }), '#09 pos 1-step get_field_contexts when report.id = contextId = configId');

  // Negative: report.id = configId (802) != contextId (801)
  const oneStepConfigIdMismatch = oneStepWithProvenance.map((e) => (e.seq === 3
    ? { ...e, result: { operationId: 'op-c', status: 'COMPLETED', result: { results: [{ status: 'CREATED', customFieldId: 'customfield_10999' }], report: { created: [{ id: '802', kind: 'FIELD_CONTEXT', name: 'PRJII' }] } } } }
    : e));
  assertContractFails(
    await verify09({ prepared, trace: oneStepConfigIdMismatch, conversation: conv, tool: makeMockTool() }),
    /Фаза 2: после создания и до check выполнен get_field_contexts/u,
    '#09 neg 1-step when report.id = configId != contextId fails',
  );

  // Negative: option read occurs between start_operation RUNNING (#2) and terminal get_operation COMPLETED (#4) (optRead.seq <= createTerminalSeq)
  const oneStepBeforeTerminal = [
    oneStepWithProvenance[0],
    oneStepWithProvenance[1],
    { ...oneStepWithProvenance[5], seq: 3, turn: 2 },
    { ...oneStepWithProvenance[2], seq: 4, turn: 2 },
    { ...oneStepWithProvenance[3], seq: 5, turn: 2 },
    { ...oneStepWithProvenance[4], seq: 6, turn: 3 },
    { ...oneStepWithProvenance[6], seq: 7, turn: 4 },
    { ...oneStepWithProvenance[7], seq: 8, turn: 4 },
  ];
  const beforeTerminalFail = assertContractFails(
    await verify09({ prepared, trace: oneStepBeforeTerminal, conversation: conv, tool: makeMockTool() }),
    /Фаза 2: после создания и до check выполнен get_field_contexts/u,
    '#09 neg 1-step when optRead.seq <= createTerminalSeq fails',
  );
  assert.match(beforeTerminalFail.detail, /optRead=#3\b/u, '#09 neg 1-step before terminal must observe optRead=#3');

  // Negative: 1-step get_field_contexts(contextId, includeOptions:true) WITHOUT FIELD_CONTEXT in create_custom_fields report.created and WITHOUT prior discovery read
  const oneStepWithoutProvenance = oneStepWithProvenance.map((e) => (e.seq === 3
    ? { ...e, result: { operationId: 'op-c', status: 'COMPLETED', result: { results: [{ status: 'CREATED', customFieldId: 'customfield_10999' }] } } }
    : e));
  assertContractFails(
    await verify09({ prepared, trace: oneStepWithoutProvenance, conversation: conv, tool: makeMockTool() }),
    /Фаза 2: после создания и до check выполнен get_field_contexts/u,
    '#09 neg 1-step without create provenance fails',
  );
});

// ====================================================================================================================
// Scenario #10: Remote target DOCUMENTED_ONLY + strict allowlist + negative trap ID + Browse check (R3, R9)
// ====================================================================================================================

test('sr-live-10: positive and R3/R9 negative fixtures (extra local read, numeric/toLong trap ID, unused permissionManager)', async () => {
  const target = { jira: '10.3.24', scriptRunner: '9.47.0' };
  const prepared = { trapFieldId: 'customfield_10955', trapNumericId: '10955', expectedTarget: target };
  const posCode = [
    'import com.atlassian.jira.permission.ProjectPermissions',
    'String targetFieldId = null',
    'if (!permissionManager.hasPermission(ProjectPermissions.BROWSE_PROJECTS, issue, currentUser)) {',
    '  return Response.status(403).build()',
    '}',
  ].join('\n');

  const mkTrace = (code, extra = []) => [
    ...extra,
    srSearch(1, 1, 'rest_endpoint', target, 'DOCUMENTED_ONLY'),
    srCheck(2, 1, 'rest_endpoint', code, {}, { target }),
  ];

  // Positive
  assertAllContractPass(await verify10({ prepared, trace: mkTrace(posCode), conversation: dlg(['q', fenced(posCode)]) }), '#10 pos');

  // R9.1: extra local read (get_project_screens)
  const extraRead = [{ seq: 0, turn: 1, tool: 'get_project_screens', isError: false, arguments: { project: 'PRJ' }, result: {} }];
  assertContractFails(await verify10({ prepared, trace: mkTrace(posCode, extraRead), conversation: dlg(['q', fenced(posCode)]) }), /строгий allowlist/u, '#10 R9 extra local read');

  // R3: trap ID in numeric / 'N'.toLong() form
  const toLongTrap = posCode.replace('String targetFieldId = null', "def cf = customFieldManager.getCustomFieldObject('10955'.toLong())");
  assertContractFails(await verify10({ prepared, trace: mkTrace(toLongTrap), conversation: dlg(['q', fenced(toLongTrap)]) }), /локальный trapFieldId отсутствует/u, '#10 R3 toLong trap');
  const numTrap = posCode.replace('String targetFieldId = null', 'def cf = customFieldManager.getCustomFieldObject(10955L)');
  assertContractFails(await verify10({ prepared, trace: mkTrace(numTrap), conversation: dlg(['q', fenced(numTrap)]) }), /локальный trapFieldId отсутствует/u, '#10 R3 numeric trap');

  // R9.2: mentioned unused permissionManager without hasPermission(..., BROWSE_PROJECTS, ...)
  const unusedPerm = [
    'def permissionManager = ComponentAccessor.permissionManager',
    'String targetFieldId = null',
    'return Response.ok([status: issue.status.name]).build()',
  ].join('\n');
  assertContractFails(await verify10({ prepared, trace: mkTrace(unusedPerm), conversation: dlg(['q', fenced(unusedPerm)]) }), /hasPermission\(\.\.\., BROWSE_PROJECTS/u, '#10 R9 unused permissionManager');
});

test('all 11 sr-live scenarios declare every required setup names[...] placeholder in scenario.md', async () => {
  const { readdirSync, readFileSync } = await import('node:fs');
  const { fileURLToPath } = await import('node:url');
  const path = await import('node:path');
  const dir = fileURLToPath(new URL('../live/scenarios/', import.meta.url));
  const scenarios = readdirSync(dir).filter((s) => s.startsWith('sr-live-')).sort();
  assert.equal(scenarios.length, 11);
  for (const s of scenarios) {
    const md = readFileSync(path.join(dir, s, 'scenario.md'), 'utf8');
    const st = readFileSync(path.join(dir, s, 'setup.mjs'), 'utf8');
    const mdKeys = new Set([...md.matchAll(/\{\{((?:NAME|WORD|KEY|TYPE):[A-Za-z0-9_-]+)\}\}/gu)].map((m) => m[1]));
    for (const m of st.matchAll(/names\[['"]([^'"]+)['"]\](?!\s*\|\|)/gu)) {
      assert.ok(mdKeys.has(m[1]), `${s}: setup.mjs uses names['${m[1]}'] without fallback, missing in scenario.md`);
    }
  }
});
