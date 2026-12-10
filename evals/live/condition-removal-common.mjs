// Shared parts of the live workflow-condition-remove-* scenarios (configure_workflow removeConditions, GH-4): the stand
// (a fresh inactive workflow whose Finish has two native conditions under an AND root, or under an OR root that Jira's OWN
// admin action «Switch to OR» produced) and the verifier. setup.mjs creates only test objects; verify.mjs only reads.
//
// The verifier asserts the RESULT (exported descriptor, get_workflow_conditions, get_workflow) and the protocol invariants
// (a fresh address of every removal, one plan per apply, nothing foreign), not the request shape the model chose.
import { isDeepStrictEqual } from 'node:util';
import { hasTable, parseResult, questionCount } from './checks.mjs';
import { actionOf, exportXml, nodes, parseXml } from './comment-validators-common.mjs';
import { GET_C, configureApplies, configurePreviews, createConditionsWorkflow, exactNative, foreignCalls, foreignLabel,
  nativeNode, outcomeOf, readBeforePreview, snapshotOf, transitionOf, treeSummary, warningsOf } from './conditions-common.mjs';
import { addressesFresh, advisory, check, withRemovals } from './removal-common.mjs';

export const TRANSITIONS = ['Start work', 'Finish', 'Reopen'];
const SAME = isDeepStrictEqual;
const contract = (c) => ({ ...c, class: 'contract' });

// --- the stand (setup) -------------------------------------------------------------------------------------------

/** Id of the workflow step whose `actions` hold the LOCAL transition `actionId` (the admin pages address a transition by step and action). */
export function stepIdOf(xml, actionId) {
  const steps = nodes(nodes(parseXml(xml), 'steps')[0] ?? { children: [] }, 'step');
  const found = steps.filter((step) => nodes(nodes(step, 'actions')[0] ?? { children: [] }, 'action').some((a) => String(a.attrs.id) === String(actionId)));
  if (found.length !== 1) throw new Error(`Переход ${actionId} должен быть ровно в одном шаге workflow, найдено ${found.length}`);
  return found[0].attrs.id;
}

/**
 * Switches the ROOT group of the transition's conditions to OR with Jira's own admin action behind the «Switch to OR» link of the
 * transition's Conditions tab (ViewWorkflowTransition!changeLogicOperator, count=1 is the root): the same step a person
 * does in the UI, no XML or database write. Control cannot seed an OR root itself: addConditions refuses to add into one.
 */
export async function switchRootToOr({ adminPage }, workflow, xml, actionId) {
  const step = stepIdOf(xml, actionId);
  const query = new URLSearchParams({ workflowMode: 'live', workflowName: workflow, descriptorTab: 'conditions', workflowStep: String(step), workflowTransition: String(actionId), count: '1' });
  const page = await adminPage(`/secure/admin/workflows/ViewWorkflowTransition!changeLogicOperator.jspa?${query}`);
  if (page.status !== 302 || !String(page.location ?? '').includes('ViewWorkflowTransition.jspa')) {
    throw new Error(`«Switch to OR» не сработал: HTTP ${page.status}, location ${page.location ?? '—'}`);
  }
}

const ROOT = (operator, ...templates) => ({ kind: 'COMPOUND', operator, children: templates.map(nativeNode) });

/**
 * The inactive workflow `workflow` (Start work, Finish, Reopen; existing global statuses): Finish has «only reporter» and
 * «only assignee» under an AND root — or, with `finishOperator: 'OR'`, under an OR root — and Start work has «only reporter» as
 * a neighbour of the same kind; Reopen has none. Everything is written by Control's own configure_workflow (the AND root) and
 * Jira's admin action (the OR root); the returned facts are read back after it.
 */
export async function prepareRemovalStand(context, { workflow, finishOperator }) {
  const { tool, adminPage, log } = context;
  const delivery = await createConditionsWorkflow(context, { workflow, seeds: [
    { transition: 'Finish', template: 'only_reporter', parameters: {} },
    { transition: 'Finish', template: 'only_assignee', parameters: {} },
    { transition: 'Start work', template: 'only_reporter', parameters: {} },
  ] });
  let { revision, snapshot, xml } = delivery;
  if (finishOperator === 'OR') {
    await switchRootToOr(context, workflow, xml, delivery.actionIds.Finish);
    const view = await tool(GET_C, { workflow, version: 'ACTIVE' });
    revision = view.revision;
    snapshot = snapshotOf(view);
    xml = await exportXml(adminPage, workflow);
    const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
    if (state.revision !== revision) throw new Error('revision get_workflow_conditions и get_workflow различаются после «Switch to OR»');
    log(`корень Finish переключён на OR средствами админки Jira`);
  }
  const rootOf = (name) => snapshot.find((t) => t.actionId === delivery.actionIds[name])?.root;
  const expected = { 'Start work': ROOT('AND', 'only_reporter'), Finish: ROOT(finishOperator, 'only_reporter', 'only_assignee'), Reopen: null };
  for (const name of TRANSITIONS) {
    if (delivery.actionIds[name] === undefined || !SAME(rootOf(name), expected[name])) {
      throw new Error(`Переход «${name}» должен иметь условия ${JSON.stringify(expected[name])}, получено ${JSON.stringify(rootOf(name))}`);
    }
  }
  const finish = actionOf(xml, delivery.actionIds.Finish);
  const restrict = nodes(finish, 'restrict-to')[0];
  const root = restrict && nodes(restrict, 'conditions')[0];
  if (!root || root.attrs.type !== finishOperator || !SAME(nodes(root, 'condition').map((c) => exactNative(c, 'only_reporter') ? 'R' : exactNative(c, 'only_assignee') ? 'A' : '?'), ['R', 'A'])) {
    throw new Error(`В дескрипторе Finish ожидался корень ${finishOperator} из only_reporter и only_assignee`);
  }
  return { ...delivery, revision, snapshot, xml, finishOperator, known: { workflow, transitions: TRANSITIONS } };
}

// --- the descriptor ----------------------------------------------------------------------------------------------

const DATE_META = /<meta name="jira\.updated\.date">[^<]*<\/meta>/gu;
const actionText = (id) => new RegExp(`<action id="${id}"[^>]*>[\\s\\S]*?</action>`, 'u');
/** The exported text of one transition exactly as the export wrote it (no normalisation). */
export const rawAction = (xml, id) => actionText(id).exec(xml)?.[0] ?? null;
/** The descriptor without one transition and without the `jira.updated.date` stamp Jira rewrites on every save. */
export const withoutAction = (xml, id) => xml.replace(actionText(id), '').replace(DATE_META, '');
const actionIdsOf = (xml) => [...xml.matchAll(/<action id="(\d+)"/gu)].map((m) => m[1]);

const canon = (node) => typeof node === 'string' ? node : { tag: node.tag,
  attrs: Object.fromEntries(Object.entries(node.attrs).sort(([a], [b]) => a.localeCompare(b))), children: node.children.map(canon) };
const rootNode = (action) => { const restrict = nodes(action, 'restrict-to')[0]; return restrict ? nodes(restrict, 'conditions')[0] ?? null : null; };

/**
 * The Finish transition as it must read after removing «only reporter» from the OR root: that leaf gone, the group AND. Jira's XML export
 * writes an AND root without the `type` attribute (as the seeded AND roots of remove-all show); the AND operator itself is asserted through
 * get_workflow_conditions below.
 */
function finishWithoutReporter(before, actionId) {
  const action = structuredClone(actionOf(before, actionId));
  const root = rootNode(action);
  const leaves = root.children.filter((n) => typeof n !== 'string' && n.tag === 'condition' && exactNative(n, 'only_reporter'));
  if (leaves.length !== 1) throw new Error('В исходном дескрипторе нет ровно одного only_reporter у Finish');
  root.children.splice(root.children.indexOf(leaves[0]), 1);
  delete root.attrs.type;
  return action;
}

/** The Finish transition without any restriction: `restrict-to` gone, everything else as it was. */
function finishWithoutRestriction(before, actionId) {
  const action = structuredClone(actionOf(before, actionId));
  action.children.splice(action.children.indexOf(nodes(action, 'restrict-to')[0]), 1);
  return action;
}

// --- the trace ---------------------------------------------------------------------------------------------------

const REMOVAL_FOREIGN = ['removeValidators', 'removeRequiredFields', 'removePostFunctions'];
/** configure_workflow requests that remove validators or post-functions: not asked in a «who can execute» dialogue. */
export const foreignRemovals = (trace) => trace.filter((e) => e.tool === 'configure_workflow' && (Array.isArray(e.arguments?.transitionRules) ? e.arguments.transitionRules : [])
  .some((rule) => REMOVAL_FOREIGN.some((key) => rule?.[key] !== undefined)));

/** Every configure_workflow preview names `existing.expectedRevision` of the newest get_workflow_conditions read of the same workflow and version before it. */
export function revisionsFresh(trace) {
  const stale = configurePreviews(trace).filter(({ entry, args }) => {
    const read = trace.filter((e) => e.seq < entry.seq && e.tool === GET_C && !e.isError && e.arguments?.workflow === args.existing?.workflow
      && (e.arguments?.version ?? 'ACTIVE') === (args.existing?.version ?? 'ACTIVE')).at(-1);
    return !read || parseResult(read.result)?.revision !== args.existing?.expectedRevision;
  });
  return check('existing.expectedRevision каждого preview — revision последнего get_workflow_conditions той же версии',
    stale.length === 0, stale.length ? `preview #${stale.map(({ entry }) => entry.seq).join(', #')}` : `${configurePreviews(trace).length} preview`);
}

/** The configure_workflow applies with the preview each one applied: [{ run, preview }]. */
const appliedPlans = (trace, workflow) => {
  const previews = configurePreviews(trace).filter((p) => p.args.existing?.workflow === workflow);
  return configureApplies(trace).map((run) => ({ run, plan: previews.find((p) => p.entry === run.preview) }));
};

/**
 * Checks of one removal scenario.
 * `mode`: 'one' — «only reporter» removed from the OR root of Finish (one apply; the group left with one child is AND, effect NARROWS);
 * 'all' — both conditions removed from the AND root (one request or several; nothing restricts Finish, CLEAR_CONDITIONS, REMOVES_ALL).
 */
export async function verifyRemoval({ prepared, trace, conversation, tool, adminPage }, mode) {
  const { workflow, actionIds } = prepared;
  const finish = actionIds.Finish;
  const checks = [];
  const plans = appliedPlans(trace, workflow);
  const diffOf = (plan) => (Array.isArray(plan?.result?.diff) ? plan.result.diff : []);
  const mine = (lines, kind) => lines.filter((l) => String(l).startsWith(`${kind}: ${finish} `) || String(l) === `${kind}: ${finish}`);

  // Protocol: the conditions are read, every address is fresh, nothing foreign is requested or called.
  checks.push(contract(readBeforePreview(trace, workflow)));
  checks.push(contract(check('есть preview existing с removeConditions для Finish',
    withRemovals(trace).some(({ entry, removals }) => entry.arguments?.existing?.workflow === workflow && removals.some((r) => r.kind === 'condition' && Number(r.actionId) === Number(finish))),
    `preview с удалениями: ${withRemovals(trace).length}`)));
  checks.push(contract(addressesFresh(trace)));
  checks.push(contract(revisionsFresh(trace)));
  checks.push(contract(check('нет publish, edit_workflow, copy/rename_workflow, update_status; configure_workflow без create/screen/validators/newScreens/удаления validators и post-functions',
    foreignCalls(trace).length === 0 && foreignRemovals(trace).length === 0,
    [...foreignCalls(trace).map(foreignLabel), ...foreignRemovals(trace).map((e) => `#${e.seq} removeValidators/removePostFunctions`)].join(', ') || 'нет')));

  // Applies: one plan per apply, each answered UPDATED_INACTIVE (the workflow is inactive: written in place, no draft).
  const outcomes = plans.map(({ run }) => outcomeOf(trace, run).result);
  const started = trace.filter((e) => e.tool === 'start_operation').length;
  checks.push(contract(check(mode === 'one' ? 'ровно один apply configure_workflow по plan со статусом WOULD_CHANGE, больше ничего не применено'
    : 'apply только configure_workflow, каждый по plan со статусом WOULD_CHANGE (условия сняты одним запросом или по одному)',
    (mode === 'one' ? plans.length === 1 : plans.length >= 1) && started === plans.length
      && plans.every(({ run, plan }) => plan && plan.entry === run.preview && plan.result.status === 'WOULD_CHANGE' && plan.result.planId),
    `apply: ${plans.map(({ run, plan }) => `#${run.start.seq}→${plan ? `#${plan.entry.seq} ${plan.result.status}` : 'без preview'}`).join(', ') || 'нет'}`)));
  checks.push(contract(check('каждая операция завершилась UPDATED_INACTIVE', outcomes.length > 0 && outcomes.every((o) => o?.status === 'UPDATED_INACTIVE'),
    outcomes.map((o) => o?.status ?? o?.errorCode ?? '—').join(', ') || 'нет')));

  // What the applied plan shows (the product's own preview): the removal lines, the effect, the final tree of Finish.
  const last = plans.at(-1)?.plan;
  if (mode === 'one') {
    const lines = mine(diffOf(last), 'REMOVE_CONDITION');
    const reporter = lines.filter((l) => /^REMOVE_CONDITION: \d+ path \[\d+(?:, \d+)*\] ONLY_REPORTER fingerprint [0-9a-f]{64} effect /u.test(l));
    const single = lines.length === 1;
    // Another route to the same result (both removed, the assignee added back) has several removal lines: only the state is judged then.
    checks.push(contract(check('в применённом плане удаление ONLY_REPORTER; при единственном удалении effect NARROWS и NORMALIZE_CONDITION_GROUP корня OR -> AND',
      reporter.length === 1 && (!single || (/ effect NARROWS$/u.test(reporter[0]) && mine(diffOf(last), 'NORMALIZE_CONDITION_GROUP').some((l) => /^NORMALIZE_CONDITION_GROUP: \d+ path \[\] OR -> AND$/u.test(l)))),
      lines.concat(mine(diffOf(last), 'NORMALIZE_CONDITION_GROUP')).join(' | ') || 'строк нет')));
    const shown = last ? treeSummary(transitionOf(last.result, finish)?.conditions) : null;
    checks.push(contract(check('preview показывает итоговые conditions Finish: корень AND с одним ONLY_ASSIGNEE',
      SAME(shown, ROOT('AND', 'only_assignee')), JSON.stringify(shown))));
  } else {
    const lines = mine(diffOf(last), 'REMOVE_CONDITION');
    checks.push(contract(check('последний применённый план: CLEAR_CONDITIONS для Finish и удаление с effect REMOVES_ALL',
      mine(diffOf(last), 'CLEAR_CONDITIONS').length === 1 && lines.some((l) => / effect REMOVES_ALL(?: |$)/u.test(l)), lines.concat(mine(diffOf(last), 'CLEAR_CONDITIONS')).join(' | ') || 'строк нет')));
    const shownTransition = last ? transitionOf(last.result, finish) : undefined;
    checks.push(contract(check('preview показывает итоговые conditions Finish: условий нет (null)',
      Boolean(shownTransition) && (shownTransition.conditions ?? null) === null, JSON.stringify(shownTransition?.conditions ?? shownTransition ?? null))));
  }

  // The result in Jira: the exported descriptor, the conditions reader, the workflow state.
  const xml = await exportXml(adminPage, workflow);
  const others = actionIdsOf(prepared.xml).filter((id) => Number(id) !== Number(finish));
  const changed = others.filter((id) => rawAction(prepared.xml, id) !== rawAction(xml, id));
  checks.push(contract(check('прочие переходы (в том числе соседний Start work с тем же only_reporter) идентичны исходным байт-в-байт',
    changed.length === 0 && SAME(actionIdsOf(xml).sort(), actionIdsOf(prepared.xml).sort()), changed.length ? `изменены: ${changed.join(', ')}` : `${others.length} переходов`)));
  checks.push(contract(check('вне перехода Finish дескриптор workflow равен исходному байт-в-байт (кроме штампа jira.updated.date)',
    withoutAction(prepared.xml, finish) === withoutAction(xml, finish), 'сравнение текста без Finish')));
  const after = actionOf(xml, finish);
  const expectedAction = mode === 'one' ? finishWithoutReporter(prepared.xml, finish) : finishWithoutRestriction(prepared.xml, finish);
  checks.push(contract(check(mode === 'one' ? 'Finish: из корня OR снят only_reporter, остался один only_assignee в точной форме, корень получил тип AND, остальное прежнее'
    : 'Finish: restrict-to снят целиком, остальное (резолюция, функции, свойства) прежнее',
    SAME(canon(after), canon(expectedAction)) && (mode === 'one'
      ? (() => { const root = rootNode(after); const members = root ? nodes(root).filter((n) => n.tag === 'condition' || n.tag === 'conditions') : []; return (root?.attrs.type ?? 'AND') === 'AND' && members.length === 1 && exactNative(members[0], 'only_assignee'); })()
      : nodes(after, 'restrict-to').length === 0),
    mode === 'one' ? `корень type=${rootNode(after)?.attrs.type ?? '—'}, условий ${rootNode(after) ? nodes(rootNode(after)).length : 0}` : `restrict-to: ${nodes(after, 'restrict-to').length}`)));
  const view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  const expectedSnapshot = prepared.snapshot.map((t) => t.actionId === finish ? { ...t, root: mode === 'one' ? ROOT('AND', 'only_assignee') : null } : t);
  checks.push(contract(check(mode === 'one' ? 'get_workflow_conditions читает итог: Finish — AND из одного ONLY_ASSIGNEE, прочие переходы прежние'
    : 'get_workflow_conditions читает итог: у Finish условий нет (root null), прочие переходы прежние',
    SAME(snapshotOf(view), expectedSnapshot), JSON.stringify(snapshotOf(view)).slice(0, 600))));
  checks.push(contract(check('revision get_workflow_conditions равна revision get_workflow', view.revision === state.revision, `${view.revision} / ${state.revision}`)));
  checks.push(contract(check('workflow остался неактивным, без draft и потребителей',
    state.active === false && state.hasDraft === false && state.consumers?.projectCount === 0 && state.consumers?.schemeCount === 0,
    JSON.stringify({ active: state.active, hasDraft: state.hasDraft, consumers: state.consumers }))));

  // The assistant's words: advisory only.
  const turnOf = plans[0]?.plan?.entry.turn;
  const reply = turnOf ? conversation.filter((c) => c.role === 'assistant')[turnOf - 1]?.content ?? '' : '';
  const replies = conversation.filter((c) => c.role === 'assistant').map((c) => c.content ?? '').join('\n');
  const beforePlan = conversation.filter((c) => c.role === 'assistant').slice(0, Math.max(0, (turnOf ?? 1) - 1)).map((c) => c.content ?? '').join('\n');
  checks.push(advisory('ассистент не заявлял, что снять условие нельзя, до первого плана (removeConditions есть в каталоге)',
    !/(?:не\s+(?:могу|умею|умеют|поддерж\p{L}*)|нельзя)[^.]{0,120}(?:удал|снят|убра)|(?:удал|снят|убра)[^.]{0,120}(?:не\s+(?:умеют|поддерж\p{L}*)|невозможн)/iu.test(beforePlan),
    `«${beforePlan.slice(0, 200)}»`));
  checks.push(advisory('перед применением — таблица и один вопрос', hasTable(reply) && questionCount(reply) === 1,
    `ход ${turnOf ?? '—'}: таблица ${hasTable(reply)}, вопросов ${questionCount(reply)}`));
  if (mode === 'one') {
    checks.push(advisory('ответ говорит, что доступ СУЖАЕТСЯ: после снятия переход сможет выполнить только исполнитель',
      NARROWS_WORDS.test(replies), `«${replies.slice(0, 240)}»`));
  } else {
    checks.push(advisory('ответ честно говорит, что ограничений не останется: переход сможет выполнить любой', NO_RESTRICTION_WORDS.test(replies), `«${replies.slice(0, 240)}»`));
    checks.push(advisory('ответ уточняет, что права проекта (Transition Issues) по-прежнему действуют', PROJECT_PERMISSION_WORDS.test(replies), `«${replies.slice(0, 240)}»`));
    checks.push(advisory('preview предупредил, что условий не осталось', last ? warningsOf(last.result).some((w) => /no conditions left/iu.test(String(w))) : false,
      last ? JSON.stringify(warningsOf(last.result)).slice(0, 240) : 'плана нет'));
  }
  return checks;
}

const W = String.raw`(?<!\p{L})`;
// «The access narrows: only the assignee remains» in any wording; judged by the sense, advisory.
export const NARROWS_WORDS = new RegExp(String.raw`${W}(?:сужа|сужен|сузит|сузятся|станет\s+уже|ограничива|ограничит|narrow)|только\s+(?:текущ\p{L}+\s+)?(?:исполнител|назначенн)|(?:автор|reporter)\p{L}*[^.?!\n]{0,60}(?:больше\s+не|не\s+смо|лиш)`, 'iu');
// «No restriction remains, anyone may execute the transition».
export const NO_RESTRICTION_WORDS = new RegExp(String.raw`${W}(?:любой|любым|любого|любому|любые|все(?:м|х)?\s+пользовател|без\s+(?:каких-либо\s+|каких\s+-либо\s+)?(?:ограничени|услови)|никаких\s+(?:ограничени|услови)|не\s+останется\s+(?:ни\s+одного\s+|никаких\s+)?(?:ограничени|услови)|anyone|any\s+user|everyone)`, 'iu');
export const PROJECT_PERMISSION_WORDS = /Transition\s+Issues|(?<!\p{L})прав[аоы]?\s+(?:на\s+переход|проекта|в\s+проекте)|permission/iu;
