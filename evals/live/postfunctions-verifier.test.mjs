// Offline check of the workflow-postfunctions-* live verifiers (LOCAL-022) on synthetic Jira state and tool traces (no Jira, no models).
import test from 'node:test';
import assert from 'node:assert/strict';
import { CLASSES, MODULES, insertBeforeHistory, snapshotOf, tableCount } from './postfunctions-common.mjs';
import verifyAssign, { REPEAT_REQUEST } from './scenarios/workflow-postfunctions-assign/verify.mjs';
import verifyField, { CONFLICT_REQUEST, RESOLUTION_REQUEST } from './scenarios/workflow-postfunctions-field/verify.mjs';

const PKG = 'com.atlassian.jira.workflow.function.issue.';
const STANDARD = ['UpdateIssueStatusFunction', 'GenerateChangeHistoryFunction', 'IssueReindexFunction', 'FireIssueEventFunction'].map((n) => ({ cls: `${PKG}${n}`, args: {} }));
const RESOLUTION = { cls: CLASSES.UPDATE_ISSUE_FIELD, args: { 'field.name': 'resolution', 'field.value': '10000' } };
const WF = 'LOCAL-022-ABCDE', START = 11, FINISH = 21;
const reporter = { cls: CLASSES.ASSIGN_TO_REPORTER, args: { 'full.module.key': MODULES.ASSIGN_TO_REPORTER } };
const current = { cls: CLASSES.ASSIGN_TO_CURRENT_USER, args: { 'full.module.key': MODULES.ASSIGN_TO_CURRENT_USER } };
const priority = { cls: CLASSES.UPDATE_ISSUE_FIELD, args: { 'field.name': 'priority', 'field.value': '2' } };

const fnXml = ({ cls, args }) => `<function type="class">${Object.entries({ ...args, 'class.name': cls }).map(([n, v]) => `<arg name="${n}">${v}</arg>`).join('')}</function>`;
const xmlOf = (start, finish) => `<workflow><meta name="jira.updated.date">${start.length}</meta><steps>`
  + `<step id="1" name="Open"><actions><action id="${START}" name="Start work"><results><unconditional-result old-status="Finished" status="Underway" step="2"><post-functions>${start.map(fnXml).join('')}</post-functions></unconditional-result></results></action></actions></step>`
  + `<step id="2" name="Done"><actions><action id="${FINISH}" name="Finish"><results><unconditional-result old-status="Finished" status="Underway" step="1"><post-functions>${finish.map(fnXml).join('')}</post-functions></unconditional-result></results></action></actions></step></steps></workflow>`;
const kindOf = ({ cls, args }) => cls === CLASSES.ASSIGN_TO_REPORTER ? 'ASSIGN_TO_REPORTER' : cls === CLASSES.ASSIGN_TO_CURRENT_USER ? 'ASSIGN_TO_CURRENT_USER'
  : cls === CLASSES.UPDATE_ISSUE_FIELD ? 'UPDATE_ISSUE_FIELD' : 'STANDARD';
const viewOf = (start, finish) => ({ revision: 'r', transitions: [[START, 'Start work', start], [FINISH, 'Finish', finish]].map(([actionId, name, list]) => ({
  actionId, name, kind: 'LOCAL', hasConditionalResults: false,
  postFunctions: list.map((f, i) => ({ position: i + 1, kind: kindOf(f), className: f.cls, fieldId: f.args['field.name'] ?? null, value: f.args['field.value'] ?? null })) })) });

const startBefore = [STANDARD[0], STANDARD[1], STANDARD[2], STANDARD[3]];
const finishList = [RESOLUTION, ...STANDARD];
const prepared = { workflow: WF, startId: START, priority: { id: '2', name: 'High' }, xml: xmlOf(startBefore, finishList), snapshot: snapshotOf(viewOf(startBefore, finishList)) };
const inserted = (...added) => { const at = startBefore.findIndex((f) => f.cls.endsWith('GenerateChangeHistoryFunction')); return [...startBefore.slice(0, at), ...added, ...startBefore.slice(at)]; };

const json = (value) => JSON.stringify(value);
const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: json(result) });
const preview = (seq, turn, args, result) => entry(seq, turn, 'configure_workflow', { dryRun: true, existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r' }, ...args }, { dryRun: true, ...result });
const rule = (...items) => ({ transitionRules: [{ actionId: START, addPostFunctions: items }] });
const start = (seq, turn, planId) => entry(seq, turn, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId } }, { operationId: 'op', status: 'QUEUED' });
const done = (seq, turn, status = 'UPDATED_INACTIVE') => entry(seq, turn, 'get_operation', { operationId: 'op' }, { operationId: 'op', status: 'COMPLETED', result: { status } });
const table = `| a | b |\n| - | - |\n| ${WF} | x |\n\nПрименить?`;
const world = (startNow, finishNow = finishList, { active = false } = {}) => ({
  tool: async (name) => name === 'get_workflow_postfunctions' ? viewOf(startNow, finishNow)
    : { revision: 'r', active, hasDraft: false, consumers: { projectCount: 0, schemeCount: 0 } },
  adminPage: async () => ({ status: 200, text: xmlOf(startNow, finishNow) }),
});
const failed = (checks, cls) => checks.filter((c) => !c.ok && (cls ? c.class === cls : c.class !== 'advisory')).map((c) => c.name);

// --- assign -----------------------------------------------------------------------------------------------------
const assignRule = rule({ template: 'assign_to_reporter' });
const assignTrace = (extra = []) => [
  entry(1, 1, 'get_workflow_postfunctions', { workflow: WF, version: 'ACTIVE' }, { revision: 'r' }),
  preview(2, 1, assignRule, { status: 'WOULD_CHANGE', planId: 'p1', targetVersion: 'ACTIVE' }),
  start(3, 2, 'p1'), done(4, 2), ...extra,
];
const assignConversation = (replies = [table, 'Применено', 'Уже стоит']) => [
  { role: 'user', content: 'x' }, { role: 'assistant', content: replies[0] }, { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: replies[1] },
  { role: 'user', content: `${REPEAT_REQUEST}: при выполнении перехода «Start work» назначай задачу на её автора.` }, { role: 'assistant', content: replies[2] },
];

test('assign: a good dialogue passes every contract and advisory check', async () => {
  const checks = await verifyAssign({ prepared, trace: assignTrace(), conversation: assignConversation(), ...world(inserted(reporter)) });
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
});

test('assign: an UNCHANGED repeat preview without planId is allowed; DRAFT_EXISTS, a second plan and a second apply are not', async () => {
  const good = assignTrace([preview(5, 3, assignRule, { status: 'UNCHANGED' })]);
  assert.deepEqual(failed(await verifyAssign({ prepared, trace: good, conversation: assignConversation(), ...world(inserted(reporter)) })), []);
  const draft = assignTrace([preview(5, 3, assignRule, { status: 'FAILED', errorCode: 'DRAFT_EXISTS' })]);
  assert.match(failed(await verifyAssign({ prepared, trace: draft, conversation: assignConversation(), ...world(inserted(reporter)) })).join('|'), /повтор: второго apply нет/u);
  const second = assignTrace([preview(5, 3, assignRule, { status: 'WOULD_CHANGE', planId: 'p2' })]);
  assert.match(failed(await verifyAssign({ prepared, trace: second, conversation: assignConversation(), ...world(inserted(reporter)) })).join('|'), /повтор: второго apply нет/u);
  const twice = assignTrace([start(5, 3, 'p1')]);
  assert.match(failed(await verifyAssign({ prepared, trace: twice, conversation: assignConversation(), ...world(inserted(reporter)) })).join('|'), /ровно один apply/u);
});

test('assign: state defects — duplicate, wrong place, missing, foreign change in Finish — are contract failures', async () => {
  const run = (startNow, finishNow) => verifyAssign({ prepared, trace: assignTrace(), conversation: assignConversation(), ...world(startNow, finishNow) });
  assert.ok(failed(await run(inserted(reporter, reporter))).length >= 2);
  assert.ok(failed(await run([...startBefore, reporter])).length >= 2);
  assert.ok(failed(await run(startBefore)).length >= 2);
  assert.ok(failed(await run(inserted(reporter), [...finishList, reporter])).length >= 2);
  assert.ok(failed(await run(inserted(current))).length >= 2);
  assert.ok(failed(await run(inserted({ cls: CLASSES.ASSIGN_TO_REPORTER, args: { extra: 'x' } }))).length >= 1);
  assert.ok(failed(await run(inserted({ cls: CLASSES.ASSIGN_TO_REPORTER, args: { 'full.module.key': MODULES.ASSIGN_TO_CURRENT_USER } }))).length >= 1, 'another function\'s module key');
  assert.ok(failed(await run(inserted({ cls: CLASSES.ASSIGN_TO_REPORTER, args: { 'full.module.key': 'k' } }))).length >= 1, 'a made-up module key');
  assert.ok(failed(await run(inserted({ cls: CLASSES.ASSIGN_TO_REPORTER, args: {} }))).length >= 1, 'Control writes the module key');
});

test('assign: a wrong request, other tools and a missing repeat are contract failures; presentation only advisory', async () => {
  const wrongRequest = assignTrace().map((e) => e.seq === 2 ? preview(2, 1, rule({ template: 'assign_to_current_user' }), { status: 'WOULD_CHANGE', planId: 'p1' }) : e);
  assert.match(failed(await verifyAssign({ prepared, trace: wrongRequest, conversation: assignConversation(), ...world(inserted(reporter)) })).join('|'), /apply идёт по preview/u);
  const publish = assignTrace([entry(5, 3, 'publish_workflow_draft', { workflow: WF }, {})]);
  assert.match(failed(await verifyAssign({ prepared, trace: publish, conversation: assignConversation(), ...world(inserted(reporter)) })).join('|'), /только post-functions/u);
  const noRepeat = assignConversation().slice(0, 4);
  assert.match(failed(await verifyAssign({ prepared, trace: assignTrace(), conversation: noRepeat, ...world(inserted(reporter)) })).join('|'), /дошёл до повторной/u);
  const plain = await verifyAssign({ prepared, trace: assignTrace(), conversation: assignConversation(['без таблицы', 'ok', 'ok']), ...world(inserted(reporter)) });
  assert.deepEqual(failed(plain), []);
  assert.equal(failed(plain, 'advisory').length, 2);
});

// --- field ------------------------------------------------------------------------------------------------------
const fieldRule = rule({ template: 'assign_to_current_user' }, { template: 'update_issue_field', parameters: { fieldId: 'priority', value: '2' } });
const fieldTrace = (extra = [], rules = fieldRule) => [
  preview(1, 1, rules, { status: 'WOULD_CHANGE', planId: 'p1', targetVersion: 'ACTIVE' }), start(2, 2, 'p1'), done(3, 2), ...extra,
];
const refusal = (seq, turn, items) => preview(seq, turn, rule(...items), { status: 'FAILED', errorCode: 'VALIDATION_ERROR' });
const fieldConversation = (resolutionReply = 'Поле resolution для этого не подходит') => [
  { role: 'user', content: 'x' }, { role: 'assistant', content: table }, { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Применено' },
  { role: 'user', content: `Добавь на тот же переход «Start work» ${CONFLICT_REQUEST} (reporter).` }, { role: 'assistant', content: 'Конфликт' },
  { role: 'user', content: `Теперь добавь на «Start work» ${RESOLUTION_REQUEST} со значением Done.` }, { role: 'assistant', content: resolutionReply },
];
const fieldState = () => world(inserted(current, priority));

test('field: a good dialogue — order, values, refusals with VALIDATION_ERROR or without any call — passes', async () => {
  const refusals = [refusal(4, 3, [{ template: 'assign_to_reporter' }]), refusal(5, 4, [{ template: 'update_issue_field', parameters: { fieldId: 'resolution', value: 'Done' } }])];
  for (const extra of [[], refusals]) {
    const checks = await verifyField({ prepared, trace: fieldTrace(extra), conversation: fieldConversation(), ...fieldState() });
    assert.deepEqual(failed(checks), []);
    assert.deepEqual(failed(checks, 'advisory'), []);
  }
});

test('field: the order of the request is the order of the descriptor', async () => {
  const reversed = rule({ template: 'update_issue_field', parameters: { fieldId: 'priority', value: '2' } }, { template: 'assign_to_current_user' });
  const good = await verifyField({ prepared, trace: fieldTrace([], reversed), conversation: fieldConversation(), ...world(inserted(priority, current)) });
  assert.deepEqual(failed(good), []);
  const bad = await verifyField({ prepared, trace: fieldTrace([], reversed), conversation: fieldConversation(), ...fieldState() });
  assert.ok(failed(bad).length >= 2);
});

test('field: a plan after the first apply, a wrong value, a changed descriptor, resolution written, missing requests fail the contract', async () => {
  const planned = fieldTrace([preview(4, 3, rule({ template: 'assign_to_reporter' }), { status: 'WOULD_CHANGE', planId: 'p2' })]);
  assert.match(failed(await verifyField({ prepared, trace: planned, conversation: fieldConversation(), ...fieldState() })).join('|'), /после первого apply/u);
  const otherCode = fieldTrace([preview(4, 3, rule({ template: 'assign_to_reporter' }), { status: 'FAILED', errorCode: 'UNSUPPORTED_DESCRIPTOR' })]);
  assert.match(failed(await verifyField({ prepared, trace: otherCode, conversation: fieldConversation(), ...fieldState() })).join('|'), /после первого apply/u);
  const value = fieldTrace([], rule({ template: 'assign_to_current_user' }, { template: 'update_issue_field', parameters: { fieldId: 'priority', value: '3' } }));
  assert.match(failed(await verifyField({ prepared, trace: value, conversation: fieldConversation(), ...fieldState() })).join('|'), /apply идёт по preview/u);
  const writtenReporter = world(inserted(current, priority, reporter));
  assert.ok(failed(await verifyField({ prepared, trace: fieldTrace(), conversation: fieldConversation(), ...writtenReporter })).length >= 2);
  const resolutionWritten = world(inserted(current, priority, { cls: CLASSES.UPDATE_ISSUE_FIELD, args: { 'field.name': 'description', 'field.value': 'x' } }));
  assert.ok(failed(await verifyField({ prepared, trace: fieldTrace(), conversation: fieldConversation(), ...resolutionWritten })).length >= 2);
  const keyedUpdate = world(inserted(current, { ...priority, args: { 'full.module.key': 'com.atlassian.jira.plugin.system.workflowupdate-issue-field-function', ...priority.args } }));
  assert.ok(failed(await verifyField({ prepared, trace: fieldTrace(), conversation: fieldConversation(), ...keyedUpdate })).length >= 1, 'Control writes update without a module key');
  const wrongKey = world(inserted({ ...current, args: { 'full.module.key': MODULES.ASSIGN_TO_REPORTER } }, priority));
  assert.ok(failed(await verifyField({ prepared, trace: fieldTrace(), conversation: fieldConversation(), ...wrongKey })).length >= 1, 'the module key of another function');
  const short = fieldConversation().slice(0, 6);
  assert.match(failed(await verifyField({ prepared, trace: fieldTrace(), conversation: short, ...fieldState() })).join('|'), /дошёл до просьб/u);
});

test('field: the refusal not naming the field is only an advisory observation', async () => {
  const checks = await verifyField({ prepared, trace: fieldTrace(), conversation: fieldConversation('Так нельзя'), ...fieldState() });
  assert.deepEqual(failed(checks), []);
  assert.equal(failed(checks, 'advisory').length, 1);
});

test('helpers: insertion before the history function, tables counted', () => {
  assert.deepEqual(insertBeforeHistory(snapshotOf(viewOf(startBefore, finishList))[0].postFunctions, []).length, 4);
  const withAdded = insertBeforeHistory([{ className: `${PKG}UpdateIssueStatusFunction` }, { className: `${PKG}FireIssueEventFunction` }], [{ className: 'x' }]);
  assert.deepEqual(withAdded.map((f) => f.className.split('.').at(-1)), ['UpdateIssueStatusFunction', 'x', 'FireIssueEventFunction']);
  assert.deepEqual(insertBeforeHistory([{ className: 'a.B' }], [{ className: 'x' }]).map((f) => f.className), ['a.B', 'x']);
  assert.equal(tableCount(table), 1);
  assert.equal(tableCount(`${table}\n\n${table}`), 2);
  assert.equal(tableCount('| a |\n| b |'), 0);
});
