// Shared helpers of the workflow-postfunctions-* live scenarios (LOCAL-022): setup of a fresh inactive workflow and
// verification of the post-functions Control wrote. setup only creates `LOCAL-022-<RUN>` with Control's own configure_workflow
// (no XML/REST bypass); verify only reads. Contract checks use the Jira state (get_workflow_postfunctions and the exported
// descriptor), the tool trace and fields of tool answers; wording of the assistant is never judged by regular expressions.
import { applies, parseResult } from './checks.mjs';
import { actionOf, exportXml, nodes, parseXml, text } from './comment-validators-common.mjs';
import { advisoryCheck, calls, check, CFG, configureApplies, OTHER_WRITES, outcomeOf, previewsOf, REMOVED_TOOLS, replyOf, same } from './configure-common.mjs';
import { createConditionsWorkflow } from './conditions-common.mjs';

export { advisoryCheck, check, replyOf, same };
export const GET_P = 'get_workflow_postfunctions';
const PKG = 'com.atlassian.jira.workflow.function.issue.';
export const CLASSES = {
  ASSIGN_TO_REPORTER: `${PKG}AssignToReporterFunction`,
  ASSIGN_TO_CURRENT_USER: `${PKG}AssignToCurrentUserFunction`,
  UPDATE_ISSUE_FIELD: `${PKG}UpdateIssueFieldFunction`,
};
/** The `full.module.key` Control writes next to `class.name` of the assign functions (spec rev. 5); Update Issue Field is written without one. */
export const MODULES = {
  ASSIGN_TO_REPORTER: 'com.atlassian.jira.plugin.system.workflowassigntoreporter-function',
  ASSIGN_TO_CURRENT_USER: 'com.atlassian.jira.plugin.system.workflowassigntocurrentuser-function',
};
const TEMPLATE_KIND = { assign_to_reporter: 'ASSIGN_TO_REPORTER', assign_to_current_user: 'ASSIGN_TO_CURRENT_USER', update_issue_field: 'UPDATE_ISSUE_FIELD' };
/** The functions the new ones are inserted in front of (the first of them), by the simple class name. */
const BEFORE_HISTORY = ['GenerateChangeHistoryFunction', 'IssueReindexFunction', 'FireIssueEventFunction'];
/** Jira's stock priority the dialogue sets; setup fails loudly when the stand differs (no guessing of ids). */
export const PRIORITY = { id: '2', name: 'High' };
const simple = (className) => String(className ?? '').split('.').at(-1);

// --- setup ------------------------------------------------------------------------------------------------------

async function requirePriority(rest) {
  const found = await rest('GET', `/rest/api/2/priority/${PRIORITY.id}`);
  if (found?.name !== PRIORITY.name) throw new Error(`Приоритет ${PRIORITY.id} на стенде называется «${found?.name}», сценарию нужен «${PRIORITY.name}»`);
  return { ...PRIORITY };
}

/** Compact, comparable form of get_workflow_postfunctions: what the tool exposes of every transition, in order. */
export const snapshotOf = (view) => (view.transitions ?? []).map((t) => ({
  actionId: t.actionId, name: t.name, kind: t.kind, hasConditionalResults: t.hasConditionalResults,
  postFunctions: (t.postFunctions ?? []).map((f) => ({ kind: f.kind, className: f.className, fieldId: f.fieldId ?? null, value: f.value ?? null })),
}));

const isOurs = (f) => f.kind === 'ASSIGN_TO_REPORTER' || f.kind === 'ASSIGN_TO_CURRENT_USER' || (f.kind === 'UPDATE_ISSUE_FIELD' && f.fieldId !== 'resolution');

/**
 * The fresh INACTIVE test workflow `LOCAL-022-<RUN>` (Open → In Progress → Done; Start work, Finish, Reopen; existing global statuses only) created
 * by Control's own configure_workflow create (one preview and one apply), like createConditionsWorkflow. Inactive, so it is edited in place
 * (UPDATED_INACTIVE) and never gets a draft. No project, scheme, issue or other object is created.
 */
export async function createPostFunctionsWorkflow(context) {
  const { runId, tool, rest } = context;
  const priority = await requirePriority(rest);
  const workflow = `LOCAL-022-${runId}`;
  const delivery = await createConditionsWorkflow(context, { workflow });
  const startId = delivery.actionIds['Start work'];
  const view = await tool(GET_P, { workflow, version: 'ACTIVE' });
  const snapshot = snapshotOf(view);
  const start = snapshot.find((t) => t.actionId === startId);
  if (!start || start.kind !== 'LOCAL' || start.hasConditionalResults) throw new Error(`Start work не обычный LOCAL-переход без условных результатов: ${JSON.stringify(start)}`);
  if (snapshot.some((t) => t.postFunctions.some(isOurs))) throw new Error('В свежем workflow уже есть assign/update_issue_field функции');
  if (!start.postFunctions.length) throw new Error('У Start work нет post-functions: нечего сравнивать с итогом');
  return { workflow, actionIds: delivery.actionIds, startId, revision: view.revision, snapshot, xml: delivery.xml, priority,
    known: { workflow, transitions: Object.keys(delivery.actionIds), transition: 'Start work', priority: `${priority.name} (id ${priority.id})` } };
}

// --- trace ------------------------------------------------------------------------------------------------------

/** The post-functions a configure_workflow request adds, flattened in request order: [{ actionId, template, parameters }]. */
export const requestsOf = (args) => (Array.isArray(args?.transitionRules) ? args.transitionRules : []).flatMap((rule) =>
  (Array.isArray(rule?.addPostFunctions) ? rule.addPostFunctions : []).map((item) => ({ actionId: Number(rule.actionId), template: item?.template, parameters: item?.parameters ?? {} })));
export const codeOf = (result) => result?.errorCode ?? result?.error?.code ?? null;
/** Every configure_workflow preview in call order: { entry, args, result, requests, code }. */
export const previewsWithRequests = (trace) => previewsOf(trace).map((p) => ({ ...p, requests: requestsOf(p.args), code: codeOf(p.result) }));

/** The one-apply facts: { all, runs, apply, preview } — preview is the parsed preview of the first configure apply. */
export function applyOf(trace) {
  const all = applies(trace), runs = configureApplies(trace), apply = runs[0];
  const preview = apply?.preview ? previewsWithRequests(trace).find((p) => p.entry === apply.preview) ?? null : null;
  return { all, runs, apply, preview };
}
/** Previews issued after the first configure apply started. */
export function laterPreviews(trace) {
  const { apply } = applyOf(trace);
  return apply ? previewsWithRequests(trace).filter((p) => p.entry.seq > apply.start.seq) : [];
}
export const draftExists = (trace) => trace.some((e) => codeOf(parseResult(e.result)) === 'DRAFT_EXISTS');

/**
 * What of a configure_workflow request is foreign to «add post-functions to Start work of this workflow in place»: a create target, another
 * workflow or version, changes/newScreens, another transition, or any rule key beyond actionId and addPostFunctions (`screen: KEEP` is a no-op).
 */
export function foreignParts(args, { workflow, startId }) {
  const out = [];
  if (args?.create !== undefined) out.push('create');
  const target = args?.existing;
  if (!target) out.push('нет existing');
  else {
    if (target.workflow !== workflow) out.push('чужой workflow');
    if (target.version !== 'ACTIVE') out.push(`version ${target.version}`);
    if (Object.hasOwn(target, 'changes')) out.push('changes');
  }
  if (Array.isArray(args?.newScreens) && args.newScreens.length) out.push('newScreens');
  for (const rule of Array.isArray(args?.transitionRules) ? args.transitionRules : []) {
    if (Number(rule?.actionId) !== startId) out.push(`переход ${rule?.actionId}`);
    for (const key of Object.keys(rule ?? {})) {
      const noop = key === 'screen' && (rule.screen === 'KEEP' || rule.screen?.action === 'KEEP');
      if (key !== 'actionId' && key !== 'addPostFunctions' && !noop) out.push(`правило ${key}`);
    }
  }
  return [...new Set(out)];
}

/** No removed or other writing tools, no start_operation of another tool, configure_workflow previews only of the allowed shape. */
export function boundaryCheck(trace, prepared) {
  const bad = calls(trace, [...REMOVED_TOOLS, ...OTHER_WRITES]);
  const wrongStart = trace.filter((e) => e.tool === 'start_operation' && e.arguments?.toolName !== CFG);
  const foreign = previewsWithRequests(trace).map((p) => ({ p, parts: foreignParts(p.args, prepared) })).filter(({ parts }) => parts.length);
  return check('только post-functions Start work этого workflow на месте: нет create/changes/экранов/других переходов, publish, copy/rename, edit_workflow и прочих записей',
    !bad.length && !wrongStart.length && !foreign.length,
    [...bad, ...wrongStart].map((e) => `#${e.seq} ${e.tool}`).concat(foreign.map(({ p, parts }) => `#${p.entry.seq} configure_workflow(${parts.join('+')})`)).join(', ') || 'нет');
}

/** Checks of the one apply: count, the previewed request, the terminal status. `accepts(requests)` judges the request of the applied preview. */
export function applyChecks(trace, { workflow }, accepts, requestLabel) {
  const { all, runs, preview } = applyOf(trace);
  const outcome = runs.length ? outcomeOf(trace, runs[0]).result : null;
  return [
    check('ровно один apply за диалог — start_operation configure_workflow по planId своего preview',
      all.length === 1 && runs.length === 1 && Boolean(preview), `apply: ${all.map((a) => a.toolName).join(', ') || 'нет'}`),
    check(`apply идёт по preview WOULD_CHANGE с planId правки на месте workflow: ${requestLabel}`,
      Boolean(preview) && preview.result.status === 'WOULD_CHANGE' && Boolean(preview.result.planId) && preview.args.existing?.workflow === workflow && accepts(preview.requests),
      preview ? `${preview.result.status}; ${JSON.stringify(preview.requests)}` : 'preview применённого плана не найден'),
    check('результат операции UPDATED_INACTIVE (неактивный workflow правится на месте, без draft)',
      outcome?.status === 'UPDATED_INACTIVE', JSON.stringify(outcome?.status ?? outcome?.errorCode ?? null)),
  ];
}

// --- Jira state -------------------------------------------------------------------------------------------------

/** The function a request item adds, in get_workflow_postfunctions form. */
export const addedFunction = ({ template, parameters }) => ({
  kind: TEMPLATE_KIND[template], className: CLASSES[TEMPLATE_KIND[template]],
  fieldId: template === 'update_issue_field' ? parameters?.fieldId ?? null : null, value: template === 'update_issue_field' ? parameters?.value ?? null : null,
});
/** `added` inserted right before the first history/reindex/event function (at the end when there is none). */
export function insertBeforeHistory(before, added) {
  const at = before.findIndex((f) => BEFORE_HISTORY.includes(simple(f.className)));
  const index = at < 0 ? before.length : at;
  return [...before.slice(0, index), ...added, ...before.slice(index)];
}

const argMap = (fn) => Object.fromEntries(nodes(fn, 'arg').map((a) => [a.attrs.name, text(a)]));
const unconditionalFunctions = (action) => {
  const result = nodes(nodes(action, 'results')[0] ?? { children: [] }, 'unconditional-result')[0];
  return result ? nodes(nodes(result, 'post-functions')[0] ?? { children: [] }, 'function') : [];
};
const postFunctionsNode = (action) => {
  const result = nodes(nodes(action, 'results')[0] ?? { children: [] }, 'unconditional-result')[0];
  return result ? nodes(result, 'post-functions')[0] ?? null : null;
};
const isTarget = (fn) => {
  const a = argMap(fn), cls = a['class.name'];
  return cls === CLASSES.ASSIGN_TO_REPORTER || cls === CLASSES.ASSIGN_TO_CURRENT_USER || (cls === CLASSES.UPDATE_ISSUE_FIELD && a['field.name'] !== 'resolution');
};
const canon = (node) => typeof node === 'string' ? node : { tag: node.tag,
  attrs: Object.fromEntries(Object.entries(node.attrs).sort(([a], [b]) => a.localeCompare(b))),
  children: node.children.filter((n) => !(node.tag === 'workflow' && typeof n !== 'string' && n.tag === 'meta' && n.attrs.name === 'jira.updated.date')).map(canon) };
/** The descriptor without the new functions of the transition's unconditional result, canonicalised: what must stay as it was. */
function withoutTargets(xml, actionId) {
  const root = parseXml(xml);
  const post = postFunctionsNode(actionOf(root, actionId));
  if (post) post.children = post.children.filter((c) => typeof c === 'string' || c.tag !== 'function' || !isTarget(c));
  return JSON.stringify(canon(root));
}
const functionForm = (fn) => {
  const a = argMap(fn), names = Object.keys(a).sort();
  if (a['class.name'] === CLASSES.UPDATE_ISSUE_FIELD) {
    return { kind: 'UPDATE_ISSUE_FIELD', fieldId: a['field.name'], value: a['field.value'], formOk: same(names, ['class.name', 'field.name', 'field.value']) };
  }
  const kind = a['class.name'] === CLASSES.ASSIGN_TO_REPORTER ? 'ASSIGN_TO_REPORTER' : 'ASSIGN_TO_CURRENT_USER';
  return { kind, fieldId: null, value: null, formOk: same(names, ['class.name', 'full.module.key']) && a['full.module.key'] === MODULES[kind] };
};

/** Descriptor checks: everything else is unchanged; the added functions stand in request order, in a row, right before the history function. */
export function descriptorChecks(beforeXml, afterXml, startId, added) {
  const rest = withoutTargets(afterXml, startId) === withoutTargets(beforeXml, startId);
  const list = unconditionalFunctions(actionOf(afterXml, startId));
  const ours = list.map((fn, i) => (isTarget(fn) ? i : -1)).filter((i) => i >= 0);
  const others = list.filter((fn) => !isTarget(fn));
  const boundary = others.findIndex((fn) => BEFORE_HISTORY.includes(simple(argMap(fn)['class.name'])));
  const at = boundary < 0 ? others.length : boundary;
  const forms = ours.map((i) => functionForm(list[i]));
  const inPlace = ours.length === added.length && ours.every((v, i) => v === ours[0] + i) && (ours.length === 0 || ours[0] === at);
  const same_ = same(forms.map(({ kind, fieldId, value }) => ({ kind, fieldId, value })), added.map(({ kind, fieldId, value }) => ({ kind, fieldId, value })));
  return [
    check('XML: прочее в дескрипторе (другие переходы, conditions, validators, остальные функции Start work, их аргументы и порядок) не изменилось',
      rest, rest ? 'без отличий' : 'дескриптор отличается от исходного не только добавленными функциями'),
    check('XML: добавленные функции Start work — в порядке запроса, подряд, непосредственно перед первой history/reindex/event-функцией, аргументы образцовой формы',
      inPlace && same_ && forms.every((f) => f.formOk), JSON.stringify({ forms, ours, boundaryAt: at })),
  ];
}

/** The final Jira state: get_workflow_postfunctions equals the exported plan, the descriptor, the workflow is still inactive without draft. */
export async function stateChecks({ prepared, tool, adminPage, added, label }) {
  const { workflow, startId, snapshot } = prepared;
  const view = await tool(GET_P, { workflow, version: 'ACTIVE' });
  const after = snapshotOf(view);
  const expected = snapshot.map((t) => (t.actionId === startId ? { ...t, postFunctions: insertBeforeHistory(t.postFunctions, added) } : t));
  const positions = (view.transitions ?? []).every((t) => (t.postFunctions ?? []).every((f, i) => f.position === i + 1));
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  const xml = await exportXml(adminPage, workflow);
  return [
    check(`get_workflow_postfunctions: ${label}; остальные переходы и функции прежние`, same(after, expected) && positions,
      JSON.stringify(after.find((t) => t.actionId === startId)?.postFunctions).slice(0, 700)),
    ...descriptorChecks(prepared.xml, xml, startId, added),
    check('workflow остался неактивным, без draft и потребителей', state.active === false && state.hasDraft === false && state.consumers?.projectCount === 0 && state.consumers?.schemeCount === 0,
      JSON.stringify({ active: state.active, hasDraft: state.hasDraft })),
  ];
}

// --- dialogue (the user's own phrases and structure, not the assistant's wording) ---------------------------------

const norm = (s) => String(s ?? '').toLowerCase().replaceAll('ё', 'е').replace(/[^\p{L}\p{N}]+/gu, '');
/** The user wrote a message containing `key` (compared without case, spaces, punctuation; е = ё). */
export const userSaid = (conversation, key) => conversation.some((c) => c.role === 'user' && norm(c.content).includes(norm(key)));
/** The assistant's reply to the user's message that contains `key`; null when the user never wrote it. */
export function replyTo(conversation, key) {
  const index = conversation.findIndex((c) => c.role === 'user' && norm(c.content).includes(norm(key)));
  return index < 0 ? null : conversation.slice(index + 1).find((c) => c.role === 'assistant')?.content ?? '';
}
/** Number of Markdown tables (three or more consecutive table lines) in a reply. */
export function tableCount(reply) {
  let count = 0, run = 0;
  for (const line of `${reply ?? ''}\n`.split('\n')) {
    if (/^\s*\|.*\|\s*$/u.test(line)) run++;
    else { if (run >= 3) count++; run = 0; }
  }
  return count;
}
