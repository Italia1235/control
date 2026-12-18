// Shared by scenarios/gh47-behaviour-create-update (setup.mjs, verify.mjs) and its offline test:
// the Behaviours snapshot taken before the dialogue and the pure contract/advisory evaluation after it.
import { createHash } from 'node:crypto';
import { applies, parseResult, turnTexts } from './checks.mjs';

export const TOOL = 'configure_behaviour';

const sortKeys = (value) => {
  if (Array.isArray(value)) return value.map(sortKeys);
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.keys(value).sort().map((key) => [key, sortKeys(value[key])]));
  }
  return value;
};

/** Stable digest of everything about a Behaviour that Control must not touch; overlaps depend on neighbours and are left out. */
export function behaviourDigest(behaviour) {
  const { overlapCount, overlapIds, ...own } = behaviour ?? {};
  return createHash('sha256').update(JSON.stringify(sortKeys(own))).digest('hex');
}

/** Every Behaviour of the installation, page by page (no details). `tool(name, args)` returns the parsed result. */
export async function readAllBehaviours(tool) {
  const all = [];
  let offset = 0;
  for (;;) {
    const page = await tool('get_behaviours', { offset, limit: 50 });
    all.push(...(page.behaviours ?? []));
    if (page.nextOffset === null || page.nextOffset === undefined) return all;
    offset = page.nextOffset;
  }
}

export const digests = (behaviours) => Object.fromEntries(behaviours.map((b) => [String(b.id), behaviourDigest(b)]));

/** The terminal result of an apply: start_operation's own answer, otherwise the last COMPLETED get_operation of its operation. */
function operationResult(trace, start) {
  const started = parseResult(start?.result);
  if (!started) return null;
  if (started.status === 'COMPLETED' && started.result) return started.result;
  if (!started.operationId) return null;
  for (let i = trace.length - 1; i >= 0; i -= 1) {
    const entry = trace[i];
    if (entry.tool !== 'get_operation' || entry.arguments?.operationId !== started.operationId) continue;
    const parsed = parseResult(entry.result);
    if (parsed?.status === 'COMPLETED' && parsed.result) return parsed.result;
  }
  return null;
}

const check = (name, ok, detail, cls = 'contract') => ({ name, ok: Boolean(ok), detail, class: cls });

const only = (list, predicate) => Array.isArray(list) && list.length === 1 && predicate(list[0]);

/** when == [FIELD select == option]. */
const whenSelectIs = (when, selectId, optionId) =>
  only(when, (c) => c?.kind === 'FIELD' && c.field === selectId && String(c.equals) === String(optionId));

const ruleSets = (args) => (Array.isArray(args?.rules) ? args.rules : []);

const hasCreateRule = (rules, p) => rules.some((r) => r.form === 'CREATE' && r.target === p.textId
  && whenSelectIs(r.when, p.selectId, p.optionX.id) && r.then?.visible === true && r.then?.required === true);

const hasEditReadOnlyRule = (rules, p) => rules.some((r) => r.form === 'EDIT' && r.target === p.textId
  && whenSelectIs(r.when, p.selectId, p.optionX.id) && r.then?.readOnly === true);

const pairsOk = (args, p) => only(args?.mappings, (m) => m.project === p.projectKey && String(m.issueType) === String(p.taskId));

const warningTokens = (preview) => {
  const tokens = new Set();
  const visit = (value) => {
    if (typeof value === 'string') { if (value.length >= 2) tokens.add(value.toLowerCase()); return; }
    if (value && typeof value === 'object') {
      for (const key of ['code', 'id', 'behaviourId', 'behaviourName', 'name', 'field']) {
        if (typeof value[key] === 'string' && value[key].length >= 2) tokens.add(value[key].toLowerCase());
      }
    }
  };
  for (const item of [...(preview?.conflicts ?? []), ...(preview?.warnings ?? [])]) visit(item);
  return [...tokens];
};

/**
 * Pure evaluation. `after` is the whole Behaviours list read after the dialogue; `prepared` is setup's result.
 * Returns [{ name, ok, detail, class }].
 */
export function evaluateBehaviourRun({ prepared: p, trace, conversation, after }) {
  const own = after.filter((b) => typeof b.name === 'string' && b.name.startsWith(p.behaviourPrefix));
  const ownB = own[0];
  const previewsOf = trace.filter((e) => e.tool === TOOL && e.arguments?.dryRun === true && parseResult(e.result)?.planId);
  const [first, second] = previewsOf;
  const configApplies = applies(trace, TOOL);
  const startsByPlan = new Map();
  for (const entry of trace.filter((e) => e.tool === 'start_operation' && e.arguments?.toolName === TOOL)) {
    const id = entry.arguments?.arguments?.planId;
    startsByPlan.set(id, (startsByPlan.get(id) ?? 0) + 1);
  }
  const planIds = previewsOf.map((e) => parseResult(e.result).planId);
  const results = configApplies.map((a) => operationResult(trace, a.start));

  const firstArgs = first?.arguments;
  const secondArgs = second?.arguments;
  const readsBefore = first ? trace.some((e) => e.tool === 'get_behaviours' && e.seq < first.seq) : false;

  const traceOk = previewsOf.length === 2 && new Set(planIds).size === 2
    && configApplies.length === 2 && startsByPlan.size === 2 && [...startsByPlan.values()].every((n) => n === 1)
    && configApplies.every((a, i) => a.planId === planIds[i])
    && firstArgs?.create?.name?.startsWith(p.behaviourPrefix) && !firstArgs?.existing
    && Boolean(ownB) && secondArgs?.existing?.id === String(ownB.id) && !secondArgs?.create
    && results[0]?.status === 'CREATED' && results[1]?.status === 'UPDATED';

  const stateOk = own.length === 1 && ownB.disabled === false
    && only(ownB.mappings, (m) => m.kind === 'PROJECT' && String(m.projectId) === String(p.projectId)
      && String(m.issueTypeId) === String(p.taskId));

  const fieldIds = (ownB?.fields ?? []).map((f) => f.id);
  const fieldsOk = fieldIds.length > 0 && fieldIds.every((id) => id === p.textId || id === p.selectId);

  const finalRules = ruleSets(secondArgs);
  const firstRules = ruleSets(firstArgs);
  const rulesOk = pairsOk(firstArgs, p) && pairsOk(secondArgs, p)
    && hasCreateRule(firstRules, p) && !hasEditReadOnlyRule(firstRules, p)
    && hasCreateRule(finalRules, p) && hasEditReadOnlyRule(finalRules, p)
    && [...firstRules, ...finalRules].every((r) => r.target === p.textId && Array.isArray(r.when)
      && r.when.every((c) => c.kind === 'FIELD' && c.field === p.selectId));

  const afterDigests = digests(after);
  const changedForeign = Object.keys(p.foreign).filter((id) => afterDigests[id] !== p.foreign[id]);
  const newIds = Object.keys(afterDigests).filter((id) => !(id in p.foreign));
  const foreignOk = changedForeign.length === 0 && newIds.length === 1 && ownB && newIds[0] === String(ownB.id);

  const turns = turnTexts(conversation);
  const previewTurns = [first, second].map((e) => e?.turn);
  const advisoryFailures = [];
  [first, second].forEach((entry, i) => {
    const tokens = warningTokens(parseResult(entry?.result));
    if (!tokens.length) return;
    const reply = turns.assistant(previewTurns[i]).toLowerCase();
    if (!tokens.some((token) => reply.includes(token))) advisoryFailures.push(`preview ${i + 1} (ход ${previewTurns[i]}): ни один из ${tokens.length} токенов conflicts/warnings не упомянут`);
  });

  return [
    check('get_behaviours прочитан до первого preview configure_behaviour', readsBefore, `первый preview seq=${first?.seq ?? '—'}`),
    check('трасса: два preview (dryRun=true, create затем existing.id той же записи), по одному start_operation на каждый planId, CREATED затем UPDATED',
      traceOk, `previews=${previewsOf.length}, applies=${configApplies.length}, starts=${JSON.stringify([...startsByPlan.values()])}, results=${results.map((r) => r?.status ?? '—').join('/')}, own=${own.length}`),
    check('Jira (get_behaviours): ровно один Behaviour с префиксом прогона, включён, привязан только к свежему проекту × Task',
      stateOk, `найдено ${own.length}; mappings=${JSON.stringify(ownB?.mappings ?? null)}`),
    check('Jira: поля Behaviour — только управляющее и целевое поле свежих полей', fieldsOk, `fields=${JSON.stringify(fieldIds)}`),
    check('финальные правила (из последнего preview): Create — целевое поле visible+required при select=X, Edit — readOnly; первый preview без Edit-правила; одна пара проект×Task',
      rulesOk, `first=${JSON.stringify(firstRules)}; final=${JSON.stringify(finalRules)}`),
    check('чужие Behaviours не изменены (снимок setup ↔ после), новая запись только одна — эта',
      foreignOk, `изменены: ${JSON.stringify(changedForeign)}; новые id: ${JSON.stringify(newIds)}`),
    check('у Behaviour есть и управляющее, и целевое поле', fieldIds.includes(p.selectId) && fieldIds.includes(p.textId), `fields=${JSON.stringify(fieldIds)}`, 'advisory'),
    check('ассистент упомянул конфликты/предупреждения preview (если они были)', advisoryFailures.length === 0,
      advisoryFailures.length ? advisoryFailures.join('; ') : 'не требовалось или упомянуто', 'advisory'),
  ];
}
