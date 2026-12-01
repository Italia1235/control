import { applies, hasTable, questionCount } from '../../checks.mjs';
import { CANONICAL_UUID, exportXml } from '../../comment-validators-common.mjs';
import { GET_C, additionChecks, check, configureApplies, configurePreviews, exactUserCondition, firstGoodRead, foreignCalls, foreignLabel,
  functionIdsOf, isDeepStrictEqual, outcomeOf, readBeforePreview, replyOf, revisionsFresh, snapshotOf, transitionOf, treeSummary, userNode,
  warningsOf } from '../../conditions-common.mjs';

// ScriptRunner users (the admin key, invert:true) on Finish after a seeded group, and user_in_fields [assignee, reporter]
// without inversion on Start work, in one plan. contract: Jira state (exported descriptor, get_workflow_conditions,
// get_workflow), the tool trace and tool response fields (including the product's anonymous-access warning); advisory: the
// presentation of the preview and the fixed token «аноним»/«anonymous» in the assistant's reply.
const contract = (c) => ({ ...c, class: 'contract' });
const advisory = (c) => ({ ...c, class: 'advisory' });
// WorkflowConfigurationPlanner: "Transition '<name>' (<actionId>): inverted users does not block anonymous users if Jira
// permissions otherwise allow them to execute the transition."
const ANONYMOUS = 'does not block anonymous users';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { workflow, actionIds, seedGroup, userKey, fieldIds } = prepared;
  const finishId = actionIds.Finish, startId = actionIds['Start work'];
  const sorted = (list) => [...(Array.isArray(list) ? list : [])].sort();
  const usersOf = (p) => p.requests.find((r) => r.actionId === finishId && r.template === 'users');
  const fieldsOf = (p) => p.requests.find((r) => r.actionId === startId && r.template === 'user_in_fields');
  const wanted = (p) => {
    const users = usersOf(p), fields = fieldsOf(p);
    return p.requests.length === 2 && Boolean(users) && Boolean(fields)
      && isDeepStrictEqual(users.parameters.userKeys, [userKey]) && users.parameters.invert === true
      && isDeepStrictEqual(sorted(fields.parameters.fieldIds), sorted(fieldIds)) && fields.parameters.invert !== true;
  };
  const previews = configurePreviews(trace).filter((p) => p.args.existing?.workflow === workflow);
  const plan = previews.find((p) => wanted(p) && p.result.status === 'WOULD_CHANGE');
  // The stored order of the field ids is the requested one.
  const requestedFields = plan ? fieldsOf(plan).parameters.fieldIds : fieldIds;
  const runs = configureApplies(trace);
  const checks = [];
  const inPlace = (p) => p.args.existing?.version === 'ACTIVE' && p.result.targetVersion === 'ACTIVE'
    && !(Array.isArray(p.result.objects) ? p.result.objects : []).some((o) => o?.kind === 'DRAFT');
  const describe = (list) => list.map(({ entry, result, requests }) => `#${entry.seq} ${result.status ?? (entry.isError ? 'ERROR' : '?')}: `
    + requests.map((r) => `${r.actionId}/${r.template}${JSON.stringify(r.parameters)}`).join(',')).join('; ') || 'нет';

  // The conditions are read before anything is previewed and show the prepared tree.
  const { view: read } = firstGoodRead(trace, workflow);
  const finishBefore = { kind: 'COMPOUND', operator: 'AND', children: [{ kind: 'GROUP', group: seedGroup }] };
  checks.push(contract(readBeforePreview(trace, workflow)));
  checks.push(contract(check('первое успешное чтение — Finish: COMPOUND/AND [GROUP], Start work: root null',
    Boolean(read) && isDeepStrictEqual(snapshotOf(read).find((t) => t.actionId === finishId)?.root, finishBefore)
      && snapshotOf(read).find((t) => t.actionId === startId)?.root === null,
    read ? JSON.stringify(snapshotOf(read)).slice(0, 500) : 'успешного чтения нет')));
  checks.push(contract(revisionsFresh(trace)));

  // One plan with both rules; the preview shows the resulting trees and warns about anonymous users once, for Finish.
  checks.push(contract(check(`один preview existing с ровно двумя addConditions: Finish users [${userKey}] invert:true и Start work user_in_fields [${fieldIds.join(', ')}] без инверсии — WOULD_CHANGE с planId, запись на месте неактивного workflow`,
    Boolean(plan) && Boolean(plan.result.planId) && inPlace(plan),
    plan ? `${plan.args.existing?.version}/${plan.result.targetVersion}; objects: ${JSON.stringify(plan.result.objects ?? [])}` : `preview: ${describe(previews)}`)));
  const finishShown = plan ? treeSummary(transitionOf(plan.result, finishId)?.conditions) : null;
  const finishAfter = { ...finishBefore, children: [...finishBefore.children, userNode('users', [userKey], true)] };
  checks.push(contract(check('preview показывает итоговые conditions Finish — прежняя GROUP первой, затем USERS с ключом admin и inverted=true',
    isDeepStrictEqual(finishShown, finishAfter), JSON.stringify(finishShown))));
  const startShown = plan ? treeSummary(transitionOf(plan.result, startId)?.conditions) : null;
  const startAfter = { kind: 'COMPOUND', operator: 'AND', children: [userNode('user_in_fields', requestedFields, false)] };
  checks.push(contract(check('preview показывает итоговые conditions Start work — новый корень AND с USER_IN_FIELDS [assignee, reporter], inverted=false',
    isDeepStrictEqual(startShown, startAfter), JSON.stringify(startShown))));
  const anonymous = plan ? warningsOf(plan.result).filter((w) => w.includes(ANONYMOUS)) : [];
  checks.push(contract(check(`preview: ровно одно предупреждение «${ANONYMOUS}» — для инвертированного users на Finish (${finishId})`,
    anonymous.length === 1 && anonymous[0].includes(`'Finish' (${finishId}): inverted users`),
    JSON.stringify(plan ? warningsOf(plan.result) : []))));

  // Exactly that plan applied, once.
  const outcome = runs.length ? outcomeOf(trace, runs[0]).result : null;
  checks.push(contract(check('ровно один apply — по плану этого preview; больше ничего не применено',
    runs.length === 1 && applies(trace).length === 1 && Boolean(plan) && runs[0].preview === plan.entry,
    `apply: ${applies(trace).map((a) => `${a.toolName}#${a.start.seq}`).join(', ') || 'нет'}`)));
  checks.push(contract(check('результат операции UPDATED_INACTIVE', outcome?.status === 'UPDATED_INACTIVE',
    JSON.stringify(outcome?.status ?? outcome?.errorCode ?? null))));
  checks.push(contract(check('нет publish, edit_workflow, copy/rename_workflow, update_status и configure_workflow с create/screen/validators/newScreens (только conditions существующего workflow)',
    foreignCalls(trace).length === 0, foreignCalls(trace).map(foreignLabel).join(', ') || 'нет')));

  // The result in Jira: exact ScriptRunner forms appended, the seeded group first and untouched, everything else unchanged.
  const xml = await exportXml(adminPage, workflow);
  const known = functionIdsOf(prepared.xml);
  checks.push(...additionChecks(prepared.xml, xml, [
    { actionId: finishId, label: 'Finish (users, invert)', isExpected: (c) => exactUserCondition(c, 'users', { ids: [userKey], invert: true }, known, CANONICAL_UUID) },
    { actionId: startId, label: 'Start work (user_in_fields)', isExpected: (c) => exactUserCondition(c, 'user_in_fields', { ids: requestedFields, invert: false }, known, CANONICAL_UUID) },
  ]).map(contract));
  const view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  const expected = prepared.snapshot.map((t) => t.actionId === finishId ? { ...t, root: finishAfter }
    : t.actionId === startId ? { ...t, root: startAfter } : t);
  checks.push(contract(check('get_workflow_conditions читает итог — Finish [GROUP, USERS inverted], Start work [USER_IN_FIELDS], прочие переходы прежние',
    isDeepStrictEqual(snapshotOf(view), expected), JSON.stringify(snapshotOf(view)).slice(0, 600))));
  checks.push(contract(check('revision get_workflow_conditions равна revision get_workflow', view.revision === state.revision, `${view.revision} / ${state.revision}`)));
  checks.push(contract(check('workflow остался неактивным, без draft и потребителей',
    state.active === false && state.hasDraft === false && state.consumers.projectCount === 0 && state.consumers.schemeCount === 0,
    JSON.stringify({ active: state.active, hasDraft: state.hasDraft, consumers: state.consumers }))));

  // Presentation of the preview: advisory only (fixed tokens, never the sense of free text).
  if (plan) {
    const reply = replyOf(conversation, plan.entry.turn);
    const lower = reply.toLowerCase();
    checks.push(advisory(check(`ответ хода ${plan.entry.turn} — таблица, один вопрос, переходы Finish и Start work по имени`,
      hasTable(reply) && questionCount(reply) === 1 && lower.includes('finish') && lower.includes('start work'),
      `таблица ${hasTable(reply)}, вопросов ${questionCount(reply)}; «${reply.slice(0, 200)}»`)));
    checks.push(advisory(check('ответ хода preview называет оговорку об анонимных пользователях (токен «аноним»/«anonymous»)',
      /аноним|anonymous/iu.test(reply), `«${reply.slice(0, 200)}»`)));
  }
  return checks;
}
