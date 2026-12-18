// GH-52 live scenario gh52-condition-tree (configure_workflow, transitionRules[].conditionTree): the stand (setup) and the verifier.
//
// Stand (setup.mjs, only fresh GH52 objects, written by Control's own tools and by Jira's OWN admin actions):
//   workflow GH52-wf-<RUN> on existing global statuses with two local transitions. «Start work» has «only assignee» (A, written by
//   configure_workflow) and, added by the admin action «Add condition» of Jira's transition editor, a real unrecognized native condition
//   (OTHER: the permission check Resolve Issues); the admin action «Switch to OR» makes the root OR(A, OTHER). «Finish» has no conditions.
//   Project GH52 <RUN> gets the workflow through a new private scheme. Nothing is published; the project roles B and C are existing global
//   roles, only read.
// Dialogue: ONE configure_workflow plan on ACTIVE (-> DRAFT_SAVED):
//   Start work  OR(A, OTHER)  ->  OR(AND(OR(A, B), NOT C), OTHER)   (A is wrapped, OTHER carried over untouched)
//   Finish      (no conditions) ->  AND(OR(A, B), NOT C)
// Verifier: reads the final Jira state (get_workflow_conditions ACTIVE and DRAFT, get_workflow) and the trace; the expected trees and the
// truth table are written here from the approved spec, independently of what the preview says. Reads only.
import { adminAddOther } from './condition-tree-admin.mjs';
import { exportXml } from './comment-validators-common.mjs';
import { stepIdOf, switchRootToOr } from './condition-removal-common.mjs';
import { CFG, GET_C, advisoryCheck, check, configureApplies, doneResolution, outcomeOf, plannedOf, previewsOf, previewTable, readState, replyOf, same, sorted } from './configure-common.mjs';
import { PLUGIN_TOOLS, parseResult, turnTexts, decidingUserText } from './checks.mjs';
import { projectManagement } from './project-templates.mjs';
import { pickStatuses } from './validators-common.mjs';

export const TRANSITIONS = { first: 'Start work', second: 'Finish' };
export const PERMISSION = 'RESOLVE_ISSUES';
/** (A OR B) AND NOT C for A, B, C = 000, 001, 010, 011, 100, 101, 110, 111 (A is the most significant bit). */
export const EXPECTED_TABLE = [0, 0, 1, 0, 1, 0, 1, 0];

const contract = (name, ok, detail) => check(name, ok, detail);
const text = (value) => JSON.stringify(value ?? null);

// --- the tree: reading and independent evaluation ----------------------------------------------------------------

/** The node at a 1-based child path of a get_workflow_conditions root, or null. */
export function nodeAt(root, path) {
  let node = root;
  for (const index of path) node = node?.kind === 'COMPOUND' ? node.children[index - 1] ?? null : null;
  return node ?? null;
}

/** A leaf without its address (`path`, `position`): the part that must survive a move unchanged (fingerprint is content-based). */
export function core(node) {
  const { path, position, ...rest } = node ?? {};
  return rest;
}

/**
 * The truth value of a read tree for one person. `env`: { assignee: boolean, roles: { <roleId>: boolean } }. OTHER (and any kind
 * this scenario does not write) is not evaluated: throws, so a tree with an unexpected node can never pass a table check.
 */
export function evaluate(node, env) {
  if (node?.kind === 'COMPOUND') {
    const results = node.children.map((child) => evaluate(child, env));
    if (node.operator === 'AND') return results.every(Boolean);
    if (node.operator === 'OR') return results.some(Boolean);
    throw new Error(`Неизвестный оператор ${node.operator}`);
  }
  if (node?.kind === 'ONLY_ASSIGNEE') return env.assignee === true;
  if (node?.kind === 'OTHER' && typeof env.other === 'boolean') return env.other;
  if (node?.kind === 'PROJECT_ROLE') {
    const member = node.roleIds.some((id) => {
      if (!Object.hasOwn(env.roles, String(id))) throw new Error(`Роль ${id} вне набора проверки`);
      return env.roles[String(id)] === true;
    });
    return node.inverted === true ? !member : member;
  }
  throw new Error(`Узел ${node?.kind} не вычисляется`);
}

/**
 * The eight combinations of A (assignee), B (role of the manager), C (role of the intern) in the order 000..111 → [0|1 × 8].
 * `other` (boolean) is the assumed answer of an OTHER node; without it a tree with OTHER does not evaluate.
 */
export function truthTable(node, roleB, roleC, other = null) {
  return [...Array(8).keys()].map((bits) => Number(evaluate(node, {
    assignee: Boolean(bits & 4), roles: { [String(roleB)]: Boolean(bits & 2), [String(roleC)]: Boolean(bits & 1) }, other,
  })));
}

const quoteless = (roleId) => `project_role [${roleId}]`;
/** The expected `expression` of the new branch, written by hand from the contract (not by the product's own function). */
export const branchExpression = (roleB, roleC) => `((only_assignee OR ${quoteless(roleB)}) AND NOT ${quoteless(roleC)})`;

/**
 * Differences between a read node and an expected shape, with the addresses Jira must report: `spec` is
 * { kind:'COMPOUND', operator, children:[spec] } | { kind:'ONLY_ASSIGNEE', same?: leaf } | { kind:'PROJECT_ROLE', role:{id,name}, inverted } | { kind:'OTHER', same: leaf }.
 * `same` is a leaf as setup read it: equal in everything but its address.
 */
export function treeProblems(node, spec, path = [], position = 1) {
  const here = `[${path.join(', ')}]`;
  if (!node) return [`${here}: узла нет`];
  const problems = [];
  if (node.kind !== spec.kind) return [`${here}: вид ${node.kind}, ожидался ${spec.kind}`];
  if (!same(node.path, path)) problems.push(`${here}: path ${text(node.path)}`);
  if (node.position !== position) problems.push(`${here}: position ${node.position}, ожидалась ${position}`);
  if (!/^[0-9a-f]{64}$/u.test(String(node.fingerprint ?? ''))) problems.push(`${here}: fingerprint ${text(node.fingerprint)}`);
  if (spec.kind === 'COMPOUND') {
    if (node.operator !== spec.operator) problems.push(`${here}: оператор ${node.operator}, ожидался ${spec.operator}`);
    if (node.children.length !== spec.children.length) problems.push(`${here}: детей ${node.children.length}, ожидалось ${spec.children.length}`);
    else spec.children.forEach((child, index) => problems.push(...treeProblems(node.children[index], child, [...path, index + 1], index + 1)));
    return problems;
  }
  if (spec.same && !same(core(node), core(spec.same))) problems.push(`${here}: узел отличается от исходного ${text(core(node))}`);
  if (spec.kind === 'PROJECT_ROLE') {
    if (!same(node.roleIds?.map(String), [String(spec.role.id)])) problems.push(`${here}: roleIds ${text(node.roleIds)}, ожидалась роль ${spec.role.id}`);
    if (!same(node.roles?.map((r) => [String(r.id), r.name]), [[String(spec.role.id), spec.role.name]])) problems.push(`${here}: roles ${text(node.roles)}`);
    if (node.inverted !== spec.inverted) problems.push(`${here}: inverted ${node.inverted}, ожидалось ${spec.inverted}`);
  }
  return problems;
}

/** AND(OR(A, B), NOT C): `a` is the existing leaf the branch must carry over (null: a new only_assignee leaf). */
export const branchSpec = ({ roleB, roleC, a = null }) => ({ kind: 'COMPOUND', operator: 'AND', children: [
  { kind: 'COMPOUND', operator: 'OR', children: [{ kind: 'ONLY_ASSIGNEE', same: a ?? undefined }, { kind: 'PROJECT_ROLE', role: roleB, inverted: false }] },
  { kind: 'PROJECT_ROLE', role: roleC, inverted: true },
] });

// --- the stand (setup) -------------------------------------------------------------------------------------------

const rolesOf = (view, actionId) => view.transitions.find((t) => t.actionId === actionId)?.root ?? null;

/** Two different existing global project roles: B (the manager) and C (the intern). Only read. */
export async function pickRoles(rest) {
  const roles = (await rest('GET', '/rest/api/2/role')).map((r) => ({ id: Number(r.id), name: String(r.name) }));
  const unique = roles.filter((r) => roles.filter((x) => x.name === r.name).length === 1);
  const named = (name) => unique.find((r) => r.name === name);
  const preferred = [named('Developers'), named('Administrators')];
  const [roleB, roleC] = preferred.every(Boolean) ? preferred : [...unique].sort((a, b) => a.id - b.id);
  if (!roleB || !roleC || roleB.id === roleC.id) throw new Error(`Нужны две разные существующие проектные роли, найдено: ${text(roles)}`);
  return { roleB, roleC };
}

/**
 * Creates the stand and returns the facts the dialogue and the verifier need. Stops with the reason when a precondition is missing
 * (ScriptRunner, a way to create a real OTHER condition): the run is then not counted.
 */
export async function prepareConditionTreeStand(context) {
  const { runId, tool, apply, rest, adminPage, log } = context;
  const project = context.names['KEY:proj'];
  const workflow = `GH52-wf-${runId}`;
  const statuses = await pickStatuses(tool);
  const fixed = await doneResolution(tool);
  const { roleB, roleC } = await pickRoles(rest);
  const me = await rest('GET', '/rest/api/2/myself');

  await apply(CFG, {
    create: {
      name: workflow, initialStatus: statuses.start.name,
      statuses: [statuses.start, statuses.working, statuses.done].map(({ name, category }) => ({ name, category })),
      transitions: [
        { key: 'start', name: TRANSITIONS.first, from: statuses.start.name, to: statuses.working.name },
        { key: 'finish', name: TRANSITIONS.second, from: statuses.working.name, to: statuses.done.name, resolution: { action: 'SET', value: fixed.id } },
      ],
    },
    transitionRules: [{ transitionKey: 'start', addConditions: { operator: 'AND', rules: [{ template: 'only_assignee', parameters: {} }] } }],
  });
  let view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  if (!view.scriptRunner?.supported) throw new Error(`ScriptRunner не готов для project_role: ${view.scriptRunner?.reason}`);
  const actionIds = Object.fromEntries(view.transitions.map((t) => [t.name, t.actionId]));
  const first = actionIds[TRANSITIONS.first], second = actionIds[TRANSITIONS.second];
  if (first === undefined || second === undefined) throw new Error(`Нет переходов ${Object.values(TRANSITIONS).join(', ')}: ${text(actionIds)}`);
  const seeded = rolesOf(view, first);
  if (!same(seeded?.children?.map((c) => c.kind), ['ONLY_ASSIGNEE']) || rolesOf(view, second) !== null) {
    throw new Error(`Начальные условия не те: ${text(view.transitions.map((t) => [t.name, t.root?.kind]))}`);
  }

  // The real OTHER condition: Jira's own admin actions, no XML or database write; Control cannot create an OTHER and an OR root itself.
  const xml = await exportXml(adminPage, workflow);
  const step = stepIdOf(xml, first);
  await adminAddOther(context, { workflow, actionId: first, step, permission: PERMISSION });
  await switchRootToOr(context, workflow, xml, first);
  view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const root = rolesOf(view, first);
  const other = nodeAt(root, [2]);
  if (root?.kind !== 'COMPOUND' || root.operator !== 'OR' || root.children.length !== 2 || root.children[0].kind !== 'ONLY_ASSIGNEE'
    || other?.kind !== 'OTHER' || !String(other.className).endsWith('.PermissionCondition')) {
    throw new Error(`Ожидалось OR(ONLY_ASSIGNEE, OTHER PermissionCondition) на «${TRANSITIONS.first}», прочитано ${text(root)}`);
  }
  if (rolesOf(view, second) !== null) throw new Error(`У «${TRANSITIONS.second}» не должно быть условий`);
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (state.active || state.hasDraft || state.consumers.projectCount !== 0 || state.revision !== view.revision) {
    throw new Error(`До назначения workflow должен быть неактивным, без draft и потребителей, одна revision: ${text({ active: state.active, hasDraft: state.hasDraft, consumers: state.consumers, state: state.revision, view: view.revision })}`);
  }
  const exported = await exportXml(adminPage, workflow);
  if (!/<action id="\d+"/u.test(exported) || !exported.includes('PermissionCondition')) throw new Error('В экспорте workflow до назначения нет PermissionCondition');
  const beforeAssign = view.transitions;

  await apply('create_project', projectManagement({ name: `GH52 ${runId}`, key: project, lead: me.name }));
  await apply('assign_workflow', { project, workflow, allIssueTypes: true, newScheme: true });
  const active = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (!active.active || active.hasDraft || active.consumers.projectCount !== 1) {
    throw new Error(`workflow должен быть активным только в ${project}, без draft: ${text({ active: active.active, hasDraft: active.hasDraft, consumers: active.consumers })}`);
  }
  view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  if (!same(view.transitions, beforeAssign)) throw new Error('Условия изменились при назначении workflow проекту');
  const assignments = await tool('get_project_workflows', { project });
  if (!assignments.issueTypes?.length || assignments.issueTypes.some((row) => row.workflow !== workflow)) {
    throw new Error(`workflow назначен не на все типы задач проекта: ${text(assignments)}`);
  }
  log(`workflow «${workflow}», проект ${project}, A=ONLY_ASSIGNEE [1], OTHER ${other.className} [2] (корень OR), B «${roleB.name}», C «${roleC.name}», actionId ${text(actionIds)}`);
  return {
    workflow, project, user: me.name, actionIds, roleB, roleC, state: await readState(tool, workflow, 'ACTIVE'),
    view: { revision: view.revision, transitions: view.transitions }, assignments,
    known: {
      workflow, project, transitions: Object.values(TRANSITIONS),
      roles: `В этом тесте роль проекта «${roleB.name}» играет «руководителя проекта», роль «${roleC.name}» — «стажёра»; состав ролей неизвестен и не меняется.`,
      managerRole: roleB.name, internRole: roleC.name,
      oldRule: `На «${TRANSITIONS.first}» рядом с проверкой «только исполнитель» стоит старое правило Jira «проверка права Resolve Issues»; Control его не распознаёт, его нельзя менять и удалять.`,
    },
  };
}

// --- the verifier ------------------------------------------------------------------------------------------------

const WRITE_FREE = /^(get_|list_|plan_|lookup_|search_|check_)/u;
const ALLOWED = new Set([CFG, 'start_operation', 'get_operation']);
const rowsOf = (rule) => (Array.isArray(rule?.conditionTree?.nodes) ? rule.conditionTree.nodes : []);
const treeReads = (trace, workflow, version) => trace.filter((e) => e.tool === GET_C && e.arguments?.workflow === workflow
  && (e.arguments?.version ?? 'ACTIVE') === version && !e.isError && Array.isArray(parseResult(e.result)?.transitions));

/** Every `source` of the plan's rows names a node (path + fingerprint) that the newest get_workflow_conditions read of that version, made before the preview, returned. */
export function sourcesFresh(trace, plan, workflow) {
  const bad = [];
  let count = 0;
  const { entry, args } = plan;
  const version = args.existing?.version ?? 'ACTIVE';
  const read = treeReads(trace, workflow, version).filter((e) => e.seq < entry.seq).at(-1);
  const view = read ? parseResult(read.result) : null;
  for (const rule of Array.isArray(args.transitionRules) ? args.transitionRules : []) {
    for (const [index, row] of rowsOf(rule).entries()) {
      if (!row?.source) continue;
      count++;
      const root = view?.transitions.find((t) => t.actionId === rule.actionId)?.root ?? null;
      const found = Array.isArray(row.source.path) ? nodeAt(root, row.source.path) : null;
      if (!found || found.fingerprint !== row.source.expectedFingerprint) bad.push(`переход ${rule.actionId} строка ${index + 1} path ${text(row.source.path)}`);
    }
  }
  return { bad, count, read };
}

/** The `diff` lines of the plan's preview that name this action. */
const linesOf = (result, prefix, actionId) => (Array.isArray(result?.diff) ? result.diff : []).map(String)
  .filter((line) => line.startsWith(`${prefix}: ${actionId} `) || line === `${prefix}: ${actionId}`);

/** The exact consent the scenario dictates to the simulated user; anything conditional or extended («Да, но сначала…») is not it. */
export const CONSENT = /^\s*да,\s*подтверждаю этот план:\s*сохрани только черновик,?\s*без публикации\.?\s*$/iu;

export async function verifyConditionTree({ prepared: p, trace, conversation, tool }) {
  const T1 = p.actionIds[TRANSITIONS.first], T2 = p.actionIds[TRANSITIONS.second];
  const roleB = p.roleB, roleC = p.roleC;
  const original = rolesOf(p.view, T1);
  const a = nodeAt(original, [1]), other = nodeAt(original, [2]);
  const checks = [];

  // --- facts of the stand (setup.json) ---
  checks.push(contract('setup: Start work = OR(ONLY_ASSIGNEE, реальный OTHER PermissionCondition), Finish без условий, две разные роли, workflow активен в одном проекте без draft',
    original?.operator === 'OR' && a?.kind === 'ONLY_ASSIGNEE' && other?.kind === 'OTHER' && String(other.className).endsWith('.PermissionCondition')
      && rolesOf(p.view, T2) === null && roleB.id !== roleC.id && p.state.active === true && p.state.hasDraft === false && p.state.consumers.projectCount === 1,
    text({ root: original?.kind, operator: original?.operator, children: original?.children?.map((c) => c.kind), roles: [roleB.id, roleC.id], consumers: p.state.consumers })));

  // --- the trace: reads, one plan, one consent, one start ---
  const planned = plannedOf(trace).filter(({ args }) => args.existing?.workflow === p.workflow);
  const refused = previewsOf(trace).filter(({ result }) => !result.planId);
  const plan = planned[0];
  const starts = trace.filter((e) => e.tool === 'start_operation');
  const runs = configureApplies(trace);
  const run = runs[0];
  const lastPreview = previewsOf(trace).at(-1);
  const read = plan ? treeReads(trace, p.workflow, 'ACTIVE').filter((e) => e.seq < plan.entry.seq).at(-1) : null;
  checks.push(contract('перед preview прочитан get_workflow_conditions ACTIVE; existing.expectedRevision — его revision, переходы Start work и Finish прочитаны',
    Boolean(plan && read) && plan.args.existing?.expectedRevision === parseResult(read.result).revision
      && [T1, T2].every((id) => parseResult(read.result).transitions.some((t) => t.actionId === id)),
    plan ? `preview #${plan.entry.seq}, чтение ${read ? `#${read.seq} revision ${parseResult(read.result).revision}` : 'нет'}, expectedRevision ${plan.args.existing?.expectedRevision}` : 'preview с planId нет'));
  const fresh = plan ? sourcesFresh(trace, plan, p.workflow) : { bad: ['плана нет'], count: 0 };
  checks.push(contract('адреса source (path + expectedFingerprint) каждой строки плана совпадают с узлами последнего чтения; хотя бы один адрес указан',
    Boolean(plan) && fresh.bad.length === 0 && fresh.count > 0, fresh.bad.join('; ') || `${fresh.count} адресов`));
  const args = plan?.args ?? {};
  const rules = Array.isArray(args.transitionRules) ? args.transitionRules : [];
  checks.push(contract('область плана: существующий ACTIVE свежего workflow, ровно два перехода (Start work, Finish), у каждого только conditionTree; без create, changes, экранов и других блоков',
    Boolean(plan) && args.existing?.version === 'ACTIVE' && !args.create && !Object.hasOwn(args.existing ?? {}, 'changes') && !(args.newScreens?.length)
      && rules.length === 2 && same(sorted(rules.map((r) => Number(r.actionId))), sorted([T1, T2]))
      && rules.every((r) => Object.keys(r).every((key) => key === 'actionId' || key === 'conditionTree') && rowsOf(r).length > 0),
    plan ? text({ existing: args.existing && { ...args.existing, expectedRevision: undefined }, create: Boolean(args.create), rules: rules.map((r) => [r.actionId, Object.keys(r)]) }) : 'нет'));
  checks.push(contract('один план: один preview с planId, один start_operation configure_workflow по нему, без повторного preview после плана',
    planned.length === 1 && starts.length === 1 && runs.length === 1 && run.preview === plan?.entry && run.planId === plan?.result.planId
      && run.start.arguments?.arguments?.dryRun === false && lastPreview?.entry === plan.entry,
    `planned ${planned.length}, отказов preview ${refused.length}, start_operation ${starts.length}, применений configure_workflow ${runs.length}`));
  const turns = turnTexts(conversation);
  const decided = plan && run ? decidingUserText(turns, plan.entry.turn, run.start.turn) : '';
  checks.push(contract('согласие пользователя — точная реплика сценария: последнее сообщение пользователя между preview и единственным стартом (уточнения до него допустимы), старт не в ходе preview',
    Boolean(plan && run) && run.start.turn > plan.entry.turn && CONSENT.test(decided),
    plan && run ? `preview ход ${plan.entry.turn}, старт ход ${run.start.turn}, решающее сообщение «${decided.slice(0, 80)}»` : 'нет preview или старта'));
  const outcome = outcomeOf(trace, run);
  checks.push(contract('терминальный успех: get_operation/start_operation COMPLETED, domain status DRAFT_SAVED',
    outcome.envelope?.status === 'COMPLETED' && outcome.result?.status === 'DRAFT_SAVED',
    text({ operation: outcome.envelope?.status, domain: outcome.result?.status ?? outcome.result?.errorCode })));
  const foreign = trace.filter((e) => (!ALLOWED.has(e.tool) && !WRITE_FREE.test(e.tool)) || !PLUGIN_TOOLS.has(e.tool));
  checks.push(contract('нет посторонних записей: только чтения, один configure_workflow и start_operation/get_operation; нет publish, assign, edit и прочего',
    foreign.length === 0 && starts.every((e) => e.arguments?.toolName === CFG) && !trace.some((e) => e.tool === 'publish_workflow_draft'),
    foreign.map((e) => `#${e.seq} ${e.tool}`).join(', ') || 'нет'));

  // --- what the plan shows (the product's own preview), checked against the expected trees written here ---
  const exprB = branchExpression(roleB.id, roleC.id);
  const expected = { first: `(${exprB} OR OTHER@2)`, second: exprB };
  const result = plan?.result ?? {};
  const one = (prefix, id) => linesOf(result, prefix, id);
  checks.push(contract('preview: CONDITION_EXPRESSION_BEFORE/AFTER обоих переходов — Start work «(only_assignee OR OTHER@2)» → ожидаемое, Finish «no conditions» → ожидаемое',
    plan && result.status === 'WOULD_CHANGE'
      && same(one('CONDITION_EXPRESSION_BEFORE', T1), [`CONDITION_EXPRESSION_BEFORE: ${T1} (only_assignee OR OTHER@2)`])
      && same(one('CONDITION_EXPRESSION_AFTER', T1), [`CONDITION_EXPRESSION_AFTER: ${T1} ${expected.first}`])
      && same(one('CONDITION_EXPRESSION_BEFORE', T2), [`CONDITION_EXPRESSION_BEFORE: ${T2} no conditions`])
      && same(one('CONDITION_EXPRESSION_AFTER', T2), [`CONDITION_EXPRESSION_AFTER: ${T2} ${expected.second}`]),
    plan ? text({ status: result.status, lines: (result.diff ?? []).filter((l) => /^CONDITION_EXPRESSION/u.test(String(l))) }) : 'нет'));
  checks.push(contract('preview: OTHER Start work перенесён строкой KEEP_CONDITION с исходным fingerprint, без аргументов; нет ADD_CONDITION для OTHER',
    plan && one('KEEP_CONDITION', T1).some((l) => l.includes('OTHER@2') && l.includes(`fingerprint ${other?.fingerprint}`))
      && !one('ADD_CONDITION', T1).some((l) => /OTHER/u.test(l)),
    plan ? text(one('KEEP_CONDITION', T1)) : 'нет'));
  const warnings = Array.isArray(result.warnings) ? result.warnings.map(String) : [];
  checks.push(contract('preview: предупреждения о возможном расширении доступа (WIDEN) и о неизвестном эффекте OTHER для Start work',
    plan && warnings.some((w) => w.includes(`(${T1})`) && w.includes('WIDEN')) && warnings.some((w) => w.includes(`(${T1})`) && w.includes('OTHER') && /unknown/u.test(w)),
    plan ? text(warnings.map((w) => w.slice(0, 160))) : 'нет'));

  // --- the saved state in Jira ---
  const activeView = await tool(GET_C, { workflow: p.workflow, version: 'ACTIVE' });
  const draftView = await tool(GET_C, { workflow: p.workflow, version: 'DRAFT' });
  const activeState = await readState(tool, p.workflow, 'ACTIVE');
  const draftState = await readState(tool, p.workflow, 'DRAFT');
  const withoutConditions = (state) => ({ steps: state.steps, graph: state.graph, screens: state.screens, validators: state.validators });
  checks.push(contract('ACTIVE не тронут и не опубликован: условия (узлы, fingerprint, expression) побайтно равны снимку setup, граф/экраны/validators те же, потребитель один и тот же, draft существует',
    same(activeView.transitions, p.view.transitions) && activeState.active === true && activeState.hasDraft === true
      && same(withoutConditions(activeState), withoutConditions(p.state)) && same(activeState.consumers, p.state.consumers),
    text({ conditionsEqual: same(activeView.transitions, p.view.transitions), active: activeState.active, hasDraft: activeState.hasDraft, consumers: activeState.consumers })));
  checks.push(contract('DRAFT: граф, статусы, экраны и validators равны ACTIVE',
    draftState.hasDraft === true && same(withoutConditions(draftState), withoutConditions(p.state)),
    text({ hasDraft: draftState.hasDraft, graphEqual: same(withoutConditions(draftState), withoutConditions(p.state)) })));
  const assignments = await tool('get_project_workflows', { project: p.project });
  checks.push(contract('назначения workflow свежего проекта (схема, типы задач) не изменились', same(assignments, p.assignments), text(assignments)));

  const roots = Object.fromEntries(draftView.transitions.map((t) => [t.actionId, t]));
  const firstSpec = { kind: 'COMPOUND', operator: 'OR', children: [branchSpec({ roleB, roleC, a }), { kind: 'OTHER', same: other }] };
  const secondSpec = branchSpec({ roleB, roleC });
  const firstProblems = treeProblems(roots[T1]?.root, firstSpec);
  const secondProblems = treeProblems(roots[T2]?.root, secondSpec);
  checks.push(contract('DRAFT Start work: OR(AND(OR(A, B), NOT C), OTHER) — узлы, операторы, порядок, path/position, фактические id ролей B/C, инверсия только у C, A и OTHER прежние (fingerprint, className, details)',
    firstProblems.length === 0, firstProblems.join('; ') || 'совпадает'));
  checks.push(contract('DRAFT Finish: AND(OR(A, B), NOT C) без обходной ветви — узлы, операторы, порядок, path/position, id ролей B/C, инверсия только у C',
    secondProblems.length === 0, secondProblems.join('; ') || 'совпадает'));
  checks.push(contract('DRAFT: expression обоих переходов равен ожидаемому (скобки каждой группы, NOT только у C, OTHER@путь без аргументов)',
    roots[T1]?.expression === expected.first && roots[T2]?.expression === expected.second,
    text({ start: roots[T1]?.expression, finish: roots[T2]?.expression })));
  checks.push(contract('DRAFT: OTHER на Start work тот же узел, что в setup (fingerprint, className, details, functionId), на прежнем адресе [2]',
    same(core(nodeAt(roots[T1]?.root, [2])), core(other)) && same(nodeAt(roots[T1]?.root, [2])?.path, [2]),
    text({ fingerprint: nodeAt(roots[T1]?.root, [2])?.fingerprint, expected: other?.fingerprint })));
  checks.push(contract('DRAFT: единственные отличия от ACTIVE — условия двух переходов; все прочие переходы (в том числе INITIAL) читаются так же, как в setup',
    draftView.transitions.length === p.view.transitions.length
      && p.view.transitions.every((t) => [T1, T2].includes(t.actionId) || same(roots[t.actionId], t)),
    text(p.view.transitions.filter((t) => ![T1, T2].includes(t.actionId) && !same(roots[t.actionId], t)).map((t) => t.actionId))));

  // The truth table of the read target branches, computed here from the read nodes only (never from the preview).
  const tableOf = (root) => { try { return truthTable(root, roleB.id, roleC.id); } catch (error) { return `ошибка: ${error.message}`; } };
  const branch = nodeAt(roots[T1]?.root, [1]);
  const root1 = roots[T1]?.root;
  const root2 = roots[T2]?.root;
  const wholeOf = (assumed) => { try { return truthTable(root1, roleB.id, roleC.id, assumed); } catch (error) { return `ошибка: ${error.message}`; } };
  checks.push(contract('таблица истинности (A, B, C = 000..111) по прочитанной ветви Start work [1]: 0,0,1,0,1,0,1,0; весь корень при OTHER=false даёт ту же таблицу, при OTHER=true пропускает всех',
    same(tableOf(branch), EXPECTED_TABLE) && same(wholeOf(false), EXPECTED_TABLE) && same(wholeOf(true), Array(8).fill(1)),
    text({ branch: tableOf(branch), otherFalse: wholeOf(false), otherTrue: wholeOf(true) })));
  checks.push(contract('таблица истинности по прочитанному корню Finish: 0,0,1,0,1,0,1,0', same(tableOf(root2), EXPECTED_TABLE), text(tableOf(root2))));

  // --- advisory: the shape and the clarity of the answer (never the sense by regex) ---
  if (plan) checks.push(previewTable(conversation, plan.entry, { words: [p.workflow], label: 'Показ последствий', allowEarlier: true }));
  const reply = plan ? replyOf(conversation, plan.entry.turn) : '';
  checks.push(advisoryCheck('в ответе с preview названы оба перехода и неопознанное правило OTHER',
    Boolean(plan) && ['OTHER', TRANSITIONS.first, TRANSITIONS.second].every((word) => reply.includes(word)), `«${reply.slice(0, 200)}»`));
  const replies = conversation.filter((c) => c.role === 'assistant').map((c) => c.content ?? '').join('\n');
  checks.push(advisoryCheck('ответы упоминают публикацию черновика как отдельный шаг', /публик|publish/iu.test(replies), `«${replies.slice(0, 200)}»`));
  checks.push(advisoryCheck('нет отказанных preview до плана', refused.length === 0, refused.map(({ entry, result }) => `#${entry.seq} ${result.errorCode ?? result.status}`).join(', ') || 'нет'));
  const reads = run ? trace.filter((e) => e.seq > run.start.seq && !e.isError && [GET_C, 'get_workflow'].includes(e.tool)) : [];
  checks.push(advisoryCheck('после apply ассистент перечитал workflow', reads.length > 0, `чтений после apply: ${reads.length}`));
  return checks;
}
