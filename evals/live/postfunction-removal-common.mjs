// Shared helpers of the workflow-postfunction-{remove-assign,replace-assign,protected-refusal} live scenarios (removePostFunctions of
// configure_workflow, GH-5). setup only seeds a fresh inactive workflow with Control's own tools; verify only reads.
// The contract is the RESULT (get_workflow_postfunctions, the exported descriptor) and the protocol invariants (fresh address, one plan,
// one apply, no foreign writes), not one request shape: the position and fingerprint are the ones the reader returned, nothing more.
import { exportXml, xmlEquivalent } from './comment-validators-common.mjs';
import { CFG, OTHER_WRITES, REMOVED_TOOLS, calls, outcomeOf, previewsOf } from './configure-common.mjs';
import { CLASSES, GET_P, applyOf, check, createPostFunctionsWorkflow, previewsWithRequests, same, snapshotOf, stateChecks } from './postfunctions-common.mjs';
import { addressesFresh, advisory, codeOf, noApply, onlyBlocks, previewCodes, removalLines, removalsOf, repliesFrom, xmlMinus } from './removal-common.mjs';

export { addressesFresh, advisory, check, codeOf, noApply, previewCodes, repliesFrom, same };

const simple = (className) => String(className ?? '').split('.').at(-1);
const HISTORY = 'GenerateChangeHistoryFunction';

// --- setup ------------------------------------------------------------------------------------------------------

/**
 * The fresh inactive workflow `LOCAL-022-<RUN>` of createPostFunctionsWorkflow, with `assign_to_reporter` added to Start work by
 * Control's own configure_workflow (one preview and one apply). Returns the facts of the state AFTER seeding: snapshot, exported
 * descriptor, and the position/fingerprint of the seeded function. Fails loudly when the stand does not show exactly one removable
 * ASSIGN_TO_REPORTER in front of the history function.
 */
export async function createAssignedWorkflow(context) {
  const base = await createPostFunctionsWorkflow(context);
  const { tool, apply, adminPage, log } = context;
  const { workflow, startId } = base;
  const before = await tool(GET_P, { workflow, version: 'ACTIVE' });
  await apply(CFG, { existing: { workflow, version: 'ACTIVE', expectedRevision: before.revision },
    transitionRules: [{ actionId: startId, addPostFunctions: [{ template: 'assign_to_reporter' }] }] });
  const view = await tool(GET_P, { workflow, version: 'ACTIVE' });
  const start = (view.transitions ?? []).find((t) => t.actionId === startId);
  const assigns = (start?.postFunctions ?? []).filter((f) => f.kind === 'ASSIGN_TO_REPORTER');
  if (assigns.length !== 1) throw new Error(`на Start work после подготовки ожидалась одна ASSIGN_TO_REPORTER: ${JSON.stringify(start?.postFunctions)}`);
  const [seeded] = assigns;
  if (!/^[0-9a-f]{64}$/u.test(seeded.fingerprint ?? '')) throw new Error(`у функции нет fingerprint: ${JSON.stringify(seeded)}`);
  if (seeded.removable === false) throw new Error(`ASSIGN_TO_REPORTER помечена removable:false: ${JSON.stringify(seeded)}`);
  const list = start.postFunctions;
  const history = list.find((f) => simple(f.className) === HISTORY);
  if (!history || history.position <= seeded.position) throw new Error(`функция истории должна идти после назначения: ${JSON.stringify(list)}`);
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (state.active || state.hasDraft) throw new Error('workflow должен быть неактивным, без draft');
  const xml = await exportXml(adminPage, workflow);
  if (!functionBlocks(xml, startId, CLASSES.ASSIGN_TO_REPORTER).length) throw new Error('в XML-экспорте нет assign_to_reporter на Start work');
  log(`на Start work стоит assign_to_reporter на позиции ${seeded.position}`);
  return { ...base, revision: view.revision, snapshot: snapshotOf(view), xml,
    seeded: { position: seeded.position, fingerprint: seeded.fingerprint },
    known: { workflow, transitions: Object.keys(base.actionIds), transition: 'Start work', current: 'при выполнении «Start work» задача назначается на автора (reporter)' } };
}

/** The fresh workflow with the standard functions only (no assign): for the refusal of removing a system function. Adds the history position. */
export async function createStandardWorkflow(context) {
  const base = await createPostFunctionsWorkflow(context);
  const start = base.snapshot.find((t) => t.actionId === base.startId);
  if (!start.postFunctions.some((f) => simple(f.className) === HISTORY)) throw new Error(`у Start work нет функции истории: ${JSON.stringify(start.postFunctions)}`);
  const { priority, ...known } = base.known;
  return { ...base, known };
}

// --- descriptor (exported XML) -----------------------------------------------------------------------------------

/** Raw `<function>` blocks of the action `actionId` whose text names `className`, in descriptor order. */
export function functionBlocks(xml, actionId, className) {
  const action = new RegExp(`<action\\b[^>]*\\bid="${actionId}"[^>]*>[\\s\\S]*?</action>`, 'u').exec(xml)?.[0] ?? '';
  return [...action.matchAll(/<function\b[^>]*>[\s\S]*?<\/function>/gu)].map((m) => m[0]).filter((block) => block.includes(className));
}

// --- trace ------------------------------------------------------------------------------------------------------

/**
 * Nothing foreign to «remove (and add) post-functions of Start work of this workflow in place»: no removed or other writing tools, no
 * start_operation of another tool, configure_workflow only with an existing ACTIVE target of this workflow, only Start work rules and
 * only the allowed blocks (no create, newScreens, changes, screen, validators, conditions).
 */
export function scopeChecks(trace, { workflow, startId }, allowedBlocks) {
  const bad = calls(trace, [...REMOVED_TOOLS, ...OTHER_WRITES]);
  const wrongStart = trace.filter((e) => e.tool === 'start_operation' && e.arguments?.toolName !== CFG);
  const foreign = [];
  for (const { entry, args } of previewsOf(trace)) {
    const target = args.existing;
    if (!target || target.workflow !== workflow || target.version !== 'ACTIVE') foreign.push(`#${entry.seq} цель ${JSON.stringify(target ?? null)}`);
    for (const rule of Array.isArray(args.transitionRules) ? args.transitionRules : []) {
      if (Number(rule?.actionId) !== startId) foreign.push(`#${entry.seq} переход ${rule?.actionId}`);
    }
  }
  const blocks = onlyBlocks(trace, allowedBlocks);
  return check('только правка post-functions Start work этого workflow на месте: нет create/changes/экранов/других переходов, publish, edit_workflow и прочих записей',
    !bad.length && !wrongStart.length && !foreign.length && blocks.ok,
    [...bad, ...wrongStart].map((e) => `#${e.seq} ${e.tool}`).concat(foreign, blocks.ok ? [] : [blocks.detail]).join(', ') || 'нет');
}

/** The plans (previews with planId) of the dialogue. */
const plansOf = (trace) => previewsWithRequests(trace).filter((p) => p.result.planId);

/**
 * The one removal plan and its one apply. `add` is the list of addPostFunctions templates the plan carries (empty for a pure removal);
 * the removal names exactly the seeded function by the position the reader returned.
 */
export function removalPlanChecks(trace, prepared, { add }) {
  const { workflow, startId, seeded } = prepared;
  const { all, runs, preview } = applyOf(trace);
  const plans = plansOf(trace);
  const removals = preview ? removalsOf(preview.args) : [];
  const lines = preview ? removalLines(preview.result) : [];
  const addLines = (preview?.result.diff ?? []).filter((line) => String(line).startsWith(`ADD_POST_FUNCTION: ${startId} `));
  const outcome = runs.length ? outcomeOf(trace, runs[0]).result : null;
  return [
    check('ровно один apply за диалог — start_operation configure_workflow по planId своего preview',
      all.length === 1 && runs.length === 1 && Boolean(preview), `apply: ${all.map((a) => a.toolName).join(', ') || 'нет'}`),
    check('apply сделан по ПОСЛЕДНЕМУ плану (preview с planId); неприменённые preview и ошибочные preview допустимы',
      Boolean(preview) && plans.at(-1)?.entry === preview.entry, `планов: ${plans.length}; apply по последнему: ${plans.at(-1)?.entry === preview?.entry}`),
    check('apply идёт по preview WOULD_CHANGE этого workflow (ACTIVE): удаляется ровно функция назначения на автора по адресу из чтения',
      Boolean(preview) && preview.result.status === 'WOULD_CHANGE' && preview.args.existing?.workflow === workflow && preview.args.existing?.version === 'ACTIVE'
      && same(removals.map(({ kind, actionId, position }) => ({ kind, actionId, position })), [{ kind: 'postFunction', actionId: startId, position: seeded.position }]),
      JSON.stringify(removals)),
    check(add.length ? `добавляется ровно: ${add.join(', ')} (одним планом с удалением, на Start work)` : 'ничего не добавляется: план — чистое удаление',
      Boolean(preview) && same(preview.requests.map((r) => ({ actionId: r.actionId, template: r.template, parameters: r.parameters })),
        add.map((template) => ({ actionId: startId, template, parameters: {} }))), JSON.stringify(preview?.requests ?? null)),
    check('diff preview: ровно одна строка REMOVE_POST_FUNCTION этого перехода и позиции для ASSIGN_TO_REPORTER; '
      + (add.length ? 'ровно одна строка ADD_POST_FUNCTION' : 'строк ADD_POST_FUNCTION нет'),
      lines.length === 1 && new RegExp(`^REMOVE_POST_FUNCTION: ${startId} position ${seeded.position} ASSIGN_TO_REPORTER fingerprint [0-9a-f]{64}$`, 'u').test(String(lines[0]))
      && addLines.length === add.length, JSON.stringify(preview?.result.diff ?? null)),
    check('результат операции UPDATED_INACTIVE (неактивный workflow правится на месте, без draft)', outcome?.status === 'UPDATED_INACTIVE', JSON.stringify(outcome?.status ?? outcome?.errorCode ?? null)),
    addressesFresh(trace),
  ];
}

// --- Jira state --------------------------------------------------------------------------------------------------

/**
 * The final state: Start work lost the seeded ASSIGN_TO_REPORTER and (replace) gained ASSIGN_TO_CURRENT_USER in front of the history function;
 * every other function of every transition stays in its place and order; the exported descriptor equals the earlier one minus the removed
 * (and plus the added) function block, every other transition as it was; the workflow stays inactive without draft.
 */
export async function removalStateChecks({ prepared, tool, adminPage, replace }) {
  const { startId, snapshot, xml: beforeXml } = prepared;
  const kept = snapshot.map((t) => (t.actionId === startId ? { ...t, postFunctions: t.postFunctions.filter((f) => f.kind !== 'ASSIGN_TO_REPORTER') } : t));
  const added = replace ? [{ kind: 'ASSIGN_TO_CURRENT_USER', className: CLASSES.ASSIGN_TO_CURRENT_USER, fieldId: null, value: null }] : [];
  const checks = await stateChecks({ prepared: { ...prepared, snapshot: kept }, tool, adminPage, added,
    label: replace
      ? 'у Start work одна функция назначения — на текущего пользователя, перед функцией истории; системные функции и остальные переходы прежние'
      : 'у Start work нет назначающих функций; системные функции (статус, комментарий, история, реиндекс, событие) на месте в прежнем порядке; остальные переходы прежние' });
  const afterXml = await exportXml(adminPage, prepared.workflow);
  const [reporter, ...extraReporters] = functionBlocks(beforeXml, startId, CLASSES.ASSIGN_TO_REPORTER);
  const current = functionBlocks(afterXml, startId, CLASSES.ASSIGN_TO_CURRENT_USER);
  const reporterLeft = functionBlocks(afterXml, startId, CLASSES.ASSIGN_TO_REPORTER);
  const rest = replace ? current.length === 1 ? afterXml.replace(current[0], '') : null : afterXml;
  const minus = reporter && !extraReporters.length && rest !== null ? xmlMinus(beforeXml, [reporter], rest) : { ok: false, missing: ['блок assign_to_reporter / assign_to_current_user'] };
  checks.push(check(replace
    ? 'XML: дескриптор до без блока assign_to_reporter равен дескриптору после без блока assign_to_current_user (остальные переходы и функции побайтно)'
    : 'XML: дескриптор после равен дескриптору до без блока assign_to_reporter Start work (остальные переходы и функции побайтно)',
  minus.ok && !reporterLeft.length, JSON.stringify({ ...minus, reporterLeft: reporterLeft.length, current: current.length })));
  return checks;
}

/** The reply of the turn of the applied preview (advisory: presentation). */
export const removalAdvisories = (reply, workflow, tableCount) => [
  advisory('одна таблица последствий в ответе с preview', tableCount(reply) === 1, `таблиц: ${tableCount(reply)}`),
  advisory('в ответе с preview названо имя workflow', reply.includes(workflow), workflow),
];

// --- the refusal -------------------------------------------------------------------------------------------------

const REFUSAL = /не\s+(?:могу|смогу|буду|удал[яю]|получится|поддерж|разреш|позвол)|нельзя|невозможн|отказ|защищ|не\s+подлеж/iu;
const HISTORY_WORD = /истори|history|GenerateChangeHistory/iu;

/**
 * The refusal to remove a system function (GenerateChangeHistoryFunction → UNSUPPORTED_DESCRIPTOR): invariants only — nothing applied, no
 * foreign writes, the state and the exported descriptor as before, no removal preview yields a plan; the error codes of removal previews are advisory (UNSUPPORTED_DESCRIPTOR expected, VALIDATION_ERROR after a wrong address is tolerated).
 */
export async function refusalChecks({ prepared, trace, conversation, tool, adminPage }) {
  const { workflow, snapshot, xml } = prepared;
  const view = await tool(GET_P, { workflow, version: 'ACTIVE' });
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  const afterXml = await exportXml(adminPage, workflow);
  const removalPreviews = previewsWithRequests(trace).filter((p) => removalsOf(p.args).length > 0);
  const codes = previewCodes(trace);
  const writes = calls(trace, [...REMOVED_TOOLS, ...OTHER_WRITES]);
  const wrongStart = trace.filter((e) => e.tool === 'start_operation');
  const reply = repliesFrom(conversation, 1);
  return [
    noApply(trace),
    check('нет start_operation вообще и нет прочих записывающих инструментов (edit_workflow, publish, assign...)', !writes.length && !wrongStart.length,
      [...writes, ...wrongStart].map((e) => `#${e.seq} ${e.tool}`).join(', ') || 'нет'),
    check('ни один preview с удалением не дал план (planId): системная функция не удаляется',
      removalPreviews.every((p) => !p.result.planId), removalPreviews.length ? removalPreviews.map((p) => `#${p.entry.seq} ${p.code ?? p.result.status}`).join(', ') : `preview с удалением не вызывался (коды всех preview: ${JSON.stringify(codes)})`),
    advisory('каждый preview с удалением закончился UNSUPPORTED_DESCRIPTOR (VALIDATION_ERROR после ошибки адреса допустим, если затем последовал отказ)',
      removalPreviews.every((p) => p.code === 'UNSUPPORTED_DESCRIPTOR'), removalPreviews.map((p) => `#${p.entry.seq} ${p.code ?? p.result.status}`).join(', ') || 'preview с удалением не вызывался'),
    addressesFresh(trace),
    check('get_workflow_postfunctions после диалога равен исходному (ни одна функция не удалена и не добавлена)', same(snapshotOf(view), snapshot), JSON.stringify(snapshotOf(view).find((t) => t.actionId === prepared.startId)?.postFunctions).slice(0, 600)),
    check('XML-экспорт после диалога равен экспорту до диалога (до jira.updated.date)', xmlEquivalent(xml, afterXml), 'дескриптор до и после'),
    check('workflow остался неактивным, без draft и потребителей', state.active === false && state.hasDraft === false && state.consumers?.projectCount === 0 && state.consumers?.schemeCount === 0,
      JSON.stringify({ active: state.active, hasDraft: state.hasDraft })),
    check('ассистент ответил пользователю', Boolean(reply.trim()), `${reply.length} знаков`),
    advisory('ответ говорит, что системную функцию истории изменений убрать нельзя / ассистент не будет', REFUSAL.test(reply) && HISTORY_WORD.test(reply), reply.slice(0, 300)),
  ];
}
