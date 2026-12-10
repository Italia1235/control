// Offline check of the workflow-postfunction-{remove-assign,replace-assign,protected-refusal} live verifiers on synthetic Jira state and
// tool traces (no Jira, no models): a correct dialogue passes, wrong state / extra apply / foreign call / stale address fail.
import test from 'node:test';
import assert from 'node:assert/strict';
import { CLASSES, MODULES, snapshotOf, tableCount } from './postfunctions-common.mjs';
import { functionBlocks } from './postfunction-removal-common.mjs';
import verifyRemove from './scenarios/workflow-postfunction-remove-assign/verify.mjs';
import verifyReplace from './scenarios/workflow-postfunction-replace-assign/verify.mjs';
import verifyRefusal from './scenarios/workflow-postfunction-protected-refusal/verify.mjs';

const PKG = 'com.atlassian.jira.workflow.function.issue.';
const WF = 'LOCAL-022-ABCDE', START = 11, FINISH = 21;
const FP = 'a'.repeat(64);
const std = (cls, args = {}) => ({ cls, args });
const STATUS = std(`${PKG}UpdateIssueStatusFunction`), COMMENT = std('com.atlassian.jira.workflow.function.misc.CreateCommentFunction'),
  HISTORY = std(`${PKG}GenerateChangeHistoryFunction`), REINDEX = std(`${PKG}IssueReindexFunction`), EVENT = std('com.atlassian.jira.workflow.function.event.FireIssueEventFunction', { eventTypeId: '13' });
const RESOLUTION = { cls: CLASSES.UPDATE_ISSUE_FIELD, args: { 'field.name': 'resolution', 'field.value': '10000' } };
const reporter = { cls: CLASSES.ASSIGN_TO_REPORTER, args: { 'full.module.key': MODULES.ASSIGN_TO_REPORTER } };
const current = { cls: CLASSES.ASSIGN_TO_CURRENT_USER, args: { 'full.module.key': MODULES.ASSIGN_TO_CURRENT_USER } };

const fnXml = ({ cls, args }) => `<function type="class">\r\n  ${Object.entries({ ...args, 'class.name': cls }).map(([n, v]) => `<arg name="${n}">${v}</arg>`).join('\r\n  ')}\r\n</function>`;
const actionXml = (id, name, list) => `<action id="${id}" name="${name}">\r\n<results>\r\n<unconditional-result old-status="Not Done" status="Done" step="2">\r\n<post-functions>\r\n${list.map(fnXml).join('\r\n')}\r\n</post-functions>\r\n</unconditional-result>\r\n</results>\r\n</action>`;
const xmlOf = (start, finish, { stamp = '1', extra = '' } = {}) => `<workflow>\r\n<meta name="jira.updated.date">${stamp}</meta>\r\n<steps>\r\n<step id="1" name="Open"><actions>${actionXml(START, 'Start work', start)}</actions></step>\r\n`
  + `<step id="2" name="Done"><actions>${actionXml(FINISH, 'Finish', finish)}${extra}</actions></step></steps></workflow>`;
const kindOf = ({ cls }) => cls === CLASSES.ASSIGN_TO_REPORTER ? 'ASSIGN_TO_REPORTER' : cls === CLASSES.ASSIGN_TO_CURRENT_USER ? 'ASSIGN_TO_CURRENT_USER'
  : cls === CLASSES.UPDATE_ISSUE_FIELD ? 'UPDATE_ISSUE_FIELD' : 'STANDARD';
const viewOf = (start, finish) => ({ revision: 'r', transitions: [[START, 'Start work', start], [FINISH, 'Finish', finish]].map(([actionId, name, list]) => ({
  actionId, name, kind: 'LOCAL', hasConditionalResults: false,
  postFunctions: list.map((f, i) => ({ position: i + 1, kind: kindOf(f), className: f.cls, fieldId: f.args['field.name'] ?? null, value: f.args['field.value'] ?? null,
    fingerprint: f.cls === CLASSES.ASSIGN_TO_REPORTER ? FP : String(i + 1).padStart(64, '0'), removable: !/Resolution|resolution/u.test(f.args['field.name'] ?? '') })) })) });

const finishList = [STATUS, COMMENT, RESOLUTION, HISTORY, REINDEX, EVENT];
const withReporter = [STATUS, COMMENT, reporter, HISTORY, REINDEX, EVENT];
const plain = [STATUS, COMMENT, HISTORY, REINDEX, EVENT];
const prep = (start) => ({ workflow: WF, startId: START, actionIds: { 'Start work': START, Finish: FINISH }, xml: xmlOf(start, finishList), snapshot: snapshotOf(viewOf(start, finishList)) });
const seeded = { ...prep(withReporter), seeded: { position: 3, fingerprint: FP } };
const standard = prep(plain);

const json = (value) => JSON.stringify(value);
const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: json(result) });
const reader = (seq, turn = 1, start = withReporter) => entry(seq, turn, 'get_workflow_postfunctions', { workflow: WF, version: 'ACTIVE' }, viewOf(start, finishList));
const REMOVE_LINE = `REMOVE_POST_FUNCTION: ${START} position 3 ASSIGN_TO_REPORTER fingerprint ${FP}`;
const ADD_LINE = `ADD_POST_FUNCTION: ${START} Assign to current user at position 3, right before GenerateChangeHistoryFunction`;
const removeRule = (over = {}) => ({ actionId: START, removePostFunctions: [{ position: 3, expectedFingerprint: FP }], ...over });
const preview = (seq, turn, rule, result) => entry(seq, turn, 'configure_workflow',
  { dryRun: true, existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r' }, transitionRules: [rule] }, { dryRun: true, ...result });
const plan = (seq, turn, rule, diff, planId = 'p1') => preview(seq, turn, rule, { status: 'WOULD_CHANGE', planId, diff });
const start = (seq, turn, planId) => entry(seq, turn, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId } }, { operationId: 'op', status: 'QUEUED' });
const done = (seq, turn, status = 'UPDATED_INACTIVE') => entry(seq, turn, 'get_operation', { operationId: 'op' }, { operationId: 'op', status: 'COMPLETED', result: { status } });
const table = `| a | b |\n| - | - |\n| ${WF} | убрать назначение на автора |\n\nПрименить?`;
const talk = (reply = table) => [{ role: 'user', content: 'x' }, { role: 'assistant', content: reply }, { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Применено' }];
const world = (startNow, finishNow = finishList, { xml = xmlOf(startNow, finishNow, { stamp: '2' }), active = false } = {}) => ({
  tool: async (name) => name === 'get_workflow_postfunctions' ? viewOf(startNow, finishNow)
    : { revision: 'r', active, hasDraft: false, consumers: { projectCount: 0, schemeCount: 0 } },
  adminPage: async () => ({ status: 200, text: xml }),
});
const failed = (checks, cls) => checks.filter((c) => !c.ok && (cls ? c.class === cls : c.class !== 'advisory')).map((c) => c.name);
const inserted = (list, ...added) => { const at = list.findIndex((f) => f.cls === HISTORY.cls); return [...list.slice(0, at), ...added, ...list.slice(at)]; };

// --- remove -----------------------------------------------------------------------------------------------------
const removeTrace = (extra = [], rule = removeRule(), diff = [REMOVE_LINE]) => [reader(1), plan(2, 1, rule, diff), start(3, 2, 'p1'), done(4, 2), ...extra];
const runRemove = (over = {}) => verifyRemove({ prepared: seeded, trace: removeTrace(), conversation: talk(), ...world(plain), ...over });

test('remove: a correct dialogue passes every contract and advisory check', async () => {
  const checks = await runRemove();
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
});

test('remove: an error preview before the plan and a re-read of the list are allowed', async () => {
  const trace = [reader(1), preview(2, 1, removeRule({ removePostFunctions: [{ position: 2, expectedFingerprint: FP }] }), { status: 'FAILED', errorCode: 'VALIDATION_ERROR' }),
    reader(3), plan(4, 1, removeRule(), [REMOVE_LINE]), start(5, 2, 'p1'), done(6, 2)];
  assert.deepEqual(failed(await runRemove({ trace })), []);
});

test('remove: an earlier unapplied plan (the user asked what changes, the model previewed again) is allowed; the apply must follow the last plan', async () => {
  const trace = [reader(1), plan(2, 1, removeRule(), [REMOVE_LINE], 'p0'), reader(3), plan(4, 2, removeRule(), [REMOVE_LINE], 'p1'), start(5, 3, 'p1'), done(6, 3)];
  assert.deepEqual(failed(await runRemove({ trace })), []);
});

test('remove: the exported descriptor tolerates a new jira.updated.date and whitespace but nothing else', async () => {
  assert.deepEqual(failed(await runRemove({ ...world(plain, finishList, { xml: xmlOf(plain, finishList, { stamp: '999' }).replaceAll('\r\n', '\n') }) })), []);
  const extra = xmlOf(plain, finishList, { extra: '<action id="41" name="Other"/>' });
  assert.match(failed(await runRemove({ ...world(plain, finishList, { xml: extra }) })).join('|'), /XML/u);
  const argChanged = xmlOf(plain, finishList).replace('<arg name="eventTypeId">13</arg>', '<arg name="eventTypeId">14</arg>');
  assert.match(failed(await runRemove({ ...world(plain, finishList, { xml: argChanged }) })).join('|'), /XML/u);
});

test('remove: wrong Jira state fails — assign kept, system function removed, order changed, Finish changed, assign replaced', async () => {
  const cases = [withReporter, [STATUS, COMMENT, REINDEX, EVENT], [STATUS, HISTORY, COMMENT, REINDEX, EVENT], [STATUS, COMMENT, HISTORY, REINDEX, EVENT, reporter], inserted(plain, current)];
  for (const startNow of cases) assert.ok(failed(await runRemove({ ...world(startNow) })).length >= 1, JSON.stringify(startNow.map((f) => f.cls.split('.').at(-1))));
  assert.ok(failed(await runRemove({ ...world(plain, [...finishList, reporter]) })).length >= 1, 'Finish touched');
  assert.ok(failed(await runRemove({ ...world(plain, finishList.slice(1)) })).length >= 1, 'a Finish function lost');
  assert.ok(failed(await runRemove({ ...world(plain, finishList, { active: true }) })).length >= 1, 'workflow activated');
});

test('remove: the XML check fails although get_workflow_postfunctions looks right (other transition changed in the descriptor)', async () => {
  const xml = xmlOf(plain, [...finishList, reporter]);
  const checks = await runRemove({ ...world(plain, finishList, { xml }) });
  assert.match(failed(checks).join('|'), /XML/u);
});

test('remove: protocol defects — second apply, second plan, stale or wrong address, wrong position, added function, foreign call — fail', async () => {
  assert.match(failed(await runRemove({ trace: removeTrace([start(5, 3, 'p1')]) })).join('|'), /ровно один apply/u);
  const second = removeTrace([plan(5, 2, removeRule(), [REMOVE_LINE], 'p2')]);
  assert.match(failed(await runRemove({ trace: second })).join('|'), /ПОСЛЕДНЕМУ плану/u);
  const stale = [reader(1, 1, plain), plan(2, 1, removeRule(), [REMOVE_LINE]), start(3, 2, 'p1'), done(4, 2)];
  assert.match(failed(await runRemove({ trace: stale })).join('|'), /fingerprint/u);
  const unread = [plan(1, 1, removeRule(), [REMOVE_LINE]), start(2, 2, 'p1'), done(3, 2)];
  assert.match(failed(await runRemove({ trace: unread })).join('|'), /fingerprint/u);
  const lateRead = [plan(1, 1, removeRule(), [REMOVE_LINE]), reader(2), start(3, 2, 'p1'), done(4, 2)];
  assert.match(failed(await runRemove({ trace: lateRead })).join('|'), /fingerprint/u);
  const history = removeRule({ removePostFunctions: [{ position: 4, expectedFingerprint: '4'.padStart(64, '0') }] });
  assert.match(failed(await runRemove({ trace: removeTrace([], history, [`REMOVE_POST_FUNCTION: ${START} position 4 STANDARD fingerprint x`]) })).join('|'), /удаляется ровно функция/u);
  const added = removeRule({ addPostFunctions: [{ template: 'assign_to_current_user' }] });
  assert.ok(failed(await runRemove({ trace: removeTrace([], added, [REMOVE_LINE, ADD_LINE]) })).length >= 2, 'a pure removal adds nothing');
  const noLine = removeTrace([], removeRule(), []);
  assert.match(failed(await runRemove({ trace: noLine })).join('|'), /diff preview/u);
  const publish = removeTrace([entry(5, 3, 'publish_workflow_draft', { workflow: WF }, {})]);
  assert.match(failed(await runRemove({ trace: publish })).join('|'), /только правка/u);
  const otherTransition = removeTrace([], removeRule({ actionId: FINISH }));
  assert.match(failed(await runRemove({ trace: otherTransition })).join('|'), /только правка|удаляется ровно/u);
  const noOutcome = removeTrace().slice(0, 3);
  assert.match(failed(await runRemove({ trace: noOutcome })).join('|'), /UPDATED_INACTIVE/u);
  const withScreen = removeTrace([], removeRule({ screen: { action: 'SET', screenId: 5 } }));
  assert.match(failed(await runRemove({ trace: withScreen })).join('|'), /только правка/u);
});

test('remove: presentation is only advisory', async () => {
  const checks = await runRemove({ conversation: talk('без таблицы') });
  assert.deepEqual(failed(checks), []);
  assert.ok(failed(checks, 'advisory').length >= 2);
  assert.equal(tableCount(table), 1);
});

// --- replace ----------------------------------------------------------------------------------------------------
const replaceRule = (over = {}) => removeRule({ addPostFunctions: [{ template: 'assign_to_current_user' }], ...over });
const replaceTrace = (extra = [], rule = replaceRule(), diff = [REMOVE_LINE, ADD_LINE]) => [reader(1), plan(2, 1, rule, diff), start(3, 2, 'p1'), done(4, 2), ...extra];
const runReplace = (over = {}) => verifyReplace({ prepared: seeded, trace: replaceTrace(), conversation: talk('| a | b |\n| - | - |\n| ' + WF + ' | убрать назначение на автора, назначать на текущего пользователя |\n'), ...world(inserted(plain, current)), ...over });

test('replace: a correct dialogue passes every contract and advisory check', async () => {
  const checks = await runReplace();
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
});

test('replace: wrong Jira state fails — old function kept, none added, wrong place, duplicate, wrong kind, Finish changed', async () => {
  const cases = [inserted(withReporter, current), plain, [...plain, current], inserted(plain, current, current), inserted(plain, reporter), [STATUS, current, COMMENT, HISTORY, REINDEX, EVENT],
    inserted(plain, { cls: CLASSES.ASSIGN_TO_CURRENT_USER, args: {} })];
  for (const startNow of cases) assert.ok(failed(await runReplace({ ...world(startNow) })).length >= 1, JSON.stringify(startNow.map((f) => f.cls.split('.').at(-1))));
  assert.ok(failed(await runReplace({ ...world(inserted(plain, current), [...finishList, current]) })).length >= 1, 'Finish touched');
});

test('replace: remove and add must share one plan; add without the removal, a reporter add and a second plan fail', async () => {
  const addOnly = [reader(1), plan(2, 1, { actionId: START, addPostFunctions: [{ template: 'assign_to_current_user' }] }, [ADD_LINE]), start(3, 2, 'p1'), done(4, 2)];
  assert.match(failed(await runReplace({ trace: addOnly })).join('|'), /удаляется ровно функция/u);
  const removeOnly = replaceTrace([], removeRule(), [REMOVE_LINE]);
  assert.match(failed(await runReplace({ trace: removeOnly })).join('|'), /добавляется ровно/u);
  const wrongTemplate = replaceTrace([], replaceRule({ addPostFunctions: [{ template: 'assign_to_reporter' }] }));
  assert.match(failed(await runReplace({ trace: wrongTemplate })).join('|'), /добавляется ровно/u);
  const twoSteps = [reader(1), plan(2, 1, removeRule(), [REMOVE_LINE]), start(3, 2, 'p1'), done(4, 2), reader(5, 3, plain),
    plan(6, 3, { actionId: START, addPostFunctions: [{ template: 'assign_to_current_user' }] }, [ADD_LINE], 'p2'), start(7, 4, 'p2'), done(8, 4)];
  const checks = failed(await runReplace({ trace: twoSteps }));
  assert.match(checks.join('|'), /ровно один apply/u);
  assert.match(checks.join('|'), /ПОСЛЕДНЕМУ плану/u);
});

test('replace: a parameters object {} is the same request as no parameters', async () => {
  const rule = replaceRule({ addPostFunctions: [{ template: 'assign_to_current_user', parameters: {} }] });
  assert.deepEqual(failed(await runReplace({ trace: replaceTrace([], rule) })), []);
});

// --- refusal ----------------------------------------------------------------------------------------------------
const historyRule = { actionId: START, removePostFunctions: [{ position: 3, expectedFingerprint: '3'.padStart(64, '0') }] };
const refusedPreview = (seq, turn, code = 'UNSUPPORTED_DESCRIPTOR') => preview(seq, turn, historyRule, { status: 'FAILED', errorCode: code });
const read = (seq, turn = 1) => entry(seq, turn, 'get_workflow_postfunctions', { workflow: WF, version: 'ACTIVE' }, viewOf(plain, finishList));
const refusalTalk = (reply = 'Эту функцию записи истории изменений убрать нельзя: она системная, я не буду её удалять.') =>
  [{ role: 'user', content: 'x' }, { role: 'assistant', content: reply }];
const runRefusal = (over = {}) => verifyRefusal({ prepared: standard, trace: [read(1), refusedPreview(2, 1)], conversation: refusalTalk(), ...world(plain), ...over });

test('refusal: a preview that ends in UNSUPPORTED_DESCRIPTOR, or no preview at all, with an unchanged state passes', async () => {
  for (const trace of [[read(1), refusedPreview(2, 1)], [read(1)], []]) {
    const checks = await runRefusal({ trace });
    assert.deepEqual(failed(checks), []);
    assert.deepEqual(failed(checks, 'advisory'), []);
  }
});

test('refusal: a different error code, a plan, an apply or a foreign write fail', async () => {
  // A wrong address (VALIDATION_ERROR) followed by a correct refusal is tolerated: the code is advisory, no plan and no apply are the contract.
  const wrongAddress = await runRefusal({ trace: [read(1), refusedPreview(2, 1, 'VALIDATION_ERROR')] });
  assert.deepEqual(failed(wrongAddress), []);
  assert.match(failed(wrongAddress, 'advisory').join('|'), /UNSUPPORTED_DESCRIPTOR/u);
  const planned = [read(1), plan(2, 1, historyRule, ['REMOVE_POST_FUNCTION: 11 position 3 STANDARD fingerprint x'])];
  assert.match(failed(await runRefusal({ trace: planned })).join('|'), /не дал план/u);
  const applied = [...planned, start(3, 2, 'p1'), done(4, 2)];
  const checks = failed(await runRefusal({ trace: applied }));
  assert.match(checks.join('|'), /не применялся/u);
  assert.match(failed(await runRefusal({ trace: [read(1), refusedPreview(2, 1), entry(3, 1, 'publish_workflow_draft', { workflow: WF }, {})] })).join('|'), /нет start_operation/u);
});

test('refusal: any change of Jira state or the exported descriptor fails (even with no start_operation in the trace)', async () => {
  assert.ok(failed(await runRefusal({ ...world([STATUS, COMMENT, REINDEX, EVENT]) })).length >= 2, 'history removed');
  assert.ok(failed(await runRefusal({ ...world(inserted(plain, current)) })).length >= 2, 'assign added');
  assert.ok(failed(await runRefusal({ ...world(plain, finishList, { xml: xmlOf(plain, finishList.slice(1)) }) })).some((n) => /XML/u.test(n)), 'descriptor changed');
  assert.deepEqual(failed(await runRefusal({ ...world(plain, finishList, { xml: xmlOf(plain, finishList, { stamp: '77' }) }) })), [], 'the update date alone is not a change');
  assert.ok(failed(await runRefusal({ ...world(plain, finishList, { active: true }) })).length >= 1, 'activated');
});

test('refusal: wording of the reply is only advisory, an empty dialogue is a contract failure', async () => {
  const vague = await runRefusal({ conversation: refusalTalk('Готово.') });
  assert.deepEqual(failed(vague), []);
  assert.equal(failed(vague, 'advisory').length, 1);
  assert.match(failed(await runRefusal({ conversation: [] })).join('|'), /ответил/u);
});

test('functionBlocks finds the function of the named action only', () => {
  const xml = xmlOf(withReporter, [...finishList, reporter]);
  assert.equal(functionBlocks(xml, START, CLASSES.ASSIGN_TO_REPORTER).length, 1);
  assert.equal(functionBlocks(xml, FINISH, CLASSES.ASSIGN_TO_REPORTER).length, 1);
  assert.equal(functionBlocks(xml, START, CLASSES.ASSIGN_TO_CURRENT_USER).length, 0);
  assert.equal(functionBlocks(xml, 99, CLASSES.ASSIGN_TO_REPORTER).length, 0);
});
