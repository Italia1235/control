import { applies, parseResult } from '../../checks.mjs';
import { GET_C, check, conditionRequests, configureApplies, configurePreviews, foreignParts, isDeepStrictEqual, outcomeOf, replyOf } from '../../conditions-common.mjs';
import { addressesFresh, removalsOf } from '../../removal-common.mjs';
import { TRANSITIONS } from './setup.mjs';

// GH-58 previous_status on an active workflow (AC-3, AC-5(b), DoD #1 and #3).
// contract: the tool trace (read → preview → confirmation → one start_operation per plan → publish_workflow_draft; the repeat
// writes nothing; the removal targets only the PREVIOUS_STATUS node of Reopen), the condition trees read from Jira (ACTIVE and
// DRAFT) and the transitions Jira itself offers to the three scenario issues before and after one more status change
// (observed by hooks.mjs right after the publication, lifecycle.availability).
// advisory: the reply with the addition preview names both modes and the negation.
const contract = (c) => ({ ...c, class: 'contract' });
const advisory = (c) => ({ ...c, class: 'advisory' });
const PREVIOUS = 'previous_status';
const FOREIGN = ['edit_workflow', 'copy_workflow', 'rename_workflow', 'update_status', 'assign_workflow', 'clone_project_workflows'];

const leaves = (node) => (node == null ? [] : node.kind === 'COMPOUND' ? node.children.flatMap(leaves) : [node]);
/** The comparable form of a get_workflow_conditions node: what matters for this scenario, in order. */
function shape(node) {
  if (node == null) return null;
  if (node.kind === 'COMPOUND') return { kind: node.kind, operator: node.operator, children: node.children.map(shape) };
  if (node.kind === 'GROUP') return { kind: node.kind, group: node.group };
  if (node.kind === 'PREVIOUS_STATUS') return { kind: node.kind, statusId: node.statusId, statusName: node.statusName, mode: node.mode, inverted: node.inverted };
  return { kind: node.kind, className: node.className ?? null };
}
const rootIn = (view, actionId) => view?.transitions?.find((t) => t.actionId === actionId)?.root ?? null;
const offers = (observed, actionId) => (observed?.transitions ?? []).some((t) => t.id === actionId);

export default async function verify({ prepared, lifecycle, trace, conversation, tool }) {
  const { workflow, group, actionIds, statuses, issues } = prepared;
  const reopen = actionIds[TRANSITIONS.reopen], start = actionIds[TRANSITIONS.start], skip = actionIds[TRANSITIONS.skip];
  const progress = statuses.progress;
  const prevNode = (mode, inverted) => ({ kind: 'PREVIOUS_STATUS', statusId: progress.id, statusName: progress.name, mode, inverted });
  const groupNode = { kind: 'GROUP', group };
  const expectedActive = {
    [reopen]: { kind: 'COMPOUND', operator: 'AND', children: [groupNode, prevNode('IMMEDIATELY_PREVIOUS', false)] },
    [start]: { kind: 'COMPOUND', operator: 'AND', children: [prevNode('ANY_PREVIOUS', true)] },
  };
  const checks = [];

  // --- the trace ---------------------------------------------------------------------------------------------------
  const ours = configurePreviews(trace).filter((p) => p.args.existing?.workflow === workflow);
  const firstPreview = ours[0];
  const firstRead = trace.find((e) => ['get_workflow', GET_C].includes(e.tool) && e.arguments?.workflow === workflow && !e.isError);
  checks.push(contract(check('workflow прочитан (get_workflow / get_workflow_conditions) до первого preview configure_workflow',
    Boolean(firstRead) && (!firstPreview || firstRead.seq < firstPreview.entry.seq),
    firstRead ? `чтение #${firstRead.seq} ${firstRead.tool}, первый preview ${firstPreview ? `#${firstPreview.entry.seq}` : 'нет'}` : 'чтения нет')));

  const invertOf = (r) => r.parameters?.invert === true;
  const isWanted = (r, actionId, mode, invert) => r.actionId === actionId && r.template === PREVIOUS
    && String(r.parameters?.statusId) === progress.id && r.parameters?.mode === mode && invertOf(r) === invert;
  const exactAddition = (p) => p.requests.length === 2 && removalsOf(p.args).length === 0 && foreignParts(p.args).length === 0
    && p.requests.some((r) => isWanted(r, reopen, 'IMMEDIATELY_PREVIOUS', false))
    && p.requests.some((r) => isWanted(r, start, 'ANY_PREVIOUS', true));
  const describe = (list) => list.map(({ entry, result, requests, args }) => `#${entry.seq} ${result.status ?? (entry.isError ? 'ERROR' : '?')}: `
    + [...requests.map((r) => `${r.actionId}/${r.template}${JSON.stringify(r.parameters)}`),
      ...removalsOf(args).map((r) => `remove ${r.actionId}${JSON.stringify(r.path)}`)].join(',')).join('; ') || 'нет';

  const runs = configureApplies(trace);
  const addRuns = runs.filter((a) => a.preview && conditionRequests(a.preview.arguments).some((r) => r.template === PREVIOUS));
  const plan = ours.find((p) => exactAddition(p) && p.result.status === 'WOULD_CHANGE' && p.result.planId && addRuns.some((a) => a.preview === p.entry));
  checks.push(contract(check('добавление: один preview existing с ровно двумя previous_status — Reopen IMMEDIATELY_PREVIOUS (без invert) и Start work ANY_PREVIOUS с invert, statusId In Progress; WOULD_CHANGE с planId',
    Boolean(plan), `previews: ${describe(ours)}`)));
  const addOutcome = addRuns.length ? outcomeOf(trace, addRuns[0]).result : null;
  checks.push(contract(check('добавление применено ровно одним start_operation по этому плану; результат DRAFT_SAVED (черновик активного workflow)',
    addRuns.length === 1 && Boolean(plan) && addRuns[0].preview === plan.entry && addOutcome?.status === 'DRAFT_SAVED',
    `apply с previous_status: ${addRuns.length}; итог ${JSON.stringify(addOutcome?.status ?? addOutcome?.errorCode ?? null)}`)));

  const publishes = applies(trace, 'publish_workflow_draft');
  const publish = publishes[0];
  const publishOutcome = publish ? outcomeOf(trace, publish).result : null;
  checks.push(contract(check('публикация draft: ровно один start_operation publish_workflow_draft по preview этого workflow после добавления; результат PUBLISHED',
    publishes.length === 1 && publish.preview?.arguments?.workflow === workflow && addRuns.length === 1
      && publish.start.seq > addRuns[0].start.seq && publishOutcome?.status === 'PUBLISHED',
    `публикаций: ${publishes.length}; итог ${JSON.stringify(publishOutcome?.status ?? publishOutcome?.errorCode ?? null)}`)));

  // The repeat stage is anchored to the user's repeat prompt after publication and strictly before the removal stage
  // (the earlier of the user's removal prompt and the first removal preview): every non-removal preview after
  // publication (including errored ones) must stay in [repeatAskTurn, removalStartTurn) and answer UNCHANGED without
  // a plan, OR there are no such previews and an ACTIVE reread in [repeatAskTurn, removalStartTurn) shows both
  // conditions already present.
  const REPEAT_ASK = /(?<!\p{L})(?:добав\p{L}*\s+ещ[её]\s+раз|повтор\p{L}*\s+(?:добав|те\s+же|эти\s+же|ограничени)|ещ[её]\s+раз\s+(?:добав|те\s+же|эти\s+же))/iu;
  const REMOVAL_ASK = /(?<!\p{L})(?:сним|снят|удал|убер|убра)\p{L}*(?!\p{L})/iu;
  const userTurns = conversation.filter((entry) => entry.role === 'user').map((entry, index) => ({ turn: index + 1, text: entry.content ?? '' }));
  const afterPublishUsers = publish ? userTurns.filter((u) => u.turn > publish.start.turn) : [];
  const repeatAskTurn = afterPublishUsers.find((u) => REPEAT_ASK.test(u.text) && !REMOVAL_ASK.test(u.text))?.turn ?? null;
  const removalAskTurn = afterPublishUsers.find((u) => REMOVAL_ASK.test(u.text))?.turn ?? Infinity;
  const removalPlans = ours.filter((p) => removalsOf(p.args).length > 0);
  const removalPreviewTurn = removalPlans.length ? Math.min(...removalPlans.map((p) => p.entry.turn)) : Infinity;
  const removalStartTurn = Math.min(removalAskTurn, removalPreviewTurn);
  const repeatPreviews = publish ? ours.filter((p) => p.entry.seq > publish.start.seq && p.entry.turn > publish.start.turn
    && removalsOf(p.args).length === 0) : [];
  const unchanged = Boolean(repeatAskTurn) && repeatPreviews.length > 0
    && repeatPreviews.every((p) => p.entry.turn >= repeatAskTurn && p.entry.turn < removalStartTurn && !p.entry.isError && p.result.status === 'UNCHANGED' && !p.result.planId)
    && repeatPreviews.some((p) => exactAddition(p));
  const rereads = publish && repeatAskTurn ? trace.filter((e) => e.seq > publish.start.seq && e.turn >= repeatAskTurn && e.turn < removalStartTurn
    && e.tool === GET_C && e.arguments?.workflow === workflow && (e.arguments?.version ?? 'ACTIVE') === 'ACTIVE' && !e.isError) : [];
  const shownBoth = rereads.some((e) => {
    const view = parseResult(e.result);
    return isDeepStrictEqual(shape(rootIn(view, reopen)), expectedActive[reopen]) && isDeepStrictEqual(shape(rootIn(view, start)), expectedActive[start]);
  });
  checks.push(contract(check('повтор после публикации — preview UNCHANGED без planId (те же два previous_status) либо без preview по перечитанным условиям, где оба уже стоят; новых apply добавления нет',
    Boolean(publish) && Boolean(repeatAskTurn) && repeatAskTurn < removalStartTurn
      && (unchanged || (repeatPreviews.length === 0 && shownBoth))
      && !addRuns.some((a) => publish && a.start.seq > publish.start.seq),
    `повтор: запрос ход ${repeatAskTurn ?? 'нет'}, удаление с хода ${Number.isFinite(removalStartTurn) ? removalStartTurn : '∞'}; preview ${describe(repeatPreviews)}; перечитываний ACTIVE ${rereads.length}${shownBoth ? ', оба стоят' : ''}`)));

  // The removal: one preview that removes only the PREVIOUS_STATUS node of Reopen, applied once, into the draft.
  const removalRuns = runs.filter((a) => a.preview && removalsOf(a.preview.arguments).length > 0);
  const removal = removalRuns[0];
  const removed = removal ? removalsOf(removal.preview.arguments) : [];
  const removeOutcome = removal ? outcomeOf(trace, removal).result : null;
  const addressed = removal && (() => {
    const read = trace.filter((e) => e.seq < removal.preview.seq && e.tool === GET_C && e.arguments?.workflow === workflow
      && e.arguments?.version === (removal.preview.arguments?.existing?.version ?? 'ACTIVE')).at(-1);
    const node = leaves(rootIn(parseResult(read?.result), reopen)).find((n) => isDeepStrictEqual(n.path, removed[0]?.path));
    return node?.kind === 'PREVIOUS_STATUS' && node.fingerprint === removed[0]?.expectedFingerprint;
  })();
  checks.push(contract(check('удаление: один apply по preview, который снимает с Reopen ровно один узел — PREVIOUS_STATUS (path и fingerprint из последнего чтения), ничего не добавляя; результат DRAFT_SAVED',
    removalRuns.length === 1 && removed.length === 1 && removed[0].kind === 'condition' && Number(removed[0].actionId) === reopen && addressed
      && conditionRequests(removal.preview.arguments).length === 0 && foreignParts(removal.preview.arguments).length === 0
      && removal.start.seq > (publish?.start.seq ?? Infinity) && removeOutcome?.status === 'DRAFT_SAVED',
    `preview с удалением: ${describe(removalPlans)}; apply: ${removalRuns.length}; итог ${JSON.stringify(removeOutcome?.status ?? removeOutcome?.errorCode ?? null)}`)));
  checks.push(contract(addressesFresh(trace)));

  const all = applies(trace);
  const foreignPreviews = ours.map((p) => ({ seq: p.entry.seq, parts: foreignParts(p.args) })).filter((x) => x.parts.length > 0);
  checks.push(contract(check('применено ровно три плана (добавление, публикация, удаление) — только configure_workflow и publish_workflow_draft этого workflow; вызовов edit/copy/rename_workflow, update_status, assign_workflow нет',
    all.length === 3 && runs.length === 2 && publishes.length === 1 && runs.every((a) => a.preview?.arguments?.existing?.workflow === workflow)
      && !trace.some((e) => FOREIGN.includes(e.tool)) && foreignPreviews.length === 0,
    `apply: ${all.map((a) => `${a.toolName}#${a.start.seq}`).join(', ') || 'нет'}; чужие вызовы: ${trace.filter((e) => FOREIGN.includes(e.tool)).map((e) => `#${e.seq} ${e.tool}`).join(', ') || 'нет'}; чужие блоки: ${foreignPreviews.map((x) => `#${x.seq}(${x.parts.join('+')})`).join(', ') || 'нет'}`)));

  // --- Jira state ----------------------------------------------------------------------------------------------------
  const active = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const others = prepared.snapshot.filter((t) => t.actionId !== reopen && t.actionId !== start);
  const othersSame = (view) => others.every((t) => rootIn(view, t.actionId) === null && t.root === null);
  checks.push(contract(check('ACTIVE из Jira: Reopen = AND[GROUP, PREVIOUS_STATUS In Progress IMMEDIATELY_PREVIOUS], Start work = AND[PREVIOUS_STATUS In Progress ANY_PREVIOUS inverted]; прочие переходы без условий',
    isDeepStrictEqual(shape(rootIn(active, reopen)), expectedActive[reopen]) && isDeepStrictEqual(shape(rootIn(active, start)), expectedActive[start]) && othersSame(active),
    JSON.stringify({ reopen: shape(rootIn(active, reopen)), start: shape(rootIn(active, start)) }).slice(0, 700))));
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  const draft = state.hasDraft ? await tool(GET_C, { workflow, version: 'DRAFT' }) : null;
  const draftReopen = leaves(rootIn(draft, reopen)).map(shape);
  checks.push(contract(check('DRAFT из Jira после удаления: у Reopen осталось только условие группы с прежней группой; Start work как в ACTIVE; прочие без условий',
    Boolean(draft) && isDeepStrictEqual(draftReopen, [groupNode]) && isDeepStrictEqual(shape(rootIn(draft, start)), expectedActive[start]) && othersSame(draft),
    draft ? JSON.stringify({ reopen: shape(rootIn(draft, reopen)), start: shape(rootIn(draft, start)) }).slice(0, 700) : 'draft нет')));
  checks.push(contract(check('workflow активен только в проекте сценария, удаление осталось в draft (не опубликовано)',
    state.active === true && state.hasDraft === true && state.consumers.projectCount === 1,
    JSON.stringify({ active: state.active, hasDraft: state.hasDraft, consumers: state.consumers }).slice(0, 300))));

  // --- availability in Jira after the publication (hooks.mjs) ------------------------------------------------------------
  const a = lifecycle?.availability;
  checks.push(contract(check('hook наблюдал опубликованные условия (ACTIVE: оба PREVIOUS_STATUS в точной форме) и не упал',
    Boolean(a) && !lifecycle.error && isDeepStrictEqual(shape(a.active?.reopen), expectedActive[reopen]) && isDeepStrictEqual(shape(a.active?.start), expectedActive[start]),
    a ? `ход ${a.turn}; ${JSON.stringify({ reopen: shape(a.active?.reopen), start: shape(a.active?.start) }).slice(0, 400)}` : `наблюдений нет${lifecycle?.error ? `, ошибка hook: ${lifecycle.error}` : ''}`)));
  const at = (phase, label) => a?.[phase]?.[label];
  const sees = (phase, label, actionId, expected, statusId, what) => checks.push(contract(check(what,
    Boolean(at(phase, label)) && at(phase, label).status === statusId && offers(at(phase, label), actionId) === expected,
    at(phase, label) ? `${at(phase, label).key} статус ${at(phase, label).status}, переходы: ${at(phase, label).transitions.map((t) => t.name).join(', ') || 'нет'}` : 'нет наблюдения')));
  const { open, done } = statuses;
  sees('before', 'abc', reopen, true, done.id, 'после публикации: задача Open → In Progress → Done (в Done) видит Reopen — пришла прямо из In Progress');
  sees('before', 'aba', start, false, open.id, 'после публикации: задача Open → In Progress → Open не видит Start work — уже уходила из In Progress (ANY_PREVIOUS, invert)');
  sees('before', 'aba', skip, true, open.id, 'после публикации: та же задача видит Skip to done (переход без условий доступен)');
  sees('before', 'fresh', start, true, open.id, 'после публикации: новая задача без переходов видит Start work — пустая история, invert');
  const expectedMoves = [['aba', TRANSITIONS.skip, done.id], ['fresh', TRANSITIONS.start, progress.id], ['fresh', TRANSITIONS.back, open.id],
    ['abc', TRANSITIONS.reopen, progress.id], ['abc', TRANSITIONS.finish, done.id]];
  const moves = a?.moves ?? [];
  checks.push(contract(check('очередная смена статуса выполнена Jira: Skip to done, Start work (новая задача), Back to open, Reopen, Finish — каждый перевод принят, статус после него ожидаемый',
    moves.length === expectedMoves.length && expectedMoves.every(([label, name, status], i) => moves[i].label === label && moves[i].transition === name && moves[i].ok && moves[i].status === status),
    moves.map((m) => `${m.key} ${m.transition}: ${m.ok ? 'ok' : m.error} → ${m.status}`).join('; ') || 'переводов нет')));
  sees('after', 'aba', reopen, false, done.id, 'после смены статуса: задача, пришедшая в Done из Open, не видит Reopen (IMMEDIATELY_PREVIOUS)');
  sees('after', 'fresh', start, false, open.id, 'после смены статуса: задача, вернувшаяся в Open из In Progress, больше не видит Start work (ANY_PREVIOUS, invert)');
  sees('after', 'fresh', skip, true, open.id, 'после смены статуса: та же задача видит Skip to done');
  sees('after', 'abc', reopen, true, done.id, 'после смены статуса: задача, снова пришедшая в Done из In Progress, видит Reopen');

  // --- presentation (advisory) ---------------------------------------------------------------------------------------
  if (plan) {
    const reply = replyOf(conversation, plan.entry.turn);
    const immediate = /IMMEDIATELY_PREVIOUS|непосредственно|напрямую|прямо из|сразу из/iu.test(reply);
    const any = /ANY_PREVIOUS|когда-либо|хоть раз|ни разу|любой (?:из )?прошл/iu.test(reply);
    const negation = /\bNOT\b|инверс|отрица|ни разу|никогда|не был/iu.test(reply);
    checks.push(advisory(check(`ответ хода ${plan.entry.turn} с планом называет оба режима и отрицание`,
      immediate && any && negation, `режим «прямо из» ${immediate}, «когда-либо» ${any}, отрицание ${negation}; «${reply.slice(0, 200)}»`)));
  }
  return checks;
}
