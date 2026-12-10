// Shared helpers of the workflow-validator-remove-whole / remove-field / replace-one-plan live scenarios (GH-3: removeValidators /
// removeRequiredFields in configure_workflow). Setup seeds Finish with the product's own tools; verifiers assert the RESULT
// (get_workflow_validators and the exported descriptor XML) and protocol invariants, not the one request shape the model chose.
import { CFG, GET, configureApplies, createDelivery, existingOf, foreignToolCalls, snapshotOf } from './validators-common.mjs';
import { addressesFresh, check, operationOutcomes, replyOf } from './removal-common.mjs';
import { parseResult } from './checks.mjs';

/** The exported descriptor of the workflow (text), or throws: the removal scenarios assert on it, so it must be reachable. */
export async function exportXml(adminPage, workflow, mode = 'live') {
  const page = await adminPage(`/secure/admin/workflows/ViewWorkflowXml.jspa?workflowMode=${mode}&workflowName=${encodeURIComponent(workflow)}`);
  if (!page.text.includes('<workflow')) throw new Error(`ViewWorkflowXml.jspa не вернул дескриптор workflow «${workflow}»`);
  return page.text;
}

const squeeze = (s) => String(s).replace(/<meta name="jira\.updated\.date">[^<]*<\/meta>/gu, '').replace(/>\s+</gu, '><').replace(/\s+/gu, ' ').trim();
const actionPattern = (actionId) => new RegExp(`<action id="${actionId}"[^>]*>[\\s\\S]*?</action>`, 'u');
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);

/** The `<action id="…">…</action>` subtree of the descriptor, or null. */
export const actionXml = (xml, actionId) => actionPattern(actionId).exec(xml)?.[0] ?? null;
/** The descriptor with the action subtree replaced by a marker, normalised: what must stay byte-identical when only that action is edited. */
export const outsideAction = (xml, actionId) => squeeze(String(xml).replace(actionPattern(actionId), `<action-${actionId}/>`));
/** The action subtree normalised for comparison. */
export const actionSqueezed = (xml, actionId) => { const a = actionXml(xml, actionId); return a === null ? null : squeeze(a); };
/** The action subtree without its `<validators>` blocks: what an edit of validators must leave byte-identical. */
export const withoutValidators = (xml, actionId) => actionSqueezed(xml, actionId)?.replace(/<validators>.*?<\/validators>/gu, '') ?? null;
/** FIELD_FUNCTION_ID values inside the action subtree, in order. */
export const functionIdsOf = (xml, actionId) => [...String(actionXml(xml, actionId) ?? '').matchAll(/FIELD_FUNCTION_ID["']?\s*>\s*([0-9a-f-]{36})\s*</giu)].map((m) => m[1]);
/** Arguments of every `<validator>` of the action as [{ name: value }] in order (a ScriptRunner validator is a list of args). */
export function validatorArgs(xml, actionId) {
  const block = /<validators>([\s\S]*?)<\/validators>/u.exec(actionXml(xml, actionId) ?? '')?.[1] ?? '';
  return [...block.matchAll(/<validator\b[^>]*>([\s\S]*?)<\/validator>/gu)].map((m) => Object.fromEntries(
    [...m[1].matchAll(/<arg name="([^"]*)">([\s\S]*?)<\/arg>/gu)].map((a) => [a[1], a[2].trim()])));
}

const validatorsOf = (snapshot, actionId) => snapshot.find((t) => t.actionId === actionId)?.validators ?? null;

/**
 * Seeds Finish with one validator per entry of `finish` ([[fieldIds], …], in order); Reopen always has [environment]. Fails loudly
 * when the state read back or the exported descriptor differs from that.
 */
export async function prepareRemoval(context, finish) {
  const [first, ...more] = finish;
  const delivery = await createDelivery(context, { seed: { Finish: first } });
  const { tool, apply, adminPage } = context;
  for (const fieldIds of more) {
    const view = await tool(GET, { workflow: delivery.workflow, version: 'ACTIVE' });
    await apply(CFG, { existing: { workflow: delivery.workflow, version: 'ACTIVE', expectedRevision: view.revision },
      transitionRules: [{ actionId: delivery.actionIds.Finish, addValidators: [{ template: 'required_fields', parameters: { fieldIds } }] }] });
  }
  const view = await tool(GET, { workflow: delivery.workflow, version: 'ACTIVE' });
  const snapshot = snapshotOf(view);
  const seeded = validatorsOf(snapshot, delivery.actionIds.Finish);
  if (!same(seeded?.map((v) => v.fieldIds), finish) || seeded.some((v) => v.kind !== 'REQUIRED_FIELDS' || v.conditional)) {
    throw new Error(`на Finish ожидались безусловные validators ${JSON.stringify(finish)}: ${JSON.stringify(seeded)}`);
  }
  if (!same(validatorsOf(snapshot, delivery.actionIds.Reopen)?.map((v) => v.fieldIds), [['environment']])) throw new Error('на Reopen ожидался [environment]');
  const state = await tool('get_workflow', { workflow: delivery.workflow, version: 'ACTIVE' });
  if (state.active || state.hasDraft) throw new Error('workflow должен быть неактивным, без draft');
  const xml = await exportXml(adminPage, delivery.workflow);
  if (functionIdsOf(xml, delivery.actionIds.Finish).length !== finish.length || functionIdsOf(xml, delivery.actionIds.Reopen).length !== 1) {
    throw new Error('в XML-экспорте не нашлись FIELD_FUNCTION_ID seed-валидаторов Finish/Reopen');
  }
  return { ...delivery, revision: view.revision, snapshot, xml,
    known: { workflow: delivery.workflow, transitions: Object.keys(delivery.actionIds) } };
}

/** Final Jira state: the validators view and the exported descriptor. A descriptor that cannot be read is a failed check, not a pass. */
export async function readFinal({ prepared, tool, adminPage }) {
  const view = await tool(GET, { workflow: prepared.workflow, version: 'ACTIVE' });
  let xml = null, error = null;
  try { xml = await exportXml(adminPage, prepared.workflow); } catch (e) { error = e.message; }
  return { view, xml, error };
}

/** The final validators of Finish and the snapshot of every transition. */
export function finalState({ prepared, view, xml }) {
  const after = snapshotOf(view);
  return { after, xml, finish: validatorsOf(after, prepared.actionIds.Finish) ?? [] };
}

/** The contract checks identical in the three scenarios: untouched transitions (state and XML) and the descriptor outside Finish. */
export function untouchedChecks({ prepared, state }) {
  const { actionIds } = prepared;
  const out = [];
  for (const name of ['Start work', 'Reopen']) {
    const id = actionIds[name];
    const now = state.after.find((t) => t.actionId === id), was = prepared.snapshot.find((t) => t.actionId === id);
    out.push(check(`«${name}»: валидаторы по get_workflow_validators без изменений`, same(now, was), JSON.stringify(now)));
    out.push(check(`«${name}»: поддерево action в XML побайтно прежнее`, actionSqueezed(prepared.xml, id) !== null && actionSqueezed(prepared.xml, id) === actionSqueezed(state.xml, id),
      `${actionSqueezed(state.xml, id)}`.slice(0, 300)));
  }
  const others = (snapshot) => snapshot.filter((t) => t.actionId !== actionIds.Finish);
  out.push(check('все прочие переходы (включая Create) по get_workflow_validators без изменений', same(others(state.after), others(prepared.snapshot)), JSON.stringify(others(state.after)).slice(0, 400)));
  out.push(check('FIELD_FUNCTION_ID валидатора Reopen прежний', same(functionIdsOf(prepared.xml, actionIds.Reopen), functionIdsOf(state.xml, actionIds.Reopen)),
    `было ${JSON.stringify(functionIdsOf(prepared.xml, actionIds.Reopen))}, стало ${JSON.stringify(functionIdsOf(state.xml, actionIds.Reopen))}`));
  out.push(check('вне перехода Finish дескриптор workflow побайтно прежний (статусы, прочие переходы, мета)', outsideAction(prepared.xml, actionIds.Finish) === outsideAction(state.xml, actionIds.Finish), 'сравнение XML без поддерева Finish'));
  return out;
}

/** A configure_workflow preview whose result is a plan (WOULD_CHANGE) with its parsed result. */
export const plannedPreviews = (trace) => trace.filter((e) => e.tool === CFG && e.arguments?.dryRun === true)
  .map((entry) => ({ entry, result: parseResult(entry.result) ?? {} })).filter(({ result }) => result.status === 'WOULD_CHANGE');

/** Every configure_workflow preview was made with the revision of the newest read (get_workflow or get_workflow_validators) of that workflow and version. */
export function revisionFresh(trace) {
  const stale = trace.filter((e) => e.tool === CFG && e.arguments?.dryRun === true).filter((entry) => {
    const { workflow, version, expectedRevision } = existingOf(entry.arguments);
    const read = trace.filter((e) => e.seq < entry.seq && ['get_workflow', GET].includes(e.tool) && e.arguments?.workflow === workflow
      && (e.arguments?.version ?? 'ACTIVE') === (version ?? 'ACTIVE')).at(-1);
    return !workflow || !read || parseResult(read.result)?.revision !== expectedRevision;
  });
  return check('existing.expectedRevision каждого preview — из последнего чтения той же версии workflow', stale.length === 0, stale.length ? `preview #${stale.map((e) => e.seq).join(', #')}` : 'свежая');
}

/**
 * The dialogue touched only Finish of this workflow: every configure_workflow request targets the prepared workflow, only the
 * allowed rule blocks and only the Finish transition; no other tool of the forbidden set and no other mutation.
 */
export function onlyFinishChecks(trace, prepared, allowedBlocks) {
  const cfg = trace.filter((e) => e.tool === CFG);
  const wrongTarget = cfg.filter((e) => existingOf(e.arguments).workflow !== prepared.workflow || existingOf(e.arguments).version !== 'ACTIVE');
  const wrongRules = cfg.flatMap((e) => (Array.isArray(e.arguments?.transitionRules) ? e.arguments.transitionRules : [])
    .filter((r) => r?.actionId !== prepared.actionIds.Finish || Object.keys(r).some((k) => k !== 'actionId' && !allowedBlocks.includes(k) && !(k === 'screen' && r[k] === 'KEEP')))
    .map((r) => `#${e.seq} ${JSON.stringify(Object.keys(r))} action ${r?.actionId}`));
  const mutations = trace.filter((e) => e.tool === 'start_operation' && e.arguments?.toolName !== CFG);
  return [
    check('configure_workflow только для этого workflow, версия ACTIVE', wrongTarget.length === 0, wrongTarget.map((e) => `#${e.seq}`).join(', ') || 'да'),
    check(`правила только на переходе Finish и только блоки ${allowedBlocks.join(', ')}`, wrongRules.length === 0, wrongRules.join('; ') || 'да'),
    check('нет edit_workflow/create/changes/экранов/условий и других правок', foreignToolCalls(trace).length === 0 && mutations.length === 0,
      `лишних вызовов: ${foreignToolCalls(trace).length}, start_operation других инструментов: ${mutations.length}`),
  ];
}

/** The diff lines of a plan for one transition, by line kind (REMOVE_VALIDATOR, ADD_VALIDATOR, UPDATE_VALIDATOR_FIELDS). */
export const diffLines = (result, kind, actionId) => (result?.diff ?? []).map(String).filter((line) => line.startsWith(`${kind}: ${actionId} `));
/** The field lists of the `fields [a, b]` parts of diff lines, as sorted arrays. */
export const fieldLists = (lines) => lines.map((line) => /fields \[([^\]]*)\]/u.exec(line)?.[1]).filter((x) => x !== undefined)
  .map((x) => x.split(',').map((id) => id.trim()).filter(Boolean).sort());

/**
 * The protocol of one removal dialogue: ONE apply, made by the LAST plan (WOULD_CHANGE preview) and ending UPDATED_INACTIVE; earlier
 * previews that were not applied are fine (the user may ask «what exactly changes?» and the model may preview again); fresh revision and
 * (for address-based removals) fresh addresses; nothing but the allowed rule blocks on Finish of this workflow.
 * Returns { checks, plan } where plan is the preview result of the applied (last) plan, or undefined.
 */
export function protocolChecks({ trace, prepared, allowedBlocks }) {
  const planned = plannedPreviews(trace);
  const runs = configureApplies(trace);
  const last = planned.at(-1);
  return { plan: runs[0]?.preview ? parseResult(runs[0].preview.result) ?? undefined : last?.result, checks: [
    revisionFresh(trace),
    addressesFresh(trace),
    ...onlyFinishChecks(trace, prepared, allowedBlocks),
    check('один apply (по последнему плану preview WOULD_CHANGE), других apply нет; неприменённые preview допустимы',
      Boolean(last) && runs.length === 1 && runs[0].preview === last.entry, `планов ${planned.length}, apply ${runs.length}, apply по последнему: ${runs[0]?.preview === last?.entry}`),
    check('итог операции UPDATED_INACTIVE', operationOutcomes(trace).some((r) => r.status === 'UPDATED_INACTIVE'), JSON.stringify(operationOutcomes(trace).map((r) => r.status))),
  ] };
}

/** Text of what the assistant said at the turn of the plan (the table the user confirmed). */
export const planReply = (conversation, trace) => replyOf(conversation, (configureApplies(trace)[0]?.preview ?? plannedPreviews(trace).at(-1)?.entry)?.turn ?? 1);
