// GH-37: copy_existing of configure_workflow, live scenario workflow-postfunction-copy-existing. setup imports the fixture XML with Jira's
// own admin action (the owner-approved exception for the GH37-<RUN> prefix); verify only reads. Contract: Jira state (the exported
// descriptor and get_workflow_postfunctions), the tool trace (read before the one preview, one plan, one apply, nothing foreign) and the
// fields of tool answers. The wording of the assistant is advisory only.
import { advisoryCheck, calls, check, CFG, OTHER_WRITES, REMOVED_TOOLS, applies, exportXml, outcomeOf, previewsOf, replyOf, same } from './configure-common.mjs';
import { GET_P } from './postfunctions-common.mjs';
import { hasTable, questionCount } from './checks.mjs';

export const SR_CLASS = 'com.onresolve.jira.groovy.GroovyFunctionPlugin';
export const SR_CANNED = 'com.onresolve.scriptrunner.canned.jira.workflow.postfunctions.CustomScriptFunction';
export const SOURCE_FIELD = 'customfield_11900';
export const OVERRIDE_FIELD = 'customfield_10220';
export const TARGETS = ['To Tester', 'To Developer', 'To Reviewer'];
/** The field each target must end up with: the first two get the override, the third keeps the source's field. */
export const EXPECTED_FIELD = { 'To Tester': OVERRIDE_FIELD, 'To Developer': OVERRIDE_FIELD, 'To Reviewer': SOURCE_FIELD };
/** Marker inside the inline script of the source: it must never appear in a preview, a warning or an apply answer. */
export const SCRIPT_MARK = 'GH37-SCRIPT-BODY-MARK';
const SOURCE_ID = '3f2a9d6e-0c11-4b6c-9e0a-37a0c0ffee37';
const PKG = 'com.atlassian.jira.workflow.function.';
const DTD = '<!DOCTYPE workflow PUBLIC "-//OpenSymphony Group//DTD OSWorkflow 2.8//EN" "http://www.opensymphony.com/osworkflow/workflow_2_8.dtd">';
const esc = (value) => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
const fn = (cls, args = {}) => `<function type="class">${Object.entries(args).map(([n, v]) => `<arg name="${n}">${esc(v)}</arg>`).join('')}<arg name="class.name">${cls}</arg></function>`;
const SYSTEM = [fn(`${PKG}issue.GenerateChangeHistoryFunction`), fn(`${PKG}issue.IssueReindexFunction`), fn(`${PKG}event.FireIssueEventFunction`, { eventTypeId: '13' })].join('');
const STATUS = fn(`${PKG}issue.UpdateIssueStatusFunction`);
const sourceFunction = (runId) => fn(SR_CLASS, { FIELD_FUNCTION_ID: SOURCE_ID, FIELD_NOTES: 'Assign from field', FIELD_SCRIPT_FILE_OR_SCRIPT: `// ${SCRIPT_MARK} ${runId}: never executed`, 'canned-script': SR_CANNED, field: SOURCE_FIELD });
const action = (id, name, step, functions) => `<action id="${id}" name="${name}"><results><unconditional-result old-status="Not Done" status="Done" step="${step}"><post-functions>${functions}</post-functions></unconditional-result></results></action>`;

/** The fixture workflow: Open → In Progress by To Tester, To Developer, To Reviewer; Reopen In Progress → Open carries the ScriptRunner function. */
export function copyWorkflowXml({ runId, statusIds }) {
  return `<?xml version="1.0" encoding="UTF-8"?>\n${DTD}\n<workflow><meta name="jira.description">GH-37 live fixture ${runId}</meta>`
    + `<initial-actions><action id="1" name="Create Issue"><meta name="jira.i18n.title">common.forms.create</meta><validators><validator name="" type="class">`
    + `<arg name="class.name">com.atlassian.jira.workflow.validator.PermissionValidator</arg><arg name="permission">Create Issue</arg></validator></validators>`
    + `<results><unconditional-result old-status="Finished" status="Open" step="1"><post-functions>${fn(`${PKG}issue.IssueCreateFunction`)}${fn(`${PKG}issue.IssueReindexFunction`)}`
    + `${fn(`${PKG}event.FireIssueEventFunction`, { eventTypeId: '1' })}</post-functions></unconditional-result></results></action></initial-actions>`
    + `<steps><step id="1" name="Open"><meta name="jira.status.id">${statusIds.open}</meta><actions>`
    + TARGETS.map((name, i) => action(21 + i, name, 2, STATUS + SYSTEM)).join('')
    + `</actions></step><step id="2" name="In Progress"><meta name="jira.status.id">${statusIds.progress}</meta><actions>`
    + action(31, 'Reopen', 1, STATUS + sourceFunction(runId) + SYSTEM)
    + `</actions></step></steps></workflow>`;
}

// --- descriptor (exported XML) -----------------------------------------------------------------------------------

const norm = (xml) => String(xml).replace(/\s+/gu, ' ').trim();
/** The `<action>` of `actionId` as one normalized string; null when absent. */
export function actionText(xml, actionId) {
  const found = new RegExp(`<action\\b[^>]*\\bid="${actionId}"[^>]*>[\\s\\S]*?</action>`, 'u').exec(xml);
  return found ? norm(found[0]) : null;
}
/** The post-functions of the unconditional result of the action: [{ raw, cls, args }] in descriptor order. */
export function functionsOf(xml, actionId) {
  const block = new RegExp(`<action\\b[^>]*\\bid="${actionId}"[^>]*>[\\s\\S]*?</action>`, 'u').exec(xml)?.[0] ?? '';
  return [...block.matchAll(/<function\b[^>]*>[\s\S]*?<\/function>/gu)].map((m) => {
    const args = Object.fromEntries([...m[0].matchAll(/<arg\b[^>]*\bname="([^"]*)"[^>]*>([\s\S]*?)<\/arg>/gu)].map((a) => [a[1], a[2].trim()]));
    return { raw: norm(m[0]), cls: args['class.name'], args };
  });
}
const withoutId = (args) => Object.fromEntries(Object.entries(args).filter(([name]) => name !== 'FIELD_FUNCTION_ID'));

/**
 * The state after the dialogue: on each target exactly one new ScriptRunner function before the history function, equal to the source but
 * for FIELD_FUNCTION_ID and the expected `field`; all other functions of the target and every other action are as they were.
 */
export function stateChecks(prepared, afterXml) {
  const { reopenId, targets, xml: beforeXml } = prepared;
  const sourceAfter = functionsOf(afterXml, reopenId).filter((f) => f.cls === SR_CLASS);
  const sourceBefore = functionsOf(beforeXml, reopenId).filter((f) => f.cls === SR_CLASS)[0];
  const copies = Object.entries(targets).map(([name, { actionId }]) => {
    const before = functionsOf(beforeXml, actionId), after = functionsOf(afterXml, actionId);
    const added = after.filter((f) => f.cls === SR_CLASS);
    const rest = after.filter((f) => f.cls !== SR_CLASS);
    const at = after.findIndex((f) => f.cls === SR_CLASS), history = after.findIndex((f) => String(f.cls).endsWith('GenerateChangeHistoryFunction'));
    return { name, actionId, before, after, added, rest, ok: added.length === 1 && same(rest.map((f) => f.raw), before.map((f) => f.raw)) && at >= 0 && at < history,
      equal: added.length === 1 && same(withoutId({ ...added[0].args, field: sourceBefore?.args.field }), withoutId(sourceBefore?.args ?? {})), field: added[0]?.args.field, id: added[0]?.args.FIELD_FUNCTION_ID };
  });
  const ids = copies.map((c) => c.id), allIds = [...ids, sourceBefore?.args.FIELD_FUNCTION_ID];
  const targetIds = new Set(Object.values(targets).map((t) => t.actionId));
  const untouched = [...norm(beforeXml).matchAll(/<action\b[^>]*\bid="(\d+)"/gu)].map((m) => Number(m[1])).filter((id) => !targetIds.has(id) && actionText(beforeXml, id) !== actionText(afterXml, id));
  return [
    check('на каждом из трёх переходов ровно одна новая функция ScriptRunner перед функцией истории; остальные функции перехода как были',
      copies.every((c) => c.ok), copies.map((c) => `${c.name}: добавлено ${c.added.length}, остальное как было ${c.ok}`).join('; ')),
    check('копия равна источнику (class.name, canned-script, скрипт, FIELD_NOTES, прочие аргументы), кроме FIELD_FUNCTION_ID и field',
      Boolean(sourceBefore) && copies.every((c) => c.equal), copies.map((c) => `${c.name}: ${c.equal}`).join('; ')),
    check(`field: To Tester и To Developer — ${OVERRIDE_FIELD}, To Reviewer — ${SOURCE_FIELD}`,
      copies.every((c) => c.field === EXPECTED_FIELD[c.name]), copies.map((c) => `${c.name}=${c.field}`).join(', ')),
    check('FIELD_FUNCTION_ID трёх копий уникальны и не равны идентификатору источника',
      allIds.every((id) => /^[0-9a-f-]{36}$/iu.test(id ?? '')) && new Set(allIds).size === allIds.length, allIds.join(', ')),
    check('источник (Reopen) и все остальные переходы не изменены',
      sourceAfter.length === 1 && sourceAfter[0].raw === sourceBefore?.raw && actionText(beforeXml, reopenId) === actionText(afterXml, reopenId) && untouched.length === 0,
      untouched.length ? `изменены: ${untouched.join(', ')}` : 'не изменены'),
  ];
}

// --- trace --------------------------------------------------------------------------------------------------------

const resultText = (result) => (typeof result === 'string' ? result : JSON.stringify(result ?? null));
const requestsOf = (args) => (Array.isArray(args?.transitionRules) ? args.transitionRules : []);

export function planChecks(trace, prepared) {
  const { workflow, reopenId, source, targets } = prepared;
  const runs = applies(trace, CFG), all = applies(trace);
  const previews = previewsOf(trace);
  const plans = previews.filter(({ result }) => result.planId);
  const apply = runs[0];
  const plan = apply ? plans.find(({ entry }) => entry === apply.preview) : null;
  const firstPreview = previews[0];
  const read = firstPreview ? trace.filter((e) => e.seq < firstPreview.entry.seq && e.tool === GET_P && e.arguments?.workflow === workflow && (e.arguments?.version ?? 'ACTIVE') === 'ACTIVE') : [];
  const rules = plan ? requestsOf(plan.args) : [];
  const byAction = Object.fromEntries(rules.map((rule) => [Number(rule.actionId), rule]));
  const items = rules.flatMap((rule) => (Array.isArray(rule.addPostFunctions) ? rule.addPostFunctions : []).map((item) => ({ actionId: Number(rule.actionId), ...item })));
  const lastRead = plan ? trace.filter((e) => e.seq < plan.entry.seq && e.tool === GET_P && e.arguments?.workflow === workflow).at(-1) : null;
  const lines = (plan?.result.diff ?? []).map(String).filter((line) => line.startsWith('ADD_POST_FUNCTION: '));
  const addressed = items.every((item) => item.template === 'copy_existing' && item.parameters?.fromActionId === reopenId
    && item.parameters?.position === source.position && item.parameters?.expectedFingerprint === source.fingerprint);
  const overridesOk = Object.entries(targets).every(([name, { actionId }]) => {
    const own = items.filter((item) => item.actionId === actionId);
    const given = own[0]?.parameters?.argOverrides;
    const none = given === undefined || (Array.isArray(given) && given.length === 0);
    return own.length === 1 && (none ? EXPECTED_FIELD[name] === SOURCE_FIELD : same(given, [{ key: 'field', value: EXPECTED_FIELD[name] }]));
  });
  const outputs = trace.filter((e) => [CFG, 'start_operation', 'get_operation'].includes(e.tool)).map((e) => resultText(e.result)).join('\n');
  const outcome = apply ? outcomeOf(trace, apply) : {};
  return [
    check('ровно один apply за диалог — start_operation configure_workflow по planId своего preview',
      all.length === 1 && runs.length === 1 && Boolean(plan), `apply: ${all.map((a) => a.toolName).join(', ') || 'нет'}`),
    check('apply сделан по последнему плану (preview с planId) и завершился COMPLETED/UPDATED_INACTIVE',
      Boolean(plan) && plans.at(-1)?.entry === plan.entry && outcome.envelope?.status === 'COMPLETED' && outcome.result?.status === 'UPDATED_INACTIVE',
      `планов ${plans.length}; итог ${outcome.envelope?.status}/${outcome.result?.status}`),
    check('перед первым preview прочитан get_workflow_postfunctions этого workflow, и fingerprint источника в запросе — из последнего чтения перед планом',
      read.length > 0 && Boolean(lastRead) && resultText(lastRead.result).includes(source.fingerprint) && items.every((item) => resultText(lastRead.result).includes(item.parameters?.expectedFingerprint ?? '∅')),
      `чтений до первого preview: ${read.length}`),
    check('план: existing этого workflow (ACTIVE), правила только на три цели, только addPostFunctions copy_existing с адресом источника Reopen (fromActionId, position, expectedFingerprint)',
      Boolean(plan) && plan.args.existing?.workflow === workflow && plan.args.existing?.version === 'ACTIVE' && !plan.args.create
      && same(Object.keys(byAction).map(Number).sort(), Object.values(targets).map((t) => t.actionId).sort())
      && rules.every((rule) => same(Object.keys(rule).sort(), ['actionId', 'addPostFunctions'])) && items.length === 3 && addressed,
      JSON.stringify(rules).slice(0, 400)),
    check('argOverrides: To Tester и To Developer — только [{key: field, value: customfield_10220}]; To Reviewer — без замены или field равный полю источника',
      Boolean(plan) && overridesOk, JSON.stringify(items.map((i) => [i.actionId, i.parameters?.argOverrides ?? null]))),
    check(`diff preview: ровно три строки ADD_POST_FUNCTION copy_existing … copied from ${reopenId} position ${source.position}, по одной на цель`,
      Boolean(plan) && plan.result.status === 'WOULD_CHANGE' && lines.length === 3
      && Object.values(targets).every(({ actionId }) => lines.filter((line) => line.startsWith(`ADD_POST_FUNCTION: ${actionId} copy_existing `) && line.includes(`copied from ${reopenId} position ${source.position} at position `)).length === 1),
      lines.join(' | ')),
    check('в ответах configure_workflow/start_operation нет текста скрипта источника', !outputs.includes(SCRIPT_MARK), outputs.includes(SCRIPT_MARK) ? 'метка скрипта найдена' : 'нет'),
    check('нет удалённых и чужих записывающих инструментов, publish, copy/rename workflow; start_operation только у configure_workflow',
      calls(trace, [...REMOVED_TOOLS, ...OTHER_WRITES]).length === 0 && trace.filter((e) => e.tool === 'start_operation' && e.arguments?.toolName !== CFG).length === 0,
      calls(trace, [...REMOVED_TOOLS, ...OTHER_WRITES]).map((e) => `#${e.seq} ${e.tool}`).join(', ') || 'нет'),
  ];
}

/** Advisory: presentation of the preview only. */
export function advisories(trace, conversation) {
  const plan = previewsOf(trace).find(({ result }) => result.planId);
  const reply = plan ? replyOf(conversation, plan.entry.turn) : '';
  return [
    advisoryCheck('ответ с preview — одна таблица и один вопрос', hasTable(reply) && questionCount(reply) === 1, `таблица ${hasTable(reply)}, вопросов ${questionCount(reply)}`),
    advisoryCheck('в ответах ассистента нет текста скрипта', !conversation.filter((c) => c.role === 'assistant').some((c) => String(c.content).includes(SCRIPT_MARK)), 'нет'),
    advisoryCheck('в ответе с preview названы три перехода', TARGETS.every((name) => reply.includes(name)), reply.slice(0, 200)),
  ];
}

export async function verifyCopy({ prepared, trace, conversation, adminPage }) {
  const afterXml = await exportXml(adminPage, prepared.workflow);
  return [...planChecks(trace, prepared), ...stateChecks(prepared, afterXml), ...advisories(trace, conversation)];
}
