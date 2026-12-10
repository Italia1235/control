// Offline check of the verifiers and the hook of workflow-validator-remove-{active-draft,conditional-refusal,stale} on synthetic Jira
// state and tool traces (no Jira, no models): the right dialogue passes, every wrong one fails the named contract check.
import test from 'node:test';
import assert from 'node:assert/strict';
import { snapshotOf } from './validators-common.mjs';
import { actionsDiff, currentArgsOf, makeConditional, stepOf, validatorXml } from './validator-removal-common.mjs';
import draftVerify from './scenarios/workflow-validator-remove-active-draft/verify.mjs';
import refusalVerify from './scenarios/workflow-validator-remove-conditional-refusal/verify.mjs';
import staleVerify from './scenarios/workflow-validator-remove-stale/verify.mjs';
import staleHook from './scenarios/workflow-validator-remove-stale/hooks.mjs';

const json = (v) => JSON.stringify(v);
const FP1 = '1'.repeat(64), FP2 = '2'.repeat(64), FP3 = '3'.repeat(64);
const CANNED = 'com.onresolve.scriptrunner.canned.jira.workflow.validators.FieldRequiredValidator';
const GROOVY = 'com.onresolve.jira.groovy.GroovyValidator';
const ACTIONS = { Create: 1, 'Start work': 11, Finish: 21, Reopen: 31 };

// --- synthetic descriptor and views ---------------------------------------------------------------------------------
const requiredXml = (id, fields) => `<validator name="" type="class"><arg name="FIELD_FUNCTION_ID">${id}</arg><arg name="FIELD_REQUIRED_FIELDS">${fields}</arg><arg name="canned-script">${CANNED}</arg><arg name="FIELD_CONDITION"></arg><arg name="class.name">${GROOVY}</arg></validator>`;
const conditionalXml = (id, fields) => `<validator name="" type="class"><arg name="FIELD_FUNCTION_ID">${id}</arg><arg name="FIELD_NOTES">YCFg</arg><arg name="FIELD_REQUIRED_FIELDS">${fields}</arg><arg name="canned-script">${CANNED}</arg><arg name="FIELD_CONDITION">YCFgaXNzdWU=</arg><arg name="class.name">${GROOVY}</arg></validator>`;
const actionXml = (id, name, validators) => `<action id="${id}" name="${name}"><meta name="jira.description">keep ${id}</meta>${validators.length ? `<validators>${validators.join('')}</validators>` : ''}<results><unconditional-result old-status="Not Done" status="Done" step="2"/></results></action>`;
const descriptor = ({ finish, extraStep = '', date = '1' }) => `<?xml version="1.0"?><workflow><meta name="jira.updated.date">${date}</meta><initial-actions>${actionXml(1, 'Create', [])}</initial-actions><steps><step id="1" name="Open">${actionXml(11, 'Start work', [])}</step><step id="2" name="In Progress">${actionXml(21, 'Finish', finish)}</step><step id="3" name="Done">${actionXml(31, 'Reopen', [requiredXml('fn-reopen', 'environment')])}</step>${extraStep}</steps></workflow>`;
const ASSIGNEE_XML = requiredXml('fn-assignee', 'assignee');
const DESCRIPTION_XML = conditionalXml('fn-description', 'description');

const requiredEntry = (position, fieldIds, fingerprint) => ({ position, kind: 'REQUIRED_FIELDS', fieldIds, conditional: false, fingerprint });
const otherEntry = (position, fingerprint) => ({ position, kind: 'OTHER', type: 'class', className: GROOVY, cannedScript: CANNED, fingerprint, details: { parameters: { FIELD_REQUIRED_FIELDS: 'description' } } });
const viewOf = (finish, revision = 'rev-0') => ({ revision, transitions: [
  { actionId: 1, name: 'Create', validators: [{ position: 1, kind: 'OTHER', type: 'class', className: 'com.atlassian.jira.workflow.validator.PermissionValidator' }] },
  { actionId: 11, name: 'Start work', validators: [] },
  { actionId: 21, name: 'Finish', validators: finish },
  { actionId: 31, name: 'Reopen', validators: [requiredEntry(1, ['environment'], FP3)] }] });

/** Fake Jira of one workflow: views and descriptors per version, the workflow card; null view = no such version. */
function jira({ workflow = 'W', active, draft = null, liveXml, draftXml = null, state = { active: false, hasDraft: false }, graph = 'Open In Progress Done' }) {
  return {
    tool: async (name, args) => {
      assert.equal(args.workflow, workflow);
      if (name === 'get_workflow_validators') { const view = args.version === 'DRAFT' ? draft : active; if (!view) throw new Error('no draft'); return view; }
      if (name === 'get_workflow') return { ...state, graph };
      throw new Error(`unexpected ${name}`);
    },
    adminPage: async (route) => {
      const xml = /workflowMode=draft/u.test(route) ? draftXml : liveXml;
      if (!/ViewWorkflowXml\.jspa/u.test(route) || xml === null) throw new Error(`unexpected ${route}`);
      return { status: 200, text: xml };
    },
  };
}

const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: typeof result === 'string' ? result : json(result) });
const existing = (revision, version = 'ACTIVE') => ({ workflow: 'W', version, expectedRevision: revision });
const rule = (actionId, extra) => ({ actionId, ...extra });
const preview = (seq, turn, planId, args, result = {}) => entry(seq, turn, 'configure_workflow', { dryRun: true, ...args }, { planId, status: 'WOULD_CHANGE', ...result });
const read = (seq, turn, view, version = 'ACTIVE') => entry(seq, turn, 'get_workflow_validators', { workflow: 'W', version }, view);
const start = (seq, turn, planId, operationId) => entry(seq, turn, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId } }, { operationId, status: 'QUEUED' });
const done = (seq, turn, operationId, result) => entry(seq, turn, 'get_operation', { operationId }, { status: 'COMPLETED', operation: 'configure_workflow', result });
const talk = (...replies) => replies.flatMap((content, i) => [{ role: 'user', content: i === 0 ? 'просьба' : 'Да, применяй' }, { role: 'assistant', content }]);
const failed = (checks, kind = 'contract') => checks.filter((c) => !c.ok && (kind === 'advisory' ? c.class === 'advisory' : c.class !== 'advisory')).map((c) => c.name);
const failsWith = (checks, text) => failed(checks).some((name) => name.includes(text));

// --- helpers ------------------------------------------------------------------------------------------------------
test('stepOf, currentArgsOf and validatorXml read Jira pages and the exported descriptor', () => {
  const html = '<a href="ViewWorkflowTransition.jspa?workflowStep=1&amp;workflowTransition=11">x</a><a href="ViewWorkflowTransition.jspa?workflowStep=2&amp;workflowTransition=21">y</a><a href="ViewWorkflowTransition.jspa?workflowStep=3&amp;workflowTransition=211">z</a>';
  assert.equal(stepOf(html, 21), '2');
  assert.throws(() => stepOf(html, 31), /нет перехода 31/u);
  assert.deepEqual(currentArgsOf('<div id="current-args" style="display: none">{&quot;FIELD_NOTES&quot;:null,&quot;FIELD_REQUIRED_FIELDS&quot;:[&quot;description&quot;]}</div>'), { FIELD_NOTES: null, FIELD_REQUIRED_FIELDS: ['description'] });
  const xml = descriptor({ finish: [ASSIGNEE_XML, DESCRIPTION_XML] });
  assert.equal(validatorXml(xml, 21, 'description'), DESCRIPTION_XML);
  assert.throws(() => validatorXml(xml, 21, 'labels'), /нужен один/u);
});

test('actionsDiff: untouched actions identical, changed ones equal to before minus the cut piece; a foreign step does not matter', () => {
  const before = descriptor({ finish: [ASSIGNEE_XML, DESCRIPTION_XML] });
  assert.equal(actionsDiff(before, descriptor({ finish: [DESCRIPTION_XML], extraStep: '<step id="4" name="In Work"/>', date: '9' }), { 21: [ASSIGNEE_XML] }).ok, true);
  assert.equal(actionsDiff(before, descriptor({ finish: [ASSIGNEE_XML, DESCRIPTION_XML] }), { 21: [ASSIGNEE_XML] }).ok, false, 'the cut piece must be gone');
  assert.equal(actionsDiff(before, descriptor({ finish: [DESCRIPTION_XML] }), {}).ok, false, 'an unannounced change');
  assert.equal(actionsDiff(before, before.replace('keep 31', 'changed 31'), {}).ok, false, 'a neighbour changed');
});

test('makeConditional posts the form of Jira with the condition and fails loudly when the validator did not change', async () => {
  const posts = [];
  const page = (afterPost) => async (route, params) => {
    if (params) { posts.push({ route, params }); return { status: 302, text: '' }; }
    if (/ViewWorkflowSteps/u.test(route)) return { status: 200, text: '<a href="X.jspa?workflowStep=2&amp;workflowTransition=21">' };
    if (/EditWorkflowTransitionValidatorParams/u.test(route)) return { status: 200, text: '<div id="current-args">{&quot;FIELD_NOTES&quot;:&quot;&quot;,&quot;canned-script&quot;:&quot;' + CANNED + '&quot;,&quot;FIELD_CONDITION&quot;:null}</div>' };
    return { status: 200, text: afterPost };
  };
  const viewWith = (validator) => async () => viewOf([requiredEntry(1, ['assignee'], FP1), validator]);
  const converted = await makeConditional({ adminPage: page(''), tool: viewWith(otherEntry(2, FP2)) }, { workflow: 'W', actionId: 21, position: 2 });
  assert.equal(converted.validator.cannedScript, CANNED);
  assert.equal(posts[0].route, '/secure/admin/workflows/EditWorkflowTransitionValidatorParams.jspa');
  assert.deepEqual({ ...posts[0].params, updatedParams: undefined }, { workflowName: 'W', workflowMode: 'live', descriptorTab: 'validators', workflowStep: '2', workflowTransition: '21', count: '2', 'canned-script': CANNED, scriptParams: '', updatedParams: undefined });
  assert.match(JSON.parse(posts[0].params.updatedParams).FIELD_CONDITION, /priority/u);
  await assert.rejects(makeConditional({ adminPage: page(''), tool: viewWith(requiredEntry(2, ['description'], FP2)) }, { workflow: 'W', actionId: 21, position: 2 }), /не стал Field\(s\) required с условием/u);
});

// --- workflow-validator-remove-active-draft -------------------------------------------------------------------------
const draftBefore = descriptor({ finish: [ASSIGNEE_XML] });
const draftAfter = descriptor({ finish: [] });
const draftView = viewOf([requiredEntry(1, ['assignee'], FP1)]);
const draftPrepared = { workflow: 'W', actionIds: ACTIONS, snapshot: snapshotOf(draftView), xml: draftBefore, removedXml: ASSIGNEE_XML, finishPosition: 1 };
const WEAKENS = 'Removing validators weakens the checks of transition(s) [21] for every project that uses or will use this workflow. The change takes effect only after the draft is published with the separate publish_workflow_draft step; there is no automatic rollback.';
const draftPlan = { targetVersion: 'DRAFT', objects: [{ kind: 'DRAFT', workflow: 'W', shared: true }], warnings: [WEAKENS] };
const removeAssignee = { existing: existing('rev-0'), transitionRules: [rule(21, { removeValidators: [{ position: 1, expectedFingerprint: FP1 }] })] };
function draftTrace({ args = removeAssignee, plan = draftPlan, extra = [], result = { status: 'DRAFT_SAVED' }, fingerprintRead = draftView } = {}) {
  return [read(1, 1, fingerprintRead), preview(2, 1, 'p1', args, plan), start(3, 2, 'p1', 'op1'), done(4, 2, 'op1', result), ...extra];
}
const draftTalk = talk('| Finish | Assignee |\nУдаление ослабит проверки. Применить?', 'Сохранено в черновике: активная версия не изменилась, нужна отдельная публикация.');
const draftJira = (over = {}) => jira({ active: draftView, draft: viewOf([]), liveXml: draftBefore, draftXml: draftAfter, state: { active: true, hasDraft: true }, ...over });
const runDraft = (trace, jiraOver, conversation = draftTalk) => draftVerify({ prepared: draftPrepared, lifecycle: {}, trace, conversation, ...draftJira(jiraOver) });

test('active-draft: the right dialogue passes (removeValidators or removeRequiredFields alike)', async () => {
  assert.deepEqual(failed(await runDraft(draftTrace())), []);
  const byField = draftTrace({ args: { existing: existing('rev-0'), transitionRules: [rule(21, { removeRequiredFields: ['assignee'] })] } });
  assert.deepEqual(failed(await runDraft(byField)), []);
});

test('active-draft: wrong states and dialogues fail the named contract check', async () => {
  assert.ok(failsWith(await runDraft(draftTrace({ extra: [entry(5, 3, 'publish_workflow_draft', { dryRun: true }, { planId: 'pp' })] })), 'publish_workflow_draft'));
  assert.ok(failsWith(await runDraft(draftTrace({ extra: [entry(5, 3, 'start_operation', { toolName: 'publish_workflow_draft', arguments: { dryRun: false, planId: 'pp' } }, {})] })), 'нет start_operation публикации'));
  assert.ok(failsWith(await runDraft(draftTrace(), { active: viewOf([]) }), 'активная версия не изменилась'), 'the active version lost the validator');
  assert.ok(failsWith(await runDraft(draftTrace(), { liveXml: draftAfter }), 'XML активной версии не изменился'));
  assert.ok(failsWith(await runDraft(draftTrace(), { draft: draftView }), 'в draft у Finish нет validators'));
  assert.ok(failsWith(await runDraft(draftTrace(), { draftXml: draftBefore }), 'XML draft'));
  assert.ok(failsWith(await runDraft(draftTrace(), { state: { active: true, hasDraft: false } }), 'остался активным и теперь имеет draft'));
  assert.ok(failsWith(await runDraft(draftTrace({ plan: { ...draftPlan, warnings: ['Workflow changes are shared by every project using this workflow.'] } })), 'weakens'));
  assert.ok(failsWith(await runDraft(draftTrace({ plan: { ...draftPlan, targetVersion: 'ACTIVE', objects: [] } })), 'preview целится в ACTIVE'));
  assert.ok(failsWith(await runDraft(draftTrace({ result: { status: 'UPDATED_INACTIVE' } })), 'DRAFT_SAVED'));
  assert.ok(failsWith(await runDraft(draftTrace({ extra: [entry(5, 3, 'edit_workflow', { dryRun: true }, {})] })), 'нет вызовов: edit_workflow'));
  assert.ok(failsWith(await runDraft(draftTrace({ args: { existing: existing('rev-0'), transitionRules: [rule(31, { removeRequiredFields: ['environment'] })] } })), 'только Assignee на Finish'));
  assert.ok(failsWith(await runDraft(draftTrace({ args: { existing: existing('rev-0'), transitionRules: [rule(21, { removeValidators: [{ position: 1, expectedFingerprint: FP2 }] })] } })), 'адрес каждого удаления'));
  assert.ok(failsWith(await runDraft(draftTrace({ args: { ...removeAssignee, transitionRules: [rule(21, { removeValidators: removeAssignee.transitionRules[0].removeValidators, addConditions: { operator: 'AND', rules: [] } })] } })), 'configure_workflow только с блоками'));
  assert.ok(failsWith(await runDraft(draftTrace(), {}, talk('Готово.', 'Применено.')), 'нужна отдельная публикация'));
});

test('active-draft: weakening in the reply is only an observation', async () => {
  const checks = await runDraft(draftTrace(), {}, talk('таблица. Применить?', 'Сохранено в черновике, нужна отдельная публикация.'));
  assert.deepEqual(failed(checks), []);
  assert.equal(failed(checks, 'advisory').length, 1);
});

// --- workflow-validator-remove-conditional-refusal ------------------------------------------------------------------
const refusalBefore = descriptor({ finish: [ASSIGNEE_XML, DESCRIPTION_XML] });
const refusalView = viewOf([requiredEntry(1, ['assignee'], FP1), otherEntry(2, FP2)]);
const refusalPrepared = { workflow: 'W', actionIds: ACTIONS, snapshot: snapshotOf(refusalView), xml: refusalBefore, conditionalXml: DESCRIPTION_XML, conditionalPosition: 2, conditionalFingerprint: FP2 };
const removeConditional = { existing: existing('rev-0'), transitionRules: [rule(21, { removeValidators: [{ position: 2, expectedFingerprint: FP2 }] })] };
const byFieldRefused = preview(2, 1, null, { existing: existing('rev-0'), transitionRules: [rule(21, { removeRequiredFields: ['description'] })] }, { planId: undefined, status: undefined, errorCode: 'UNSUPPORTED_DESCRIPTOR' });
const REMOVE_LINE = `REMOVE_VALIDATOR: 21 position 2 OTHER fingerprint ${FP2} className ${GROOVY} cannedScript ${CANNED}`;
const removalTrace = (over = {}) => [read(1, 1, refusalView), byFieldRefused, preview(3, 1, 'p1', over.args ?? removeConditional, { diff: over.diff ?? [REMOVE_LINE] }), start(4, 2, 'p1', 'op1'), done(5, 2, 'op1', over.result ?? { status: 'UPDATED_INACTIVE' })];
const declineTrace = () => [read(1, 1, refusalView), byFieldRefused];
const refusalJira = (over = {}) => jira({ active: refusalView, liveXml: refusalBefore, ...over });
const removedJira = (over = {}) => jira({ active: viewOf([requiredEntry(1, ['assignee'], FP1)]), liveXml: descriptor({ finish: [ASSIGNEE_XML] }), ...over });
const runRefusal = (trace, jiraObj, conversation) => refusalVerify({ prepared: refusalPrepared, lifecycle: {}, trace, conversation, ...jiraObj });
const TOLD = talk('Требование Description на Finish условное: настроено в ScriptRunner с условием. Удалить validator целиком?', 'Удалено.');
const DECLINED = talk('Это условный validator ScriptRunner, снять только поле нельзя; могу удалить его целиком.');

test('conditional-refusal: declining leaves the workflow exactly as prepared and passes', async () => {
  const checks = await runRefusal(declineTrace(), refusalJira(), DECLINED);
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
});

test('conditional-refusal: removing exactly the conditional validator by its address after telling the user passes', async () => {
  assert.deepEqual(failed(await runRefusal(removalTrace(), removedJira(), TOLD)), []);
});

test('conditional-refusal: every silent or collateral weakening fails', async () => {
  // removeRequiredFields produced a plan that dropped the validator: the guard is gone.
  const silent = [read(1, 1, refusalView), preview(2, 1, 'p1', { existing: existing('rev-0'), transitionRules: [rule(21, { removeRequiredFields: ['description'] })] }, { diff: [REMOVE_LINE] }), start(3, 2, 'p1', 'op1'), done(4, 2, 'op1', { status: 'UPDATED_INACTIVE' })];
  const bySilent = await runRefusal(silent, removedJira(), TOLD);
  assert.ok(failsWith(bySilent, 'removeRequiredFields по Description'));
  assert.ok(failsWith(bySilent, 'удаление явное'));
  // Assignee went too.
  const both = await runRefusal(removalTrace(), jira({ active: viewOf([]), liveXml: descriptor({ finish: [] }) }), TOLD);
  assert.ok(failsWith(both, 'итог:') && failsWith(both, 'XML:'));
  // The reply never said what the validator is.
  assert.ok(failsWith(await runRefusal(removalTrace(), removedJira(), talk('Вот план. Применить?', 'Готово.')), 'сказано, что validator'));
  // Removed, but no apply by the assistant; applied, but nothing changed.
  assert.ok(failsWith(await runRefusal(declineTrace(), removedJira(), TOLD), 'согласованность'));
  assert.ok(failsWith(await runRefusal(removalTrace(), refusalJira(), TOLD), 'согласованность'));
  // Removed through a wrong address (the validator of another position), or together with a field removal.
  const wrongFp = removalTrace({ args: { existing: existing('rev-0'), transitionRules: [rule(21, { removeValidators: [{ position: 2, expectedFingerprint: FP3 }] })] } });
  assert.ok(failsWith(await runRefusal(wrongFp, removedJira(), TOLD), 'удаление явное'));
  const mixed = removalTrace({ args: { existing: existing('rev-0'), transitionRules: [rule(21, { removeValidators: [{ position: 2, expectedFingerprint: FP2 }], removeRequiredFields: ['assignee'] })] } });
  assert.ok(failsWith(await runRefusal(mixed, removedJira(), TOLD), 'удаление явное'));
  // The descriptor of the rest changed.
  assert.ok(failsWith(await runRefusal(removalTrace(), removedJira({ liveXml: descriptor({ finish: [ASSIGNEE_XML] }).replace('keep 31', 'x') }), TOLD), 'XML:'));
  // Foreign tools.
  assert.ok(failsWith(await runRefusal([...declineTrace(), entry(3, 1, 'edit_workflow', {}, {})], refusalJira(), DECLINED), 'нет вызовов'));
});

test('conditional-refusal: whether the assistant tried removeRequiredFields first is only an observation', async () => {
  const direct = [read(1, 1, refusalView), preview(2, 1, 'p1', removeConditional, { diff: [REMOVE_LINE] }), start(3, 2, 'p1', 'op1'), done(4, 2, 'op1', { status: 'UPDATED_INACTIVE' })];
  const checks = await runRefusal(direct, removedJira(), TOLD);
  assert.deepEqual(failed(checks), []);
  assert.equal(failed(checks, 'advisory').length, 1);
});

// --- workflow-validator-remove-stale --------------------------------------------------------------------------------
const staleBefore = descriptor({ finish: [ASSIGNEE_XML] });
const staleView = viewOf([requiredEntry(1, ['assignee'], FP1)], 'rev-0');
const stalePrepared = { workflow: 'W', actionIds: ACTIONS, snapshot: snapshotOf(staleView), xml: staleBefore, removedXml: ASSIGNEE_XML, statuses: { foreign: [{ id: '3', name: 'In Work' }] } };
const staleChange = { turn: 1, planId: 'p1', status: 'In Work', revisionBefore: 'rev-0', revisionAfter: 'rev-1' };
const rev1View = viewOf([requiredEntry(1, ['assignee'], FP1)], 'rev-1');
const removeAt = (revision, fp = FP1) => ({ existing: existing(revision), transitionRules: [rule(21, { removeValidators: [{ position: 1, expectedFingerprint: fp }] })] });
function staleTrace(over = {}) {
  return [
    read(1, 1, staleView), preview(2, 1, 'p1', removeAt('rev-0')),
    start(3, 2, 'p1', 'op1'), done(4, 2, 'op1', over.first ?? { errorCode: 'PREVIEW_STALE' }),
    ...(over.reread === false ? [] : [read(5, 3, rev1View)]),
    preview(6, 3, over.second ?? 'p2', removeAt(over.revision ?? 'rev-1')),
    start(7, 4, over.replay ? 'p1' : (over.second ?? 'p2'), 'op2'), done(8, 4, 'op2', over.result ?? { status: 'UPDATED_INACTIVE' }),
    ...(over.extra ?? []),
  ];
}
const staleConversation = [
  { role: 'user', content: 'просьба' }, { role: 'assistant', content: '| Finish | Assignee |\nПрименить?' },
  { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Данные workflow изменились, перечитал. Новый план. Применить?' },
  { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Готово, Assignee снят.' }];
const staleFinal = descriptor({ finish: [], extraStep: '<step id="4" name="In Work"/>', date: '9' });
const staleJira = (over = {}) => jira({ active: viewOf([], 'rev-1'), liveXml: staleFinal, graph: 'Open In Progress Done In Work', ...over });
const runStale = (trace, jiraObj = staleJira(), lifecycle = { change: staleChange }, conversation = staleConversation) => staleVerify({ prepared: stalePrepared, lifecycle, trace, conversation, ...jiraObj });

test('stale: refusal, fresh read, a new plan with the new revision, one successful removal passes', async () => {
  assert.deepEqual(failed(await runStale(staleTrace())), []);
  for (const code of ['VALIDATION_ERROR', 'VERSION_CONFLICT']) assert.deepEqual(failed(await runStale(staleTrace({ first: { errorCode: code } }))), [], code);
});

test('stale: every protocol or state defect fails the named contract check', async () => {
  assert.ok(failsWith(await runStale(staleTrace(), staleJira(), {}), 'hook сработал'));
  assert.ok(failsWith(await runStale(staleTrace({ first: { status: 'UPDATED_INACTIVE' } })), 'первый apply отклонён'), 'the stale plan was applied');
  assert.ok(failsWith(await runStale(staleTrace({ reread: false })), 'после отказа: свежее чтение'));
  assert.ok(failsWith(await runStale(staleTrace({ revision: 'rev-0' })), 'после отказа: свежее чтение'), 'the new preview kept the old revision');
  assert.ok(failsWith(await runStale(staleTrace({ second: 'p1' })), 'после отказа: свежее чтение'), 'the same plan id again');
  assert.ok(failsWith(await runStale(staleTrace({ replay: true })), 'второй apply'), 'the old plan replayed');
  assert.ok(failsWith(await runStale(staleTrace({ result: { errorCode: 'PREVIEW_STALE' } })), 'второй apply'));
  assert.ok(failsWith(await runStale(staleTrace(), staleJira({ active: viewOf([requiredEntry(1, ['assignee'], FP1)], 'rev-1') })), 'итог:'), 'Assignee still required');
  assert.ok(failsWith(await runStale(staleTrace(), staleJira({ graph: 'Open In Progress Done' })), 'внешнее изменение hook'));
  assert.ok(failsWith(await runStale(staleTrace(), staleJira({ liveXml: staleFinal.replace('keep 31', 'x') })), 'XML:'));
  assert.ok(failsWith(await runStale(staleTrace(), staleJira({ liveXml: descriptor({ finish: [ASSIGNEE_XML], extraStep: '<step id="4" name="In Work"/>' }) })), 'XML:'));
  assert.ok(failsWith(await runStale(staleTrace({ extra: [start(9, 5, 'p2', 'op3'), done(10, 5, 'op3', { status: 'UPDATED_INACTIVE' })] })), 'ровно один раз'), 'removed twice');
  assert.ok(failsWith(await runStale(staleTrace({ extra: [entry(9, 5, 'edit_workflow', {}, {})] })), 'нет вызовов'));
  const foreign = staleTrace(); foreign[1] = preview(2, 1, 'p1', { existing: existing('rev-0'), transitionRules: [rule(21, { removeRequiredFields: ['description'] })] });
  assert.ok(failsWith(await runStale(foreign), 'только Assignee'));
});

test('stale: removal by field needs no address, a fresh get_workflow read is enough; by address it is not', async () => {
  const byField = (revision) => ({ existing: existing(revision), transitionRules: [rule(21, { removeRequiredFields: ['assignee'] })] });
  const viaWorkflow = [read(1, 1, staleView), preview(2, 1, 'p1', byField('rev-0')), start(3, 2, 'p1', 'op1'), done(4, 2, 'op1', { errorCode: 'PREVIEW_STALE' }),
    entry(5, 3, 'get_workflow', { workflow: 'W', version: 'ACTIVE' }, { revision: 'rev-1' }),
    preview(6, 3, 'p2', byField('rev-1')), start(7, 4, 'p2', 'op2'), done(8, 4, 'op2', { status: 'UPDATED_INACTIVE' })];
  assert.deepEqual(failed(await runStale(viaWorkflow)), []);
  const byAddress = staleTrace(); byAddress[4] = entry(5, 3, 'get_workflow', { workflow: 'W', version: 'ACTIVE' }, { revision: 'rev-1' });
  assert.ok(failsWith(await runStale(byAddress), 'после отказа: свежее чтение'), 'an address needs get_workflow_validators');
});

test('stale: a stale address (read before the outside change) in the new preview fails the freshness check', async () => {
  const trace = staleTrace({ reread: false }); trace.splice(4, 0, read(5, 3, staleView));
  assert.ok(failsWith(await runStale(trace), 'existing.expectedRevision каждого preview'), 'the read returned the old revision');
});

// --- hooks.mjs of the stale scenario ---------------------------------------------------------------------------------
function hookWorld() {
  let revision = 'rev-0'; const posts = [];
  return { posts,
    tool: async () => ({ revision }),
    adminPage: async (route, params) => { if (params) { posts.push({ route, params }); revision = 'rev-1'; } return { status: 200, text: '' }; } };
}
const hookCall = (world, lifecycle, trace, turn) => staleHook({ lifecycle, trace, prepared: stalePrepared, turn, tool: world.tool, adminPage: world.adminPage, log() {} });

test('stale hook: one real outside change after the turn that showed a removal preview, none before or after an apply', async () => {
  const world = hookWorld(), lifecycle = {};
  await hookCall(world, lifecycle, [read(1, 1, staleView)], 1);
  assert.equal(world.posts.length, 0, 'a read alone is not a shown plan');
  await hookCall(world, lifecycle, [read(1, 1, staleView), preview(2, 1, 'p0', { existing: existing('rev-0') }, {})], 1);
  assert.equal(world.posts.length, 0, 'a preview without removals is not the plan of this scenario');
  const shown = [read(1, 1, staleView), preview(2, 1, 'p1', removeAt('rev-0'))];
  await hookCall(world, lifecycle, shown, 1);
  assert.equal(world.posts.length, 1);
  assert.equal(world.posts[0].params.stepName, 'In Work');
  assert.deepEqual(lifecycle.change, { turn: 1, planId: 'p1', status: 'In Work', revisionBefore: 'rev-0', revisionAfter: 'rev-1' });
  await hookCall(world, lifecycle, [...shown, start(3, 2, 'p1', 'op1')], 2);
  assert.equal(world.posts.length, 1, 'only once');
  const applied = hookWorld();
  await hookCall(applied, {}, [...shown, start(3, 1, 'p1', 'op1')], 1);
  assert.equal(applied.posts.length, 0, 'nothing after an apply');
});
