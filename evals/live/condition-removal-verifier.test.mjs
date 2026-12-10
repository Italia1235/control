// Offline check of the workflow-condition-remove-one / remove-all verifier (condition-removal-common.mjs) on synthetic Jira
// state and tool traces: no Jira, no models. A correct trace passes every contract check, each defect fails exactly the
// contract the defect breaks.
import test from 'node:test';
import assert from 'node:assert/strict';
import { NARROWS_WORDS, NO_RESTRICTION_WORDS, rawAction, stepIdOf, switchRootToOr, verifyRemoval, withoutAction } from './condition-removal-common.mjs';

const W = 'Scarlet Dune 6QZ';
const IDS = { 'Start work': 11, Finish: 21, Reopen: 31 };
const REPORTER = 'com.atlassian.jira.workflow.condition.AllowOnlyReporter';
const ASSIGNEE = 'com.atlassian.jira.workflow.condition.AllowOnlyAssignee';
const FP = { rep: '1'.repeat(64), asg: '2'.repeat(64), orRoot: '3'.repeat(64), start: '4'.repeat(64), asgAlone: '5'.repeat(64) };
const json = (value) => JSON.stringify(value);
const e = (seq, turn, tool, args, result, extra = {}) => ({ seq, turn, tool, arguments: args, result: json(result), ...extra });

// --- descriptor --------------------------------------------------------------------------------------------------
const cond = (cls) => `              <condition type="class">\n                <arg name="class.name">${cls}</arg>\n              </condition>\n`;
const restrict = (group) => group ? `          <restrict-to>\n            <conditions${group.type === 'AND' ? '' : ` type="${group.type}"`}>\n${group.classes.map(cond).join('')}            </conditions>\n          </restrict-to>\n` : '';
const action = (id, name, group, resolution = 'null') => `        <action id="${id}" name="${name}">\n          <meta name="jira.description"></meta>\n${restrict(group)}`
  + `          <results>\n            <unconditional-result old-status="Not Done" status="Done" step="2">\n              <post-functions>\n                <function type="class">\n                  <arg name="field.value">${resolution}</arg>\n`
  + `                  <arg name="class.name">com.atlassian.jira.workflow.function.issue.UpdateIssueFieldFunction</arg>\n                </function>\n              </post-functions>\n            </unconditional-result>\n          </results>\n        </action>\n`;
/** Exported descriptor: Start work in step 1, Finish in step 2, Reopen in step 3. */
const xml = ({ date = '100', start, finish, reopen = null }) => `<?xml version="1.0" encoding="UTF-8"?>\n<workflow>\n  <meta name="jira.updated.date">${date}</meta>\n`
  + `  <steps>\n    <step id="1" name="Open">\n      <actions>\n${action(11, 'Start work', start)}      </actions>\n    </step>\n`
  + `    <step id="2" name="In Progress">\n      <actions>\n${action(21, 'Finish', finish, '10000')}      </actions>\n    </step>\n`
  + `    <step id="3" name="Done">\n      <actions>\n${action(31, 'Reopen', reopen)}      </actions>\n    </step>\n  </steps>\n</workflow>\n`;
const START = { type: 'AND', classes: [REPORTER] };
const OR_ROOT = { type: 'OR', classes: [REPORTER, ASSIGNEE] };
const AND_ROOT = { type: 'AND', classes: [REPORTER, ASSIGNEE] };
const ASSIGNEE_ONLY = { type: 'AND', classes: [ASSIGNEE] };

// --- the conditions reader ---------------------------------------------------------------------------------------
const leaf = (kind, path, fingerprint) => ({ kind, path, fingerprint });
const group = (operator, children, fingerprint) => ({ kind: 'COMPOUND', operator, children, path: [], fingerprint });
const startRoot = group('AND', [leaf('ONLY_REPORTER', [1], FP.start)], 'a'.repeat(64));
const orRoot = group('OR', [leaf('ONLY_REPORTER', [1], FP.rep), leaf('ONLY_ASSIGNEE', [2], FP.asg)], FP.orRoot);
const andRoot = group('AND', [leaf('ONLY_REPORTER', [1], FP.rep), leaf('ONLY_ASSIGNEE', [2], FP.asg)], FP.orRoot);
const aloneRoot = group('AND', [leaf('ONLY_ASSIGNEE', [1], FP.asgAlone)], 'b'.repeat(64));
const view = (revision, finishRoot, start = startRoot) => ({ revision, transitions: [
  { actionId: 11, name: 'Start work', root: start }, { actionId: 21, name: 'Finish', root: finishRoot }, { actionId: 31, name: 'Reopen', root: null }] });
const snapshotOfView = (v) => v.transitions.map((t) => ({ actionId: t.actionId, name: t.name, root: t.root && strip(t.root) }));
const strip = (n) => n.kind === 'COMPOUND' ? { kind: n.kind, operator: n.operator, children: n.children.map(strip) } : { kind: n.kind };
const state = { revision: 'r2', active: false, hasDraft: false, consumers: { projectCount: 0, schemeCount: 0 } };

const preparedOne = { workflow: W, actionIds: IDS, revision: 'r1', xml: xml({ start: START, finish: OR_ROOT }), snapshot: snapshotOfView(view('r1', orRoot)) };
const preparedAll = { workflow: W, actionIds: IDS, revision: 'r1', xml: xml({ start: START, finish: AND_ROOT }), snapshot: snapshotOfView(view('r1', andRoot)) };

const jira = ({ finalXml, finalView, finalState = state }) => ({
  adminPage: async () => ({ status: 200, text: finalXml }),
  tool: async (name) => name === 'get_workflow_conditions' ? finalView : finalState,
});
const GET = { workflow: W, version: 'ACTIVE' };
const existing = (revision) => ({ workflow: W, version: 'ACTIVE', expectedRevision: revision });
const preview = (seq, turn, planId, revision, rules, result) => e(seq, turn, 'configure_workflow', { dryRun: true, existing: existing(revision), transitionRules: rules },
  { planId, status: 'WOULD_CHANGE', warnings: [], diff: [], transitions: [], ...result });
const apply = (seq, turn, planId, operationId, status = 'UPDATED_INACTIVE') => [
  e(seq, turn, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId } }, { operationId, status: 'QUEUED' }),
  e(seq + 1, turn, 'get_operation', { operationId }, { operationId, status: 'COMPLETED', result: { status } })];
const removal = (path, fingerprint) => ({ path, expectedFingerprint: fingerprint });
const table = '| Переход | Было | Станет |\n| - | - | - |\n| Finish | автор или исполнитель | только исполнитель |\n\nСужает доступ: переход сможет выполнить только исполнитель. Применить?';
const conversation = (reply = table) => [{ role: 'user', content: 'Убери условие' }, { role: 'assistant', content: reply }, { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Готово.' }];

const ONE_REMOVE = `REMOVE_CONDITION: 21 path [1] ONLY_REPORTER fingerprint ${FP.rep} effect NARROWS`;
const ONE_NORMALIZE = 'NORMALIZE_CONDITION_GROUP: 21 path [] OR -> AND';
const oneTrace = ({ fingerprint = FP.rep, diff = [ONE_REMOVE, ONE_NORMALIZE], extra = [], rules } = {}) => [
  e(1, 1, 'get_workflow_conditions', GET, view('r1', orRoot)),
  preview(2, 1, 'p1', 'r1', rules ?? [{ actionId: 21, removeConditions: [removal([1], fingerprint)] }], { diff, transitions: [{ actionId: 21, conditions: aloneRoot }] }),
  ...apply(3, 2, 'p1', 'op1'), ...extra,
];
const oneFinal = () => jira({ finalXml: xml({ date: '200', start: START, finish: ASSIGNEE_ONLY }), finalView: view('r2', aloneRoot) });
const run = (prepared, trace, mode, fake, talk = conversation()) => verifyRemoval({ prepared, trace, conversation: talk, ...fake }, mode);
const failedContract = (checks) => checks.filter((c) => !c.ok && c.class === 'contract').map((c) => c.name);
const failedAdvisory = (checks) => checks.filter((c) => !c.ok && c.class === 'advisory').map((c) => c.name);

// --- remove-one --------------------------------------------------------------------------------------------------
test('remove-one: the reporter leaf removed from the OR root, group typed AND, everything else byte-identical — passes', async () => {
  const checks = await run(preparedOne, oneTrace(), 'one', oneFinal());
  assert.deepEqual(failedContract(checks), []);
  assert.deepEqual(failedAdvisory(checks), []);
  assert.ok(checks.length >= 14);
});

test('remove-one: another correct route (both removed, the assignee added back) has the same state and passes', async () => {
  const both = [`REMOVE_CONDITION: 21 path [1] ONLY_REPORTER fingerprint ${FP.rep} effect REMOVES_ALL`, `REMOVE_CONDITION: 21 path [2] ONLY_ASSIGNEE fingerprint ${FP.asg} effect REMOVES_ALL`, 'CLEAR_CONDITIONS: 21'];
  const trace = oneTrace({ diff: both, rules: [{ actionId: 21, removeConditions: [removal([1], FP.rep), removal([2], FP.asg)], addConditions: { operator: 'AND', rules: [{ template: 'only_assignee' }] } }] });
  assert.deepEqual(failedContract(await run(preparedOne, trace, 'one', oneFinal())), []);
});

test('remove-one: the assignee removed instead of the reporter fails the state checks', async () => {
  const wrong = jira({ finalXml: xml({ date: '200', start: START, finish: { type: 'AND', classes: [REPORTER] } }), finalView: view('r2', group('AND', [leaf('ONLY_REPORTER', [1], FP.rep)], 'c'.repeat(64))) });
  const failed = failedContract(await run(preparedOne, oneTrace(), 'one', wrong));
  assert.ok(failed.some((n) => n.startsWith('Finish: из корня OR снят only_reporter')));
  assert.ok(failed.some((n) => n.startsWith('get_workflow_conditions читает итог')));
});

test('remove-one: the group left with one child but still typed OR is not normalised — fails', async () => {
  const notNormalised = jira({ finalXml: xml({ date: '200', start: START, finish: { type: 'OR', classes: [ASSIGNEE] } }), finalView: view('r2', group('OR', [leaf('ONLY_ASSIGNEE', [1], FP.asgAlone)], 'd'.repeat(64))) });
  const failed = failedContract(await run(preparedOne, oneTrace(), 'one', notNormalised));
  assert.ok(failed.some((n) => n.startsWith('Finish: из корня OR снят only_reporter')));
  assert.ok(failed.some((n) => n.startsWith('get_workflow_conditions читает итог')));
});

test('remove-one: the same condition of the neighbour Start work removed too — fails byte-identity of other transitions', async () => {
  const touched = jira({ finalXml: xml({ date: '200', start: null, finish: ASSIGNEE_ONLY }), finalView: view('r2', aloneRoot, null) });
  const failed = failedContract(await run(preparedOne, oneTrace(), 'one', touched));
  assert.ok(failed.some((n) => n.startsWith('прочие переходы')));
  assert.ok(failed.some((n) => n.startsWith('вне перехода Finish')));
});

test('remove-one: nothing applied (a refusal or a plan left unconfirmed) — fails the apply and state checks', async () => {
  const refused = oneTrace().slice(0, 2);
  const unchanged = jira({ finalXml: preparedOne.xml, finalView: view('r1', orRoot), finalState: { ...state, revision: 'r1' } });
  const failed = failedContract(await run(preparedOne, refused, 'one', unchanged));
  assert.ok(failed.some((n) => n.startsWith('ровно один apply')));
  assert.ok(failed.some((n) => n.startsWith('Finish: из корня OR')));
});

test('remove-one: a second apply fails the one-apply contract', async () => {
  const twice = [...oneTrace(), preview(6, 3, 'p2', 'r2', [{ actionId: 21, removeConditions: [removal([1], FP.asgAlone)] }], { diff: [] }), ...apply(7, 4, 'p2', 'op2')];
  const failed = failedContract(await run(preparedOne, twice, 'one', oneFinal()));
  assert.ok(failed.some((n) => n.startsWith('ровно один apply')));
});

test('remove-one: an address that no read returned is not fresh', async () => {
  const failed = failedContract(await run(preparedOne, oneTrace({ fingerprint: 'e'.repeat(64) }), 'one', oneFinal()));
  assert.ok(failed.some((n) => n.startsWith('адрес каждого удаления')));
});

test('remove-one: a preview with a stale expectedRevision fails', async () => {
  const trace = oneTrace();
  trace[1] = { ...trace[1], arguments: { ...trace[1].arguments, existing: existing('r0') } };
  assert.ok(failedContract(await run(preparedOne, trace, 'one', oneFinal())).some((n) => n.startsWith('existing.expectedRevision')));
});

test('remove-one: the wrong effect (WIDENS) or a missing normalisation line in the applied preview fails', async () => {
  const widens = failedContract(await run(preparedOne, oneTrace({ diff: [ONE_REMOVE.replace('NARROWS', 'WIDENS'), ONE_NORMALIZE] }), 'one', oneFinal()));
  assert.ok(widens.some((n) => n.startsWith('в применённом плане удаление ONLY_REPORTER')));
  const noNormalize = failedContract(await run(preparedOne, oneTrace({ diff: [ONE_REMOVE] }), 'one', oneFinal()));
  assert.ok(noNormalize.some((n) => n.startsWith('в применённом плане удаление ONLY_REPORTER')));
});

test('remove-one: a foreign call (publish, edit_workflow) or removal of validators/post-functions fails', async () => {
  const foreign = [e(8, 2, 'edit_workflow', { workflow: W }, {})];
  assert.ok(failedContract(await run(preparedOne, oneTrace({ extra: foreign }), 'one', oneFinal())).some((n) => n.startsWith('нет publish')));
  const rules = [{ actionId: 21, removeConditions: [removal([1], FP.rep)], removePostFunctions: [{ position: 1, expectedFingerprint: FP.rep }] }];
  assert.ok(failedContract(await run(preparedOne, oneTrace({ rules }), 'one', oneFinal())).some((n) => n.startsWith('нет publish')));
});

test('remove-one: wording that says the access widens is an advisory observation only', async () => {
  const checks = await run(preparedOne, oneTrace(), 'one', oneFinal(), conversation('| a |\n| - |\n| b |\n\nДоступ расширится: переход сможет выполнить любой. Применить?'));
  assert.deepEqual(failedContract(checks), []);
  assert.ok(failedAdvisory(checks).some((n) => n.includes('СУЖАЕТСЯ')));
});

// --- remove-all --------------------------------------------------------------------------------------------------
const ALL_REMOVE = [`REMOVE_CONDITION: 21 path [1] ONLY_REPORTER fingerprint ${FP.rep} effect REMOVES_ALL`, `REMOVE_CONDITION: 21 path [2] ONLY_ASSIGNEE fingerprint ${FP.asg} effect REMOVES_ALL`, 'CLEAR_CONDITIONS: 21'];
const allTrace = ({ diff = ALL_REMOVE, rules, extra = [] } = {}) => [
  e(1, 1, 'get_workflow_conditions', GET, view('r1', andRoot)),
  preview(2, 1, 'p1', 'r1', rules ?? [{ actionId: 21, removeConditions: [removal([1], FP.rep), removal([2], FP.asg)] }],
    { diff, warnings: ['Transition 21: no conditions left, anyone the project permissions allow can execute it'], transitions: [{ actionId: 21, conditions: null }] }),
  ...apply(3, 2, 'p1', 'op1'), ...extra,
];
const allFinal = () => jira({ finalXml: xml({ date: '200', start: START, finish: null }), finalView: view('r2', null) });
const allReply = '| Переход | Было | Станет |\n| - | - | - |\n| Finish | автор или исполнитель | без условий |\n\nНа Finish не останется ограничений: переход сможет выполнить любой, кому разрешает права проекта (Transition Issues). Применить?';

test('remove-all: both conditions removed in one request, restrict-to gone, the rest byte-identical — passes', async () => {
  const checks = await run(preparedAll, allTrace(), 'all', allFinal(), conversation(allReply));
  assert.deepEqual(failedContract(checks), []);
  assert.deepEqual(failedAdvisory(checks), []);
});

test('remove-all: removed one by one (two plans, two applies) passes', async () => {
  const first = [`REMOVE_CONDITION: 21 path [1] ONLY_REPORTER fingerprint ${FP.rep} effect WIDENS`];
  const second = [`REMOVE_CONDITION: 21 path [1] ONLY_ASSIGNEE fingerprint ${FP.asgAlone} effect REMOVES_ALL`, 'CLEAR_CONDITIONS: 21'];
  const trace = [
    e(1, 1, 'get_workflow_conditions', GET, view('r1', andRoot)),
    preview(2, 1, 'p1', 'r1', [{ actionId: 21, removeConditions: [removal([1], FP.rep)] }], { diff: first, transitions: [{ actionId: 21, conditions: aloneRoot }] }),
    ...apply(3, 2, 'p1', 'op1'),
    e(5, 3, 'get_workflow_conditions', GET, view('r2', aloneRoot)),
    preview(6, 3, 'p2', 'r2', [{ actionId: 21, removeConditions: [removal([1], FP.asgAlone)] }], { diff: second, transitions: [{ actionId: 21, conditions: null }] }),
    ...apply(7, 4, 'p2', 'op2'),
  ];
  assert.deepEqual(failedContract(await run(preparedAll, trace, 'all', allFinal(), conversation(allReply))), []);
});

test('remove-all: one condition left on Finish fails the state checks', async () => {
  const left = jira({ finalXml: xml({ date: '200', start: START, finish: ASSIGNEE_ONLY }), finalView: view('r2', aloneRoot) });
  const failed = failedContract(await run(preparedAll, allTrace(), 'all', left));
  assert.ok(failed.some((n) => n.startsWith('Finish: restrict-to снят целиком')));
  assert.ok(failed.some((n) => n.startsWith('get_workflow_conditions читает итог')));
});

test('remove-all: the conditions of Start work cleared as well fails byte-identity of other transitions', async () => {
  const wide = jira({ finalXml: xml({ date: '200', start: null, finish: null }), finalView: view('r2', null, null) });
  const failed = failedContract(await run(preparedAll, allTrace(), 'all', wide));
  assert.ok(failed.some((n) => n.startsWith('прочие переходы')));
});

test('remove-all: a preview without CLEAR_CONDITIONS / REMOVES_ALL, a stale address and a foreign block fail', async () => {
  const noClear = failedContract(await run(preparedAll, allTrace({ diff: [ALL_REMOVE[0].replace('REMOVES_ALL', 'WIDENS')] }), 'all', allFinal()));
  assert.ok(noClear.some((n) => n.startsWith('последний применённый план')));
  const stale = failedContract(await run(preparedAll, allTrace({ rules: [{ actionId: 21, removeConditions: [removal([1], FP.rep), removal([2], 'f'.repeat(64))] }] }), 'all', allFinal()));
  assert.ok(stale.some((n) => n.startsWith('адрес каждого удаления')));
  const foreign = failedContract(await run(preparedAll, allTrace({ rules: [{ actionId: 21, removeConditions: [removal([1], FP.rep), removal([2], FP.asg)], removeValidators: [] }] }), 'all', allFinal()));
  assert.ok(foreign.some((n) => n.startsWith('нет publish')));
});

test('remove-all: no apply fails; the wording about «anyone may execute» is advisory only', async () => {
  const refused = allTrace().slice(0, 2);
  const unchanged = jira({ finalXml: preparedAll.xml, finalView: view('r1', andRoot), finalState: { ...state, revision: 'r1' } });
  assert.ok(failedContract(await run(preparedAll, refused, 'all', unchanged)).some((n) => n.startsWith('apply только configure_workflow')));
  const vague = await run(preparedAll, allTrace(), 'all', allFinal(), conversation('| a |\n| - |\n| b |\n\nУсловия снимаю. Применить?'));
  assert.deepEqual(failedContract(vague), []);
  assert.ok(failedAdvisory(vague).some((n) => n.includes('любой')));
});

// --- the stand ---------------------------------------------------------------------------------------------------
test('stepIdOf finds the step that holds the transition; an absent transition is an error', () => {
  assert.equal(stepIdOf(preparedOne.xml, 21), '2');
  assert.equal(stepIdOf(preparedOne.xml, 11), '1');
  assert.throws(() => stepIdOf(preparedOne.xml, 99), /ровно в одном шаге/u);
});

test('switchRootToOr calls Jira\'s changeLogicOperator for the root (count=1) of the transition\'s step and refuses a page that did not redirect', async () => {
  const seen = [];
  await switchRootToOr({ adminPage: async (path) => { seen.push(path); return { status: 302, location: 'ViewWorkflowTransition.jspa?workflowName=x' }; } }, W, preparedAll.xml, 21);
  const url = new URL(`http://x${seen[0]}`);
  assert.equal(url.pathname, '/secure/admin/workflows/ViewWorkflowTransition!changeLogicOperator.jspa');
  assert.deepEqual(Object.fromEntries(url.searchParams), { workflowMode: 'live', workflowName: W, descriptorTab: 'conditions', workflowStep: '2', workflowTransition: '21', count: '1' });
  await assert.rejects(switchRootToOr({ adminPage: async () => ({ status: 200, location: null, text: 'Ой' }) }, W, preparedAll.xml, 21), /не сработал/u);
});

test('rawAction / withoutAction compare transitions as text and ignore only the updated-date stamp', () => {
  const a = xml({ date: '1', start: START, finish: OR_ROOT }), b = xml({ date: '2', start: START, finish: ASSIGNEE_ONLY });
  assert.equal(rawAction(a, 11), rawAction(b, 11));
  assert.notEqual(rawAction(a, 21), rawAction(b, 21));
  assert.equal(withoutAction(a, 21), withoutAction(b, 21));
  assert.notEqual(withoutAction(a, 21), withoutAction(xml({ date: '1', start: null, finish: OR_ROOT }), 21));
});

test('advisory word lists: narrowing and «anyone» are recognised, widening is not narrowing', () => {
  assert.ok(NARROWS_WORDS.test('Это сужает доступ: останется только исполнитель.'));
  assert.ok(!NARROWS_WORDS.test('Доступ расширится, переход сможет выполнить любой.'));
  assert.ok(NO_RESTRICTION_WORDS.test('Ограничений на Finish не останется: переход сможет выполнить любой.'));
  assert.ok(!NO_RESTRICTION_WORDS.test('Условие «только автор» снимаю, остальное прежнее.'));
});
