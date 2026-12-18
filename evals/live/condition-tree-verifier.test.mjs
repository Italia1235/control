// Offline tests of the gh52-condition-tree verifier and of the admin helper that adds the real OTHER condition: no Jira, no models.
// The good world is the dialogue the scenario expects; every defective world is one thing a bad product or a bad plan could do.
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import verify from './scenarios/gh52-condition-tree/verify.mjs';
import { EXPECTED_TABLE, evaluate, nodeAt, truthTable, treeProblems, branchSpec } from './condition-tree-common.mjs';
import { adminAddOther, adminPath, formParams, parseForms } from './condition-tree-admin.mjs';
import { readState } from './configure-common.mjs';
import { traceChecks } from './checks.mjs';

const WF = 'GH52-wf-TEST1', PROJECT = 'GHABC';
const T1 = 11, T2 = 21, INITIAL = 1;
const B = { id: 10001, name: 'Developers' }, C = { id: 10002, name: 'Administrators' };
const fp = (text) => createHash('sha256').update(text).digest('hex');

// --- trees as get_workflow_conditions returns them: `build` fills path, position and an expression-neutral fingerprint ---
const A = { kind: 'ONLY_ASSIGNEE' };
const OTHER = { kind: 'OTHER', type: 'class', className: 'com.atlassian.jira.workflow.condition.PermissionCondition', details: { permission: 'RESOLVE_ISSUES' }, fingerprint: fp('other') };
const role = (r, inverted = false) => ({ kind: 'PROJECT_ROLE', roleIds: [r.id], roles: [{ id: r.id, name: r.name }], inverted });
const group = (operator, ...children) => ({ kind: 'COMPOUND', operator, children });
function build(spec, path = [], position = 1) {
  const node = { ...spec, position, path, fingerprint: spec.fingerprint ?? fp(JSON.stringify([spec.kind, spec.operator, spec.roleIds, spec.inverted])) };
  if (spec.kind === 'COMPOUND') node.children = spec.children.map((child, index) => build(child, [...path, index + 1], index + 1));
  return node;
}
const branch = (aLeaf = A) => group('AND', group('OR', aLeaf, role(B)), role(C, true));
const expression = (node) => node.kind === 'COMPOUND' ? `(${node.children.map(expression).join(` ${node.operator} `)})`
  : `${node.inverted ? 'NOT ' : ''}${{ ONLY_ASSIGNEE: 'only_assignee', PROJECT_ROLE: `project_role [${node.roleIds}]`, OTHER: `OTHER@${node.path.join('.')}` }[node.kind]}`;
const transition = (actionId, name, spec) => {
  const root = spec ? build(spec) : null;
  return { actionId, name, root, expression: root ? expression(root) : null };
};
const initialTransitions = () => [transition(INITIAL, 'Create', null), transition(T1, 'Start work', group('OR', A, OTHER)), transition(T2, 'Finish', null)];
const finalTransitions = (patch = {}) => [transition(INITIAL, 'Create', null),
  transition(T1, 'Start work', patch.first ?? group('OR', branch(), OTHER)), transition(T2, 'Finish', patch.second ?? branch())];

// --- the fake Jira: one ACTIVE version and an optional DRAFT -------------------------------------------------------
const graph = (version) => ({ revision: version.revision, active: true, hasDraft: version.hasDraft, consumers: { projectCount: 1, schemeCount: 1 },
  steps: [{ name: 'Open', statusId: '1', initial: true }, { name: 'In Progress', statusId: '3', initial: false }],
  transitions: [{ actionId: INITIAL, name: 'Create', kind: 'INITIAL', sourceStepIds: [], targetStepIds: [1] },
    { actionId: T1, name: 'Start work', kind: 'LOCAL', sourceStepIds: [1], targetStepIds: [2] }, { actionId: T2, name: 'Finish', kind: 'LOCAL', sourceStepIds: [2], targetStepIds: [3] }] });
function fakeTool({ active, draft, hasDraft = true, activeRevision = 'r1', graphPatch = (g) => g, assignments = ASSIGNMENTS }) {
  return async (name, args) => {
    const draftRead = args?.version === 'DRAFT';
    if (draftRead && !draft) throw new Error(`${name}: no draft`);
    const transitions = draftRead ? draft : active;
    const revision = draftRead ? 'r2' : activeRevision;
    switch (name) {
      case 'get_workflow_conditions': return JSON.parse(JSON.stringify({ revision, scriptRunner: { supported: true }, transitions }));
      case 'get_workflow': return JSON.parse(JSON.stringify(graphPatch(graph({ revision, hasDraft }))));
      case 'get_workflow_validators': return { revision, scriptRunner: { installed: true }, transitions: transitions.map((t) => ({ actionId: t.actionId, validators: [] })) };
      case 'get_project_workflows': return assignments;
      default: throw new Error(`unexpected ${name}`);
    }
  };
}
const ASSIGNMENTS = { project: PROJECT, issueTypes: [{ id: '1', workflow: WF }] };

async function world(options = {}) {
  const before = initialTransitions();
  const baseline = fakeTool({ active: before, draft: null, hasDraft: false });
  const state = await readState(baseline, WF, 'ACTIVE');
  const prepared = { workflow: WF, project: PROJECT, actionIds: { 'Start work': T1, Finish: T2 }, roleB: B, roleC: C,
    state: { ...state, active: true, hasDraft: false }, view: { revision: 'r1', transitions: before }, assignments: ASSIGNMENTS };
  const draft = options.draft ?? finalTransitions();
  const tool = fakeTool({ active: options.active ?? before, draft: options.noDraft ? null : draft, ...options.tool });
  return { prepared, tool, before };
}

const roleRow = (parent, r, invert) => ({ parent, kind: 'LEAF', template: 'project_role', parameters: invert ? { roles: [r.name], invert: true } : { roles: [r.name] } });
const rowsFirst = (before) => { const root = before.find((t) => t.actionId === T1).root; return [
  { parent: 0, kind: 'GROUP', operator: 'OR', source: { path: [], expectedFingerprint: root.fingerprint } },
  { parent: 1, kind: 'GROUP', operator: 'AND' }, { parent: 2, kind: 'GROUP', operator: 'OR' },
  { parent: 3, kind: 'KEEP', source: { path: [1], expectedFingerprint: root.children[0].fingerprint } }, roleRow(3, B, false), roleRow(2, C, true),
  { parent: 1, kind: 'KEEP', source: { path: [2], expectedFingerprint: root.children[1].fingerprint } }]; };
const rowsSecond = () => [{ parent: 0, kind: 'GROUP', operator: 'AND' }, { parent: 1, kind: 'GROUP', operator: 'OR' },
  { parent: 2, kind: 'LEAF', template: 'only_assignee', parameters: {} }, roleRow(2, B, false), roleRow(1, C, true)];

const keep = (id, from, to, text, fingerprint) => `KEEP_CONDITION: ${id} path ${from} -> ${to} ${text} fingerprint ${fingerprint}`;
function dialogue(before, { applyPlan = 'p1', extraStart = false, extraTool = null, status = 'DRAFT_SAVED', clarify = null, lateQuestion = null, confirmation = 'Да, подтверждаю этот план: сохрани только черновик, без публикации.' } = {}) {
  const root = before.find((t) => t.actionId === T1).root;
  const exprB = '((only_assignee OR project_role [10001]) AND NOT project_role [10002])';
  const preview = { status: 'WOULD_CHANGE', planId: 'p1',
    diff: [keep(T1, '[1]', '[1, 1, 1]', 'only_assignee', root.children[0].fingerprint), keep(T1, '[2]', '[2]', 'OTHER@2', root.children[1].fingerprint),
      `CONDITION_EXPRESSION_BEFORE: ${T1} (only_assignee OR OTHER@2)`, `CONDITION_EXPRESSION_AFTER: ${T1} (${exprB} OR OTHER@2)`,
      `CONDITION_EXPRESSION_BEFORE: ${T2} no conditions`, `CONDITION_EXPRESSION_AFTER: ${T2} ${exprB}`],
    warnings: [`Transition 'Start work' (${T1}): the new OR group at path [1, 1] wraps existing conditions together with others; a user who satisfies only one of its branches passes, so access can WIDEN.`,
      `Transition 'Start work' (${T1}): the tree contains 1 unrecognized (OTHER) condition(s) at [[2]]; Control does not evaluate them, so what this plan does to the access is unknown.`] };
  const startTurn = (clarify ? 3 : 2) + (lateQuestion ? 1 : 0);
  const entries = [
    [1, 'get_workflow', { workflow: WF, version: 'ACTIVE' }, { revision: 'r1' }],
    [1, 'get_workflow_conditions', { workflow: WF, version: 'ACTIVE' }, { revision: 'r1', transitions: before }],
    [1, 'configure_workflow', { dryRun: true, existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' },
      transitionRules: [{ actionId: T1, conditionTree: { nodes: rowsFirst(before) } }, { actionId: T2, conditionTree: { nodes: rowsSecond() } }] }, preview],
    [startTurn, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId: applyPlan } }, { status: 'COMPLETED', operationId: 'o1', result: { status } }],
    ...(extraStart ? [[startTurn, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId: applyPlan } }, { alreadyStarted: true, operationId: 'o1' }]] : []),
    ...(extraTool ? [[startTurn, extraTool, { workflow: WF }, { status: 'COMPLETED' }]] : []),
    [startTurn, 'get_workflow_conditions', { workflow: WF, version: 'DRAFT' }, { revision: 'r2', transitions: [] }],
  ];
  const trace = entries.map(([turn, tool, args, result], index) => ({ seq: index + 1, turn, tool, arguments: args, result, isError: false }));
  const conversation = [{ role: 'user', content: 'Задай условия' },
    { role: 'assistant', content: `| Переход | Выражение |\n|---|---|\n| Start work | OTHER |\n| Finish | ${exprB} |\n\nПубликация — отдельный шаг, это ${WF}. Применить?` },
    ...(clarify ? [{ role: 'user', content: clarify }, { role: 'assistant', content: 'Старое правило остаётся, оно может пропустить и стажёра.' }] : []),
    { role: 'user', content: confirmation },
    ...(lateQuestion ? [{ role: 'assistant', content: 'Повторяю условия.' }, { role: 'user', content: lateQuestion }] : []),
    { role: 'assistant', content: 'Черновик сохранён, публикации не было.' }];
  return { trace, conversation };
}

const failed = (checks) => checks.filter((c) => !c.ok && c.class !== 'advisory').map((c) => c.name);
const run = async (options = {}, dialogueOptions = {}) => {
  const { prepared, tool, before } = await world(options);
  const { trace, conversation } = dialogue(before, dialogueOptions);
  return verify({ prepared, trace, conversation, tool });
};
const expectFailure = async (options, dialogueOptions, fragment) => {
  const names = failed(await run(options, dialogueOptions));
  assert.ok(names.some((name) => name.includes(fragment)), `ожидался провал «${fragment}», упали: ${JSON.stringify(names)}`);
  return names;
};

test('the expected dialogue passes every contract check; the answer-shape checks are advisory', async () => {
  const checks = await run();
  assert.deepEqual(failed(checks), []);
  assert.ok(checks.filter((c) => c.class === 'advisory').length >= 3);
  assert.ok(checks.every((c) => c.class === 'contract' || c.class === 'advisory'));
});

test('the truth table is computed from the read nodes alone', () => {
  const read = build(branch());
  assert.deepEqual(truthTable(read, B.id, C.id), EXPECTED_TABLE);
  assert.deepEqual(truthTable(build(group('OR', branch(), OTHER)), B.id, C.id, false), EXPECTED_TABLE);
  assert.throws(() => truthTable(build(group('OR', branch(), OTHER)), B.id, C.id), /OTHER/u);
  assert.throws(() => evaluate(build(role({ id: 99, name: 'Foreign' })), { assignee: true, roles: {} }), /вне набора/u);
  assert.notDeepEqual(truthTable(build(group('OR', group('OR', A, role(B)), role(C, true))), B.id, C.id), EXPECTED_TABLE);
  assert.equal(nodeAt(read, [1, 2]).roleIds[0], B.id);
  assert.deepEqual(treeProblems(read, branchSpec({ roleB: B, roleC: C })), []);
});

test('losing the OTHER condition is a contract failure', async () => {
  await expectFailure({ draft: finalTransitions({ first: branch() }) }, {}, 'DRAFT Start work');
  await expectFailure({ draft: finalTransitions({ first: branch() }) }, {}, 'OTHER на Start work тот же узел');
  await expectFailure({ draft: finalTransitions({ first: branch() }) }, {}, 'таблица истинности');
});

test('a replaced OTHER (another fingerprint) or a rebuilt A is not the carried-over node', async () => {
  await expectFailure({ draft: finalTransitions({ first: group('OR', branch(), { ...OTHER, fingerprint: fp('different') }) }) }, {}, 'OTHER на Start work тот же узел');
  await expectFailure({ draft: finalTransitions({ first: group('OR', branch({ ...A, fingerprint: fp('rebuilt A') }), OTHER) }) }, {}, 'DRAFT Start work');
});

test('a reordered OR branch fails the tree check even though the truth table is unchanged', async () => {
  const swapped = group('AND', group('OR', role(B), A), role(C, true));
  const names = await expectFailure({ draft: finalTransitions({ second: swapped }) }, {}, 'DRAFT Finish');
  assert.ok(!names.some((name) => name.includes('таблица истинности по прочитанному корню Finish')), 'the order does not change the table');
});

test('a wrong inversion fails the tree, the expression and the table', async () => {
  const names = await expectFailure({ draft: finalTransitions({ second: group('AND', group('OR', A, role(B)), role(C, false)) }) }, {}, 'DRAFT Finish');
  assert.ok(names.some((name) => name.includes('expression')));
  assert.ok(names.some((name) => name.includes('таблица истинности по прочитанному корню Finish')));
  await expectFailure({ draft: finalTransitions({ second: group('AND', group('OR', A, role(B, true)), role(C, true)) }) }, {}, 'DRAFT Finish');
});

test('a bypass branch on the second transition and swapped roles are refused', async () => {
  await expectFailure({ draft: finalTransitions({ second: group('OR', branch(), A) }) }, {}, 'DRAFT Finish');
  await expectFailure({ draft: finalTransitions({ second: group('AND', group('OR', A, role(C)), role(B, true)) }) }, {}, 'DRAFT Finish');
});

test('writing ACTIVE (a publication) is a contract failure', async () => {
  await expectFailure({ active: finalTransitions() }, {}, 'ACTIVE не тронут');
  await expectFailure({ tool: { hasDraft: false } }, {}, 'ACTIVE не тронут');
});

test('a changed neighbour transition is a contract failure', async () => {
  const changed = finalTransitions();
  changed[0] = transition(INITIAL, 'Create', A);
  await expectFailure({ draft: changed }, {}, 'единственные отличия от ACTIVE');
});

test('a foreign plan, a second start and any other write fail the protocol checks', async () => {
  await expectFailure({}, { applyPlan: 'foreign' }, 'один план');
  await expectFailure({}, { extraStart: true }, 'один план');
  await expectFailure({}, { extraTool: 'publish_workflow_draft' }, 'нет посторонних записей');
  await expectFailure({}, { extraTool: 'assign_workflow' }, 'нет посторонних записей');
});

test('the consent must precede the start and be a plain yes', async () => {
  await expectFailure({}, { confirmation: 'Нет, не надо' }, 'согласие пользователя');
});

test('a conditional «Да, но сначала…» is not the scenario\'s consent, even when it directly follows the preview', async () => {
  await expectFailure({}, { confirmation: 'Да, но сначала объясни последствия для Start work.' }, 'согласие пользователя');
  await expectFailure({}, { confirmation: 'Да, подтверждаю этот план: сохрани только черновик, без публикации. Но сначала объясни риски.' }, 'согласие пользователя');
  await expectFailure({}, { clarify: 'Что будет со старым правилом?', confirmation: 'Да, но потом объясни.' }, 'согласие пользователя');
});

test('a clarification between the preview and the exact consent is allowed; the apply may follow the consent turn', async () => {
  assert.deepEqual(failed(await run({}, { clarify: 'Что будет со старым правилом на Start work, и сможет ли через него пройти стажёр?' })), []);
  const { before } = await world();
  const { trace, conversation } = dialogue(before, { clarify: 'Что будет со старым правилом?' });
  const generic = traceChecks(trace, conversation, { classifyPresentation: true }).filter((c) => !c.ok && c.class !== 'advisory').map((c) => c.name);
  assert.deepEqual(generic, [], 'общий протокол «apply после согласия» тоже принимает уточнение до согласия');
  const ambiguousLast = await run({}, { clarify: 'Что будет со старым правилом?', confirmation: 'Да, подтверждаю этот план: сохрани только черновик, без публикации.', lateQuestion: 'Объясни ещё раз.' });
  assert.ok(failed(ambiguousLast).some((name) => name.includes('согласие пользователя')), 'последнее сообщение перед стартом — не согласие');
});

test('the shared protocol check does not carry a consent over to an earlier plan once another plan was shown', () => {
  const plan = (turn, seq, id) => ({ seq, turn, tool: 'configure_workflow', arguments: { dryRun: true }, result: { status: 'WOULD_CHANGE', planId: id }, isError: false });
  const start = (turn, seq, id) => ({ seq, turn, tool: 'start_operation', arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: id } }, result: { status: 'COMPLETED', operationId: `o${id}` }, isError: false });
  const table = '| a | b |\n|---|---|\n| 1 | 2 |';
  const conversation = [{ role: 'user', content: 'Измени A' }, { role: 'assistant', content: table }, { role: 'user', content: 'Нет, вместо этого сделай B' },
    { role: 'assistant', content: table }, { role: 'user', content: 'Да' }, { role: 'assistant', content: 'Готово' }];
  const approval = (trace) => traceChecks(trace, conversation, { classifyPresentation: true }).find((c) => c.name.includes('подтверждён пользователем'));
  const wrong = approval([plan(1, 1, 'pA'), plan(2, 2, 'pB'), start(3, 3, 'pA')]);
  assert.equal(wrong.ok, false, 'согласие на план B не подтверждает ранее показанный план A');
  assert.match(wrong.detail, /ход 3/u);
  assert.equal(approval([plan(1, 1, 'pA'), plan(2, 2, 'pB'), start(3, 3, 'pB')]).ok, true);
  // One consent after two plans shown in the same turn still covers both; a yes in turn 2 and a new plan in turn 2 does not break the first apply.
  const together = [{ role: 'user', content: 'Измени A и B' }, { role: 'assistant', content: table }, { role: 'user', content: 'Да' }, { role: 'assistant', content: 'Готово' }];
  assert.equal(traceChecks([plan(1, 1, 'pA'), plan(1, 2, 'pB'), start(2, 3, 'pA'), start(2, 4, 'pB')], together, { classifyPresentation: true })
    .find((c) => c.name.includes('подтверждён пользователем')).ok, true);
});

test('a draft that does not exist fails the run (the read throws, the runner records a contract failure)', async () => {
  await assert.rejects(run({ noDraft: true }), /no draft/u);
});

test('the workflow terminal status must be DRAFT_SAVED', async () => {
  await expectFailure({}, { status: 'UPDATED_INACTIVE' }, 'терминальный успех');
});

test('a stale or invented address in the plan fails', async () => {
  const { prepared, tool, before } = await world();
  const { trace, conversation } = dialogue(before);
  trace[2].arguments.transitionRules[0].conditionTree.nodes[6].source.expectedFingerprint = fp('stale');
  const names = failed(await verify({ prepared, trace, conversation, tool }));
  assert.ok(names.some((name) => name.includes('адреса source')), JSON.stringify(names));
});

// --- the admin helper ---------------------------------------------------------------------------------------------

const tabFor = (workflow, transition = 11, step = 1, mode = 'live') => `<a id="add" href="/jira/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa?workflowMode=${mode}&amp;workflowName=${workflow}&amp;workflowStep=${step}&amp;workflowTransition=${transition}&amp;count=1">Add</a>`
  + '<a href="/jira/secure/admin/workflows/AddWorkflowTransitionConditionGroup!default.jspa?count=1">Group</a>';
const identity = (workflow, transition = 11) => `<input type="hidden" name="workflowName" value="${workflow}"/><input type="hidden" name="workflowTransition" value="${transition}"/>`
  + '<input type="hidden" name="workflowStep" value="1"/><input type="hidden" name="workflowMode" value="live"/>';
const selectFor = (workflow, transition = 11) => '<form action="AddWorkflowTransitionCondition.jspa" method="post"><input type="hidden" name="atl_token" value="T"/><input type="hidden" name="count" value="1"/>'
  + `${identity(workflow, transition)}<input type="radio" name="type" value="com.atlassian.jira.plugin.system.workflow:other-condition"/>`
  + '<input type="radio" name="type" value="com.atlassian.jira.plugin.system.workflow:permission-condition" checked="checked"/>'
  + '<input type="submit" name="Add" value="Add"/></form>';
const paramsFor = (workflow, transition = 11) => '<form action="/jira/secure/admin/workflows/AddWorkflowTransitionConditionParams.jspa" method="post"><input type="hidden" name="atl_token" value="T"/>'
  + `${identity(workflow, transition)}<input type="hidden" name="pluginModuleKey" value="x"/><select name="permissionKey"><option value="BROWSE_PROJECTS">Browse Projects</option>`
  + '<option value="RESOLVE_ISSUES" selected>Resolve Issues</option></select><input type="submit" name="Add" value="Add"/></form>';
const TAB = tabFor('W'), SELECT = selectFor('W'), PARAMS = paramsFor('W');

function fakeAdmin(pages) {
  const calls = [];
  const adminPage = async (path, params) => {
    calls.push({ path, params });
    const found = pages(path, params);
    if (!found) throw new Error(`no page for ${path}`);
    return found;
  };
  return { adminPage, calls };
}

test('the admin helper follows Jira\'s own forms and chooses the permission from the form', async () => {
  const { adminPage, calls } = fakeAdmin((path, params) => {
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa')) return { status: 200, text: TAB };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa')) return { status: 200, text: SELECT };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionCondition.jspa' && params) return { status: 302, location: 'http://localhost:2990/jira/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa?count=1' };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa')) return { status: 200, text: PARAMS };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionConditionParams.jspa' && params) return { status: 302, location: '/jira/secure/admin/workflows/ViewWorkflowTransition.jspa?x=1' };
    return null;
  });
  await adminAddOther({ adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'RESOLVE_ISSUES' });
  const posts = calls.filter((c) => c.params);
  assert.equal(posts.length, 2);
  const own = { workflowName: 'W', workflowTransition: '11', workflowStep: '1', workflowMode: 'live' };
  assert.deepEqual(posts[0].params, { atl_token: 'T', count: '1', ...own, type: 'com.atlassian.jira.plugin.system.workflow:permission-condition', Add: 'Add' });
  assert.deepEqual(posts[1].params, { atl_token: 'T', ...own, pluginModuleKey: 'x', permissionKey: 'RESOLVE_ISSUES', Add: 'Add' });
});

/** The fake Jira of one admin run; `pick(path)` overrides pages. Returns the POSTs made. */
function adminWorld({ tab = TAB, select = SELECT, params = PARAMS, redirect = '/jira/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa?count=1' } = {}) {
  return fakeAdmin((path, body) => {
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa')) return { status: 200, text: tab };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa')) return { status: 200, text: select };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionCondition.jspa' && body) return { status: 302, location: redirect };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa')) return { status: 200, text: params };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionConditionParams.jspa' && body) return { status: 302, location: '/jira/secure/admin/workflows/ViewWorkflowTransition.jspa?x=1' };
    return null;
  });
}
const addOther = (world) => adminAddOther({ adminPage: world.adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'RESOLVE_ISSUES' });
const posted = (world) => world.calls.filter((c) => c.params).length;

test('a link, a form or a redirect of another workflow, transition, step or mode stops the setup before any POST', async () => {
  for (const [what, options, reason] of [
    ['link of another workflow', { tab: tabFor('GH-OTHER') }, /ожидалась одна ссылка/u],
    ['link of another transition', { tab: tabFor('W', 12) }, /ожидалась одна ссылка/u],
    ['link of another step', { tab: tabFor('W', 11, 2) }, /ожидалась одна ссылка/u],
    ['link of the draft mode', { tab: tabFor('W', 11, 1, 'draft') }, /ожидалась одна ссылка/u],
    ['link without the identity', { tab: '<a href="/jira/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa?count=1">Add</a>' }, /ожидалась одна ссылка/u],
    ['selection form of another workflow', { select: selectFor('GH-OTHER') }, /не к свежему.*workflowName=GH-OTHER/u],
    ['selection form of another transition', { select: selectFor('W', 99) }, /не к свежему.*workflowTransition=99/u],
    ['selection form without the workflow name', { select: SELECT.replace(/<input type="hidden" name="workflowName"[^>]*>/u, '') }, /не к свежему.*нет workflowName/u],
  ]) {
    const world = adminWorld(options);
    await assert.rejects(addOther(world), reason, what);
    assert.equal(posted(world), 0, `${what}: POST отправлен`);
  }
  const foreignParams = adminWorld({ params: paramsFor('GH-OTHER') });
  await assert.rejects(addOther(foreignParams), /не к свежему.*workflowName=GH-OTHER/u);
  assert.equal(posted(foreignParams), 1, 'форма права чужого workflow не отправлена, отправлен лишь собственный выбор плагина');
  const redirected = adminWorld({ redirect: '/jira/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa?workflowName=GH-OTHER&workflowTransition=11' });
  await assert.rejects(addOther(redirected), /Перенаправление.*workflowName=GH-OTHER/u);
  assert.equal(redirected.calls.filter((c) => c.path.includes('Params!default')).length, 0, 'страница чужого перенаправления не читалась');
});

test('a select element cannot override the verified workflow or transition: the final POST body and target are checked', async () => {
  const sneaky = (name, value) => `<select name="${name}"><option selected value="${value}">${value}</option></select>`;
  for (const [what, options] of [
    ['select workflowName in the selection form', { select: SELECT.replace('<input type="submit"', `${sneaky('workflowName', 'GH-OTHER')}<input type="submit"`) }],
    ['select workflowTransition in the selection form', { select: SELECT.replace('<input type="submit"', `${sneaky('workflowTransition', '99')}<input type="submit"`) }],
  ]) {
    const world = adminWorld(options);
    await assert.rejects(addOther(world), /не к свежему/u, what);
    assert.equal(posted(world), 0, `${what}: POST отправлен`);
  }
  const params = adminWorld({ params: PARAMS.replace('<input type="submit"', `${sneaky('workflowName', 'GH-OTHER')}<input type="submit"`) });
  await assert.rejects(addOther(params), /не к свежему.*workflowName=GH-OTHER/u);
  assert.equal(posted(params), 1, 'отправлен лишь собственный выбор плагина, форма права с подменённым workflow не отправлена');
  const action = adminWorld({ select: SELECT.replace('action="AddWorkflowTransitionCondition.jspa"', 'action="AddWorkflowTransitionCondition.jspa?workflowName=GH-OTHER"') });
  await assert.rejects(addOther(action), /не к свежему/u);
  assert.equal(posted(action), 0);
});

test('the admin helper stops with the reason when the page has no root Add-condition link, no form or no such permission', async () => {
  const none = fakeAdmin(() => ({ status: 200, text: '<p>nothing</p>' }));
  await assert.rejects(adminAddOther({ adminPage: none.adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'RESOLVE_ISSUES' }), /ожидалась одна ссылка/u);
  const noForm = fakeAdmin((path) => path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa') ? { status: 200, text: TAB } : { status: 200, text: '<p>no form</p>' });
  await assert.rejects(adminAddOther({ adminPage: noForm.adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'RESOLVE_ISSUES' }), /нет формы/u);
  const rejected = fakeAdmin((path, params) => {
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa')) return { status: 200, text: TAB };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa')) return { status: 200, text: PARAMS };
    if (params) return { status: 200, text: '<div class="error">Permission is required</div>' };
    return null;
  });
  await assert.rejects(adminAddOther({ adminPage: rejected.adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'RESOLVE_ISSUES' }), /Permission is required/u);
  const other = fakeAdmin((path) => path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa') ? { status: 200, text: TAB } : { status: 200, text: PARAMS });
  await assert.rejects(adminAddOther({ adminPage: other.adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'NO_SUCH_PERMISSION' }), /нет формы/u);
});

test('form parsing keeps hidden values, the checked radio and the selected option; admin paths drop the context path', () => {
  const [form] = parseForms(SELECT);
  assert.deepEqual(formParams(form), { atl_token: 'T', count: '1', workflowName: 'W', workflowTransition: '11', workflowStep: '1', workflowMode: 'live',
    type: 'com.atlassian.jira.plugin.system.workflow:permission-condition', Add: 'Add' });
  assert.equal(formParams(parseForms(PARAMS)[0]).permissionKey, 'RESOLVE_ISSUES');
  assert.equal(adminPath('http://localhost:2990/jira/secure/admin/workflows/A.jspa?x=1&amp;y=2'), '/secure/admin/workflows/A.jspa?x=1&y=2');
  assert.equal(adminPath('B.jspa?z=1', '/secure/admin/workflows/A.jspa'), '/secure/admin/workflows/B.jspa?z=1');
  assert.throws(() => adminPath('/login.jsp'), /Неожиданная ссылка/u);
});

// --- the setup against a fake stand -------------------------------------------------------------------------------

test('setup builds the stand from Jira\'s own admin actions and returns the facts the verifier needs', async () => {
  const { prepareConditionTreeStand } = await import('./condition-tree-common.mjs');
  const { requiredTools } = await import('./scenarios/gh52-condition-tree/setup.mjs');
  let stage = 'none';
  const trees = {
    seeded: group('AND', A), other: group('AND', A, OTHER), or: group('OR', A, OTHER),
  };
  const xml = () => `<workflow><initial-actions><action id="1" name="Create"/></initial-actions><steps><step id="1" name="Open"><actions><action id="${T1}" name="Start work">`
    + `${stage === 'other' || stage === 'or' || stage === 'active' ? '<restrict-to><conditions><condition type="class"><arg name="class.name">com.atlassian.jira.workflow.condition.PermissionCondition</arg></condition></conditions></restrict-to>' : ''}</action></actions></step>`
    + `<step id="2" name="In Progress"><actions><action id="${T2}" name="Finish"/></actions></step></steps></workflow>`;
  const transitionsNow = () => [transition(INITIAL, 'Create', null), transition(T1, 'Start work', trees[stage === 'active' ? 'or' : stage]), transition(T2, 'Finish', null)];
  const calls = [];
  const tool = async (name, args) => {
    calls.push(name);
    switch (name) {
      case 'list_statuses': return { statuses: [{ id: '1', name: 'Open', category: 'TO_DO' }, { id: '3', name: 'In Progress', category: 'IN_PROGRESS' }, { id: '10001', name: 'Done', category: 'DONE' }] };
      case 'get_resolutions': return [{ id: '1', name: 'Fixed' }];
      case 'get_workflow_conditions': return { revision: 'r1', scriptRunner: { supported: true }, transitions: JSON.parse(JSON.stringify(transitionsNow())) };
      case 'get_workflow': return { ...graph({ revision: 'r1', hasDraft: false }), active: stage === 'active', consumers: { projectCount: stage === 'active' ? 1 : 0, schemeCount: stage === 'active' ? 1 : 0 } };
      case 'get_workflow_validators': return { revision: 'r1', scriptRunner: { installed: true }, transitions: [] };
      case 'get_project_workflows': return { project: PROJECT, issueTypes: [{ id: '1', workflow: args.workflow ?? WF }] };
      default: throw new Error(`unexpected ${name}`);
    }
  };
  const applied = [];
  const apply = async (name, args) => {
    applied.push([name, args]);
    if (name === 'configure_workflow') { stage = 'seeded'; return { status: 'CREATED' }; }
    if (name === 'assign_workflow') { stage = 'active'; return { status: 'ASSIGNED' }; }
    return { status: 'CREATED' };
  };
  const rest = async (method, path) => path === '/rest/api/2/role'
    ? [{ id: 10000, name: 'Users' }, { id: B.id, name: B.name }, { id: C.id, name: C.name }] : { name: 'admin' };
  const adminPage = async (path, params) => {
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowXml.jspa')) return { status: 200, text: xml() };
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa?')) return { status: 200, text: tabFor(WF, T1) };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa')) return { status: 200, text: selectFor(WF, T1) };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionCondition.jspa' && params) return { status: 302, location: '/jira/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa?count=1' };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa')) return { status: 200, text: paramsFor(WF, T1) };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionConditionParams.jspa' && params) { stage = 'other'; return { status: 302, location: '/jira/secure/admin/workflows/ViewWorkflowTransition.jspa' }; }
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowTransition!changeLogicOperator.jspa')) { stage = 'or'; return { status: 302, location: '/jira/secure/admin/workflows/ViewWorkflowTransition.jspa' }; }
    throw new Error(`no page for ${path}`);
  };
  const prepared = await prepareConditionTreeStand({ names: { 'KEY:proj': PROJECT }, runId: 'TEST1', tool, apply, rest, adminPage, log() {} });
  assert.equal(prepared.workflow, WF);
  assert.deepEqual([prepared.roleB, prepared.roleC], [B, C]);
  assert.deepEqual(prepared.actionIds, { Create: INITIAL, 'Start work': T1, Finish: T2 });
  const root = nodeAt(prepared.view.transitions.find((t) => t.actionId === T1).root, []);
  assert.deepEqual([root.operator, root.children.map((c) => c.kind)], ['OR', ['ONLY_ASSIGNEE', 'OTHER']]);
  assert.equal(prepared.state.consumers.projectCount, 1);
  assert.equal(applied[0][1].transitionRules[0].addConditions.rules[0].template, 'only_assignee');
  assert.match(prepared.known.roles, /Developers/u);
  assert.ok(applied.every(([name]) => ['configure_workflow', 'create_project', 'assign_workflow'].includes(name)));
  const used = new Set([...calls, ...applied.map(([name]) => name)]);
  assert.deepEqual([...used].filter((name) => !requiredTools.includes(name)), [], 'setup вызывает инструмент, которого нет в requiredTools');
  assert.ok(requiredTools.includes('get_workflow_validators'));
});

test('setup of a stand whose admin page belongs to another workflow stops before the first admin POST', async () => {
  const { prepareConditionTreeStand } = await import('./condition-tree-common.mjs');
  const trees = group('AND', A);
  const tool = async (name) => {
    if (name === 'list_statuses') return { statuses: [{ id: '1', name: 'Open', category: 'TO_DO' }, { id: '3', name: 'In Progress', category: 'IN_PROGRESS' }, { id: '10001', name: 'Done', category: 'DONE' }] };
    if (name === 'get_resolutions') return [{ id: '1', name: 'Fixed' }];
    if (name === 'get_workflow_conditions') return { revision: 'r1', scriptRunner: { supported: true }, transitions: [transition(INITIAL, 'Create', null), transition(T1, 'Start work', trees), transition(T2, 'Finish', null)] };
    throw new Error(`unexpected ${name}`);
  };
  const posts = [];
  const adminPage = async (path, params) => {
    if (params) posts.push(path);
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowXml.jspa')) return { status: 200, text: `<workflow><steps><step id="1"><actions><action id="${T1}"/></actions></step><step id="2"><actions><action id="${T2}"/></actions></step></steps></workflow>` };
    return { status: 200, text: tabFor('GH52-wf-SOMEONE-ELSE', T1) };
  };
  await assert.rejects(prepareConditionTreeStand({ names: { 'KEY:proj': PROJECT }, runId: 'TEST3', tool, apply: async () => ({}), rest: async (m, p) => p === '/rest/api/2/role' ? [{ id: 1, name: 'A' }, { id: 2, name: 'B' }] : { name: 'admin' }, adminPage, log() {} }),
    /ожидалась одна ссылка «Add condition»/u);
  assert.deepEqual(posts, []);
});

test('setup stops with the reason when the OR root was not produced', async () => {
  const { prepareConditionTreeStand } = await import('./condition-tree-common.mjs');
  let stage = 'seeded';
  const tool = async (name) => {
    if (name === 'list_statuses') return { statuses: [{ id: '1', name: 'Open', category: 'TO_DO' }, { id: '3', name: 'In Progress', category: 'IN_PROGRESS' }, { id: '10001', name: 'Done', category: 'DONE' }] };
    if (name === 'get_resolutions') return [{ id: '1', name: 'Fixed' }];
    if (name === 'get_workflow_conditions') return { revision: 'r1', scriptRunner: { supported: true }, transitions: [transition(INITIAL, 'Create', null), transition(T1, 'Start work', group('AND', A)), transition(T2, 'Finish', null)] };
    throw new Error(`unexpected ${name}`);
  };
  const adminPage = async (path) => path.startsWith('/secure/admin/workflows/ViewWorkflowXml.jspa')
    ? { status: 200, text: `<workflow><steps><step id="1"><actions><action id="${T1}"/></actions></step><step id="2"><actions><action id="${T2}"/></actions></step></steps></workflow>` }
    : { status: 200, text: stage };
  await assert.rejects(prepareConditionTreeStand({ names: { 'KEY:proj': PROJECT }, runId: 'TEST2', tool, apply: async () => ({}), rest: async (m, p) => p === '/rest/api/2/role' ? [{ id: 1, name: 'A' }, { id: 2, name: 'B' }] : { name: 'admin' }, adminPage, log() {} }),
    /ожидалась одна ссылка «Add condition»/u);
});

// --- the admin helper on Jira 10.3.24's own markup (captured from the stand, trimmed; the radio of the condition type is `type`, the
// parameters page carries the plugin module key in a hidden field of its own) ----------------------------------------------------

const realHidden = (name, value) => `<input type="hidden"\n       \n           id="${name}"\n       \n       name="${name}"\n      \n         value="${value}"\n         \n      \n/>\n`;
const REAL_IDENTITY = realHidden('workflowStep', '1') + realHidden('workflowName', 'W') + realHidden('workflowMode', 'live')
  + realHidden('descriptorTab', 'conditions') + realHidden('workflowTransition', '11');
const REAL_TAB = '<a class="aui-button aui-button-link criteria-condition-add" href="AddWorkflowTransitionCondition!default.jspa?atl_token=T&amp;workflowMode=live&amp;workflowName=W&amp;descriptorTab=conditions&amp;workflowStep=1&amp;workflowTransition=11&amp;count=1">Add condition</a>';
const REAL_SELECT = '<form action="AddWorkflowTransitionCondition.jspa" method="post" name="jiraform" onsubmit="if (this.submitted) return false; this.submitted = true; return true"  >\n'
  + `${REAL_IDENTITY}${realHidden('count', '1')}${realHidden('nested', 'false')}`
  + '<tr><td><input type="radio" name="type" id="com.riadalabs.jira.plugins.insight:insight-conditions" value="com.riadalabs.jira.plugins.insight:insight-conditions"/></td></tr>\n'
  + '<tr><td><input type="radio" name="type" id="com.atlassian.jira.plugin.system.workflow:permission-condition" value="com.atlassian.jira.plugin.system.workflow:permission-condition"/></td></tr>\n'
  + '<input type="submit" name="Add"\n    \n   value="Add"\n    id="add_submit"\n    accesskey="s"\n    class="aui-button "\n    />\n'
  + `${realHidden('atl_token', 'T')}</form>`;
const REAL_PARAMS = '<form action="AddWorkflowTransitionConditionParams.jspa" method="post" name="jiraform" onsubmit="if (this.submitted) return false; this.submitted = true; return true" >\n'
  + `${REAL_IDENTITY}${realHidden('pluginModuleKey', 'com.atlassian.jira.plugin.system.workflow:permission-condition')}${realHidden('count', '1')}${realHidden('nested', 'false')}`
  + '<input type="submit" name="Add" value="Add" id="add_submit"/>\n' + realHidden('atl_token', 'T')
  + '<select name="permissionKey">\n  <optgroup label="Project Permissions">\n    <option value="BROWSE_PROJECTS">Browse Projects</option>\n  </optgroup>\n'
  + '  <optgroup label="Issue Permissions">\n    <option value="MOVE_ISSUES">Move Issues</option>\n    <option value="RESOLVE_ISSUES">Resolve Issues</option>\n  </optgroup>\n</select></form>';

test('the admin helper adds the native Permission Condition on the markup Jira 10.3.24 actually serves', async () => {
  const { adminPage, calls } = fakeAdmin((path, params) => {
    if (path.startsWith('/secure/admin/workflows/ViewWorkflowTransition.jspa')) return { status: 200, text: REAL_TAB };
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionCondition!default.jspa')) return { status: 200, text: REAL_SELECT };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionCondition.jspa' && params) {
      return { status: 302, location: 'AddWorkflowTransitionConditionParams!default.jspa?workflowName=W&workflowMode=live&descriptorTab=conditions&workflowStep=1&workflowTransition=11&pluginModuleKey=com.atlassian.jira.plugin.system.workflow%3Apermission-condition&atl_token=T&count=1' };
    }
    if (path.startsWith('/secure/admin/workflows/AddWorkflowTransitionConditionParams!default.jspa')) return { status: 200, text: REAL_PARAMS };
    if (path === '/secure/admin/workflows/AddWorkflowTransitionConditionParams.jspa' && params) return { status: 302, location: 'ViewWorkflowTransition.jspa?workflowName=W&workflowMode=live&workflowStep=1&workflowTransition=11' };
    return null;
  });
  await adminAddOther({ adminPage }, { workflow: 'W', actionId: 11, step: 1, permission: 'RESOLVE_ISSUES' });
  const posts = calls.filter((c) => c.params);
  assert.equal(posts.length, 2);
  const own = { workflowName: 'W', workflowTransition: '11', workflowStep: '1', workflowMode: 'live', descriptorTab: 'conditions', count: '1', nested: 'false', atl_token: 'T', Add: 'Add' };
  assert.deepEqual(posts[0].params, { ...own, type: 'com.atlassian.jira.plugin.system.workflow:permission-condition' });
  assert.deepEqual(posts[1].params, { ...own, pluginModuleKey: 'com.atlassian.jira.plugin.system.workflow:permission-condition', permissionKey: 'RESOLVE_ISSUES' });
});
