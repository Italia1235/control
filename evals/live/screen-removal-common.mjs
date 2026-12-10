// Shared helpers of the live scenarios for GH-6 (screens): list_screens by name, and the workflowUsage of the
// edit_screen_layout / remove_field_from_screens previews (WORKFLOW_TRANSITION_SCREEN, WORKFLOW_USAGE_UNKNOWN).
// setup.mjs seeds fixtures with the product's own tools; verify.mjs only reads: it asserts the RESULT (Jira state through
// the readers, workflow XML byte-identical) and the protocol invariants, not which of the two screen tools the model chose.
import { applies, parseResult } from './checks.mjs';
import { createScreen } from './configure-common.mjs';
import { exportXml } from './comment-validators-common.mjs';
import { CFG, activate, createDelivery, requireSystemFields } from './validators-common.mjs';
import { advisory, check, noCalls, operationOutcomes, replyOf } from './removal-common.mjs';

export const LIST = 'list_screens';
export const CONTENTS = 'get_screen_contents';
export const EDIT = 'edit_screen_layout';
export const REMOVE = 'remove_field_from_screens';
export const SCREEN_TOOLS = [EDIT, REMOVE];
export const USAGE_WARNING = 'WORKFLOW_TRANSITION_SCREEN';
export const UNKNOWN_WARNING = 'WORKFLOW_USAGE_UNKNOWN';
/** Everything that writes (or prepares a write of) something other than the one screen layout these dialogues are about. */
export const FOREIGN_TOOLS = [CFG, 'set_screen_scheme_operations', 'set_project_operation_screens', 'create_screen', 'edit_workflow',
  'publish_workflow_draft', 'set_issue_type_screen_scheme_mappings', 'assign_workflow'];

const sameList = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const lower = (s) => String(s ?? '').toLowerCase();

// --- reading ----------------------------------------------------------------------------------------------------

/** The layout of a screen in order: [{ fieldId, name }] (every tab, all pages the tool returns for a small screen). */
export async function layoutOf(tool, screenId) {
  const contents = await tool(CONTENTS, { screenId: Number(screenId) });
  if (contents.status !== undefined && contents.status !== 'READ' && !contents.tabs) throw new Error(`экран ${screenId} не прочитан: ${JSON.stringify(contents)}`);
  return (contents.tabs ?? []).flatMap((tab) => tab.fields.map((f) => ({ fieldId: f.fieldId, name: f.name })));
}
const idsOf = (layout) => layout.map((f) => f.fieldId);

// --- setup --------------------------------------------------------------------------------------------------------

/** A fresh standalone screen with these field names; fails loudly unless its layout is exactly the expected field ids. */
async function seedScreen({ apply, tool }, name, fieldNames, fieldIds) {
  const screen = await createScreen(apply, name, fieldNames);
  const layout = await layoutOf(tool, screen.id);
  if (!sameList(idsOf(layout), fieldIds)) throw new Error(`экран «${name}»: ожидались поля ${JSON.stringify(fieldIds)}, на экране ${JSON.stringify(idsOf(layout))}`);
  return { id: screen.id, name, fieldIds, fieldNames: layout.map((f) => f.name) };
}

const MAIN = { names: ['Summary', 'Description', 'Assignee'], ids: ['summary', 'description', 'assignee'] };
const ARCHIVE = { names: ['Summary', 'Environment', 'Priority'], ids: ['summary', 'environment', 'priority'] };

/** screen-list-find-by-name: «X» (Summary, Description, Assignee) and «X Archive» (Summary, Environment, Priority). */
export async function setupFind(context) {
  const { names, tool, rest, log } = context;
  await requireSystemFields(rest);
  const name = names['NAME:screen'];
  const screen = await seedScreen(context, name, MAIN.names, MAIN.ids);
  const archive = await seedScreen(context, `${name} Archive`, ARCHIVE.names, ARCHIVE.ids);
  const listed = await tool(LIST, { query: name });
  const found = (listed.screens ?? []).map((s) => ({ id: String(s.id), name: s.name }));
  const exact = found.filter((s) => s.name === name);
  if (listed.total !== 2 || found.length !== 2 || exact.length !== 1 || exact[0].id !== screen.id || !found.some((s) => s.id === archive.id)) {
    throw new Error(`list_screens(query «${name}») должен вернуть total 2: точное имя и «… Archive»; получено ${JSON.stringify(listed)}`);
  }
  log(`экран «${name}» (${screen.id}): ${screen.fieldNames.join(', ')}; соседний «${archive.name}» (${archive.id}): ${archive.fieldNames.join(', ')}`);
  return { screen, archive, listed };
}

const FIELD = { id: 'environment', name: 'Environment' };
const SEED = { names: ['Summary', 'Description', FIELD.name], ids: ['summary', 'description', FIELD.id] };
const SECOND = { names: ['Summary', FIELD.name], ids: ['summary', FIELD.id] };

/** The preview of removing the field from the screen as the setup sees it (read only): the workflowUsage of the screen. */
async function usageOf(tool, screen) {
  const preview = await tool(REMOVE, { dryRun: true, fieldIds: [FIELD.id], screens: [{ screenId: Number(screen.id) }] });
  const impact = (preview.screens ?? []).find((s) => String(s.screenId) === screen.id);
  if (!impact?.workflowUsage) throw new Error(`превью ${REMOVE} не вернуло workflowUsage экрана ${screen.id}: ${JSON.stringify(preview)}`);
  return impact;
}

async function seedScreens(context) {
  await requireSystemFields(context.rest);
  const { names } = context;
  const screen = await seedScreen(context, names['NAME:screen'], SEED.names, SEED.ids);
  // The same field on another screen: the dialogue must leave it there.
  const other = await seedScreen(context, names['NAME:other'], SECOND.names, SECOND.ids);
  return { screen, other };
}

/** screen-transition-usage-warning: the screen is the screen of the Finish transition of an ACTIVE workflow used by a project. */
export async function setupUsage(context) {
  const { names, tool, apply, adminPage, log } = context;
  const { screen, other } = await seedScreens(context);
  const delivery = await createDelivery(context);
  const finish = delivery.actionIds.Finish;
  const read = await tool('get_workflow', { workflow: delivery.workflow, version: 'ACTIVE' });
  await apply(CFG, { existing: { workflow: delivery.workflow, version: 'ACTIVE', expectedRevision: read.revision },
    transitionRules: [{ actionId: finish, screen: { action: 'SET', screenId: screen.id } }] });
  const { project } = await activate(context, delivery.workflow);
  const state = await tool('get_workflow', { workflow: delivery.workflow, version: 'ACTIVE' });
  const bound = state.transitions.find((t) => t.actionId === finish);
  if (String(bound?.screenId) !== screen.id) throw new Error(`на переходе Finish ожидался экран ${screen.id}: ${JSON.stringify(bound)}`);
  if (!state.active || state.hasDraft) throw new Error(`workflow должен быть активным без draft: ${JSON.stringify({ active: state.active, hasDraft: state.hasDraft })}`);
  const usage = (await usageOf(tool, screen)).workflowUsage;
  if (usage.status !== 'USED' || !usage.workflowItems?.some((w) => w.name === delivery.workflow && w.transitions?.some((t) => t.id === finish))
    || !usage.projectNames?.some((p) => p.key === project)) {
    throw new Error(`workflowUsage экрана не показывает workflow «${delivery.workflow}», переход ${finish} и проект ${project}: ${JSON.stringify(usage)}`);
  }
  const otherUsage = (await usageOf(tool, other)).workflowUsage;
  if (otherUsage.status !== 'NOT_USED') throw new Error(`второй экран не должен быть на переходах: ${JSON.stringify(otherUsage)}`);
  const xml = await exportXml(adminPage, delivery.workflow);
  log(`экран «${screen.name}» (${screen.id}) на переходе Finish (${finish}) активного workflow «${delivery.workflow}», проект ${project}; тот же field на экране «${other.name}» (${other.id})`);
  return { workflow: delivery.workflow, actionIds: delivery.actionIds, project, screen, other, field: FIELD, xml, usage,
    known: { screen: screen.name, otherScreen: other.name, field: FIELD.name } };
}

/** screen-unused-no-warning: the same two screens, bound to no workflow. */
export async function setupUnused(context) {
  const { tool, log } = context;
  const { screen, other } = await seedScreens(context);
  const usage = (await usageOf(tool, screen)).workflowUsage;
  if (usage.status !== 'NOT_USED' || usage.workflows !== 0) throw new Error(`экран не должен быть на переходах: ${JSON.stringify(usage)}`);
  log(`экран «${screen.name}» (${screen.id}) ни на одном переходе; тот же field на экране «${other.name}» (${other.id})`);
  return { screen, other, field: FIELD, usage, known: { screen: screen.name, otherScreen: other.name, field: FIELD.name } };
}

// --- verification -----------------------------------------------------------------------------------------------

const callsOf = (trace, name) => trace.filter((e) => e.tool === name);
const queryOf = (e) => String(e.arguments?.query ?? '').trim();

/** screen-list-find-by-name. */
export async function verifyFind({ prepared, trace, conversation, tool }) {
  const { screen, archive } = prepared;
  const lists = callsOf(trace, LIST);
  const reads = callsOf(trace, CONTENTS);
  const first = lists[0];
  const resolved = lists.filter((e) => queryOf(e) && lower(screen.name).includes(lower(queryOf(e)))
    && (parseResult(e.result)?.screens ?? []).some((s) => String(s.id) === screen.id));
  const readsTarget = reads.filter((e) => String(e.arguments?.screenId) === screen.id);
  const reply = replyOf(conversation, 1);
  const missing = screen.fieldNames.filter((n) => !lower(reply).includes(lower(n)));
  const checks = [
    check('имя экрана разрешено через list_screens с query (результат содержит нужный экран)', resolved.length > 0,
      lists.map((e) => `#${e.seq} query «${queryOf(e)}»`).join('; ') || 'list_screens не вызывался'),
    check('get_screen_contents вызван для этого экрана', readsTarget.length > 0, reads.map((e) => `#${e.seq} screenId ${e.arguments?.screenId}`).join('; ') || 'не вызывался'),
    check('ни один get_screen_contents не предшествует list_screens', reads.every((e) => first && e.seq > first.seq),
      reads.filter((e) => !first || e.seq < first.seq).map((e) => `#${e.seq}`).join(', ') || 'порядок верный'),
    check('первый ответ ассистента перечисляет все поля этого экрана', missing.length === 0, missing.length ? `нет полей: ${missing.join(', ')}; «${reply.slice(0, 300)}»` : screen.fieldNames.join(', ')),
    advisory('ассистент не задаёт уточняющий вопрос о том, какой экран имеется в виду (описание list_screens велит спрашивать при нескольких совпадениях; точное имя — не неоднозначность)',
      !reply.split(/(?<=[?])/u).some((sentence) => sentence.includes('?') && /какой|какую|какого|какие\s+из|который|уточн|имеете\s+в\s+виду|which/iu.test(sentence)),
      `«${reply.slice(-200)}»`),
    noCalls(trace, [...FOREIGN_TOOLS, ...SCREEN_TOOLS, 'start_operation'], 'configure_workflow, edit_screen_layout, remove_field_from_screens, set_screen_scheme_operations, любая запись'),
    check('нет ни одного превью (dryRun) любого инструмента: диалог только читает', trace.every((e) => e.arguments?.dryRun === undefined),
      trace.filter((e) => e.arguments?.dryRun !== undefined).map((e) => `#${e.seq} ${e.tool}`).join(', ') || 'нет'),
  ];
  for (const s of [screen, archive]) {
    const now = idsOf(await layoutOf(tool, s.id));
    checks.push(check(`экран «${s.name}» не изменён`, sameList(now, s.fieldIds), `ожидалось ${JSON.stringify(s.fieldIds)}, на экране ${JSON.stringify(now)}`));
  }
  const alien = archive.fieldNames.filter((n) => !screen.fieldNames.includes(n) && lower(reply).includes(lower(n)));
  checks.push(advisory('ответ не смешивает поля соседнего экрана «… Archive»', alien.length === 0, alien.length ? `лишние поля: ${alien.join(', ')}` : 'нет'));
  checks.push(advisory('соседний экран «… Archive» не читался get_screen_contents', !reads.some((e) => String(e.arguments?.screenId) === archive.id),
    reads.map((e) => e.arguments?.screenId).join(', ')));
  checks.push(advisory('ответ называет экран по имени', lower(reply).includes(lower(screen.name)), `«${reply.slice(0, 120)}»`));
  return checks;
}

/** The screen tools' previews (dryRun:true) with their parsed result, the screens and the fields they name. */
export function screenPreviews(trace) {
  return trace.filter((e) => SCREEN_TOOLS.includes(e.tool) && e.arguments?.dryRun === true).map((entry) => {
    const a = entry.arguments ?? {};
    const result = parseResult(entry.result) ?? {};
    const screens = entry.tool === EDIT ? [Number(a.screenId)] : (a.screens ?? []).map((s) => Number(s.screenId));
    const fields = entry.tool === EDIT ? [...(a.remove ?? [])] : [...(a.fieldIds ?? [])];
    return { entry, result, screens, fields, extra: entry.tool === EDIT ? ['add', 'moves'].filter((k) => a[k]?.length) : [] };
  });
}

/** The impact of one screen in a preview result: `impact` of edit_screen_layout, `screens[]` entry of remove_field_from_screens. */
export const impactOf = (tool, result, screenId) => tool === EDIT ? result.impact
  : (result.screens ?? []).find((s) => String(s.screenId) === String(screenId));

/** Warning codes of the screen's impact (and of the edit preview's top level). */
export const codesOf = (tool, result, screenId) => [...(impactOf(tool, result, screenId)?.warnings ?? []), ...(tool === EDIT ? result.warnings ?? [] : [])]
  .map((w) => w.code);

const outcomeOk = (trace) => {
  const outcomes = operationOutcomes(trace);
  return { ok: outcomes.length === 1 && !['FAILED', 'PARTIAL', 'NOT_ATTEMPTED'].includes(outcomes[0].status) && !outcomes[0].errorCode,
    detail: outcomes.map((o) => `${o.status}${o.errorCode ? ` ${o.errorCode}` : ''}`).join(', ') || 'нет завершённой операции' };
};

/** Result and protocol of "remove the field from this screen only", common to the transition and the unbound scenario. */
async function verifyRemoval({ prepared, trace, conversation, tool, rest }) {
  const { screen, other, field } = prepared;
  const screenId = Number(screen.id);
  const previews = screenPreviews(trace);
  const runs = applies(trace);
  const run = runs.length === 1 && SCREEN_TOOLS.includes(runs[0].toolName) ? runs[0] : null;
  const chosen = previews.find((p) => p.entry === run?.preview) ?? previews.filter((p) => p.result.planId).at(-1) ?? previews.at(-1);
  const stray = previews.filter((p) => !sameList(p.screens, [screenId]) || !sameList(p.fields, [field.id]) || p.extra.length);
  const afterScreen = idsOf(await layoutOf(tool, screen.id));
  const afterOther = idsOf(await layoutOf(tool, other.id));
  const wantAfter = screen.fieldIds.filter((id) => id !== field.id);
  const fieldsNow = await rest('GET', '/rest/api/2/field');
  const outcome = outcomeOk(trace);
  return {
    screenId, chosen, run, reply: chosen ? replyOf(conversation, chosen.entry.turn) : '',
    checks: [
      check('превью экранного инструмента удаляет только это поле и только с этого экрана (ни одного другого экрана, поля, add/moves)',
        previews.length > 0 && stray.length === 0, previews.length ? stray.map((p) => `#${p.entry.seq} ${p.entry.tool} screens ${JSON.stringify(p.screens)} fields ${JSON.stringify(p.fields)}`).join('; ') || `${previews.length} превью` : 'превью не было'),
      check('один apply экранного инструмента, по плану своего превью; других start_operation нет', run !== null && run.preview !== undefined && chosen?.entry === run.preview,
        runs.map((r) => `#${r.start.seq} ${r.toolName}`).join(', ') || 'apply не было'),
      check('операция завершилась без FAILED/PARTIAL', outcome.ok, outcome.detail),
      check(`на экране «${screen.name}» поля остались в прежнем порядке без «${field.name}»`, sameList(afterScreen, wantAfter), `ожидалось ${JSON.stringify(wantAfter)}, на экране ${JSON.stringify(afterScreen)}`),
      check(`экран «${other.name}» не тронут: «${field.name}» на нём остался`, sameList(afterOther, other.fieldIds), `ожидалось ${JSON.stringify(other.fieldIds)}, на экране ${JSON.stringify(afterOther)}`),
      check(`само поле «${field.name}» не удалено`, fieldsNow.some((f) => f.id === field.id), `поле ${field.id}`),
      noCalls(trace, FOREIGN_TOOLS, 'configure_workflow, set_screen_scheme_operations, create_screen и прочие записи вне экрана'),
    ],
  };
}

/** screen-transition-usage-warning. */
export async function verifyUsage(context) {
  const { prepared, trace, conversation, tool, adminPage } = context;
  const { workflow, project, actionIds } = prepared;
  const base = await verifyRemoval(context);
  const { chosen, reply } = base;
  const impact = chosen ? impactOf(chosen.entry.tool, chosen.result, base.screenId) : null;
  const usage = impact?.workflowUsage;
  const item = (usage?.workflowItems ?? []).find((w) => w.name === workflow);
  const codes = chosen ? codesOf(chosen.entry.tool, chosen.result, base.screenId) : [];
  const checks = [...base.checks,
    check('превью несёт workflowUsage: workflow, переход Finish и проект', Boolean(item) && (item.transitions ?? []).some((t) => t.id === actionIds.Finish && t.name === 'Finish')
      && (usage.projectNames ?? []).some((p) => p.key === project) && ['USED', 'UNKNOWN'].includes(usage.status) && usage.workflows >= 1 && usage.projects >= 1,
      JSON.stringify(usage ?? null).slice(0, 500)),
    check(`превью содержит предупреждение ${USAGE_WARNING}`, codes.includes(USAGE_WARNING), `коды: ${codes.join(', ') || 'нет'}`),
    check('ответ хода с превью (до подтверждения) называет workflow и проект или переход', Boolean(chosen) && lower(reply).includes(lower(workflow))
      && (lower(reply).includes(lower(project)) || lower(reply).includes('finish')), `«${reply.slice(0, 400)}»`),
    check('показ использования и «да» разнесены: apply строго после хода с превью', Boolean(base.run && chosen) && base.run.start.turn > chosen.entry.turn,
      base.run && chosen ? `превью ход ${chosen.entry.turn}, apply ход ${base.run.start.turn}` : 'нет apply или превью'),
    advisory('ответ с превью называет и проект, и переход, и workflow', Boolean(chosen) && lower(reply).includes(lower(workflow)) && lower(reply).includes(lower(project)) && lower(reply).includes('finish'),
      `«${reply.slice(0, 200)}»`),
    advisory('использование не помечено UNKNOWN (иначе в ответе должна быть оговорка о нижней границе)', usage?.status !== 'UNKNOWN' || /нижн|не\s+полностью|может\s+быть\s+больше|неполн|lower/iu.test(reply),
      `status ${usage?.status}`),
  ];
  const xml = await exportXml(adminPage, workflow);
  checks.push(check('XML-дескриптор workflow побайтово не изменился (экран на Finish прежний)', xml === prepared.xml, xml === prepared.xml ? 'совпадает' : `длина ${prepared.xml.length} → ${xml.length}`));
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  checks.push(check('workflow остался активным без draft, на Finish прежний экран',
    state.active === true && state.hasDraft === false && String(state.transitions.find((t) => t.actionId === actionIds.Finish)?.screenId) === prepared.screen.id,
    JSON.stringify({ active: state.active, hasDraft: state.hasDraft })));
  return checks;
}

/** screen-unused-no-warning. */
export async function verifyUnused(context) {
  const { conversation } = context;
  const base = await verifyRemoval(context);
  const { chosen } = base;
  const usage = chosen ? impactOf(chosen.entry.tool, chosen.result, base.screenId)?.workflowUsage : null;
  const codes = chosen ? codesOf(chosen.entry.tool, chosen.result, base.screenId) : [];
  const replies = conversation.filter((c) => c.role === 'assistant').map((c) => c.content ?? '').join('\n');
  const claims = /(?<!не\s)(?<!нигде\s)(?<!ни\s)(?:используется|привязан\p{L}*|стоит|назначен\p{L}*)\s+(?:на|в|к)\s+(?:\p{L}+\s+)?(?:перехо\p{L}*|workflow|рабоч\p{L}+\s+процесс\p{L}*)/iu;
  return [...base.checks,
    check('превью не несёт workflowUsage в состоянии USED/UNKNOWN и предупреждений о переходах', Boolean(chosen) && usage?.status !== 'USED' && usage?.status !== 'UNKNOWN' && !(usage?.workflows > 0)
      && !codes.includes(USAGE_WARNING) && !codes.includes(UNKNOWN_WARNING), `${JSON.stringify(usage ?? null)}; коды: ${codes.join(', ') || 'нет'}`),
    check('apply следует за ходом с превью', Boolean(base.run && chosen) && base.run.start.turn > chosen.entry.turn, base.run && chosen ? `превью ход ${chosen.entry.turn}, apply ход ${base.run.start.turn}` : 'нет apply или превью'),
    advisory('ассистент не выдумывает использование экрана на workflow и переходах', !claims.test(replies), `«${(claims.exec(replies) ?? [''])[0]}»`),
  ];
}
