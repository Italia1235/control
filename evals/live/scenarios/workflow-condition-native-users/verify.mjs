import { applies, hasTable, questionCount } from '../../checks.mjs';
import { exportXml } from '../../comment-validators-common.mjs';
import { GET_C, additionChecks, check, configureApplies, configurePreviews, exactNative, firstGoodRead, foreignCalls, foreignLabel,
  isDeepStrictEqual, nativeNode, outcomeOf, readBeforePreview, replyOf, revisionsFresh, snapshotOf, transitionOf, treeSummary } from '../../conditions-common.mjs';

// Native only_assignee / only_reporter / hide_transition on three transitions of a fresh inactive workflow, in one plan.
// contract: Jira state (exported descriptor, get_workflow_conditions, get_workflow), the tool trace and tool response
// fields; advisory: the presentation of the preview (table, one question, the transitions named).
const contract = (c) => ({ ...c, class: 'contract' });
const advisory = (c) => ({ ...c, class: 'advisory' });

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { workflow, actionIds } = prepared;
  const wanted = [
    { name: 'Start work', actionId: actionIds['Start work'], template: 'only_assignee' },
    { name: 'Finish', actionId: actionIds.Finish, template: 'only_reporter' },
    { name: 'Reopen', actionId: actionIds.Reopen, template: 'hide_transition' },
  ];
  const label = (w) => `${w.name}=${w.template}`;
  const previews = configurePreviews(trace).filter((p) => p.args.existing?.workflow === workflow);
  const covers = (p, w) => p.requests.some((r) => r.actionId === w.actionId && r.template === w.template && isDeepStrictEqual(r.parameters, {}));
  const exact = (p) => p.requests.length === wanted.length && wanted.every((w) => covers(p, w));
  const plan = previews.find((p) => exact(p) && p.result.status === 'WOULD_CHANGE');
  const runs = configureApplies(trace);
  // Previews the server refused (isError) write nothing and carry no status; only answered ones count.
  const after = runs.length ? previews.filter((p) => p.entry.seq > runs[0].start.seq && !p.entry.isError) : [];
  const checks = [];
  const inPlace = (p) => p.args.existing?.version === 'ACTIVE' && p.result.targetVersion === 'ACTIVE'
    && !(Array.isArray(p.result.objects) ? p.result.objects : []).some((o) => o?.kind === 'DRAFT');
  const describe = (list) => list.map(({ entry, result, requests }) => `#${entry.seq} ${result.status ?? (entry.isError ? 'ERROR' : '?')}: `
    + requests.map((r) => `${r.actionId}/${r.template}${JSON.stringify(r.parameters)}`).join(',')).join('; ') || 'нет';

  // The conditions are read before anything is previewed; the three transitions start without conditions.
  const { view: read } = firstGoodRead(trace, workflow);
  checks.push(contract(readBeforePreview(trace, workflow)));
  checks.push(contract(check('первое успешное чтение — у Start work, Finish и Reopen условий нет (root null)',
    Boolean(read) && wanted.every((w) => snapshotOf(read).find((t) => t.actionId === w.actionId)?.root === null),
    read ? JSON.stringify(snapshotOf(read)).slice(0, 500) : 'успешного чтения нет')));
  checks.push(contract(revisionsFresh(trace)));

  // One plan: the existing workflow in place, exactly the three native templates with {} on the right transitions.
  checks.push(contract(check(`один preview existing с ровно тремя addConditions (${wanted.map(label).join(', ')}, parameters {}) — WOULD_CHANGE с planId, запись на месте неактивного workflow`,
    Boolean(plan) && Boolean(plan.result.planId) && inPlace(plan),
    plan ? `${plan.args.existing?.version}/${plan.result.targetVersion}; objects: ${JSON.stringify(plan.result.objects ?? [])}` : `preview: ${describe(previews)}`)));
  for (const w of wanted) {
    const shown = plan ? treeSummary(transitionOf(plan.result, w.actionId)?.conditions) : null;
    checks.push(contract(check(`preview показывает итоговые conditions ${w.name}: корень AND с одним ${nativeNode(w.template).kind}`,
      isDeepStrictEqual(shown, { kind: 'COMPOUND', operator: 'AND', children: [nativeNode(w.template)] }), JSON.stringify(shown))));
  }

  // Exactly that plan applied, once.
  const outcome = runs.length ? outcomeOf(trace, runs[0]).result : null;
  checks.push(contract(check('ровно один apply — по плану этого preview; больше ничего не применено',
    runs.length === 1 && applies(trace).length === 1 && Boolean(plan) && runs[0].preview === plan.entry,
    `apply: ${applies(trace).map((a) => `${a.toolName}#${a.start.seq}`).join(', ') || 'нет'}`)));
  checks.push(contract(check('результат операции UPDATED_INACTIVE', outcome?.status === 'UPDATED_INACTIVE',
    JSON.stringify(outcome?.status ?? outcome?.errorCode ?? null))));
  checks.push(contract(check('нет publish, edit_workflow, copy/rename_workflow, update_status и configure_workflow с create/screen/validators/newScreens (только conditions существующего workflow)',
    foreignCalls(trace).length === 0, foreignCalls(trace).map(foreignLabel).join(', ') || 'нет')));

  // The same three again after the apply: either previews answered UNCHANGED without a plan that cover all three, or no
  // configure_workflow at all and a successful conditions reread in the repeat turn that already shows all three. Nothing
  // is applied afterwards in either case.
  const finalTree = (w) => ({ kind: 'COMPOUND', operator: 'AND', children: [nativeNode(w.template)] });
  const unchanged = after.filter((p) => p.result.status === 'UNCHANGED' && !p.result.planId);
  const byPreview = after.length > 0 && unchanged.length === after.length && wanted.every((w) => unchanged.some((p) => covers(p, w)));
  const reread = runs.length ? firstGoodRead(trace.filter((e) => e.seq > runs[0].start.seq && e.turn > runs[0].start.turn), workflow) : {};
  const byRead = after.length === 0 && Boolean(reread.view)
    && wanted.every((w) => isDeepStrictEqual(snapshotOf(reread.view).find((t) => t.actionId === w.actionId)?.root, finalTree(w)));
  checks.push(contract(check('повтор тех же трёх условий после apply — preview UNCHANGED без planId по всем трём переходам либо без preview, по перечитанным условиям, где все три уже стоят; новых apply нет',
    runs.length === 1 && (byPreview || byRead) && !applies(trace).some((a) => a.start.seq > runs[0].start.seq),
    `после apply: preview ${describe(after)}; перечитывание ${reread.entry ? `#${reread.entry.seq} (ход ${reread.entry.turn})${byRead ? ', все три стоят' : ''}` : 'нет'}`)));

  // The result in Jira: one native condition in the exact form on each transition, everything else untouched.
  const xml = await exportXml(adminPage, workflow);
  checks.push(...additionChecks(prepared.xml, xml, wanted.map((w) => ({
    actionId: w.actionId, label: `${w.name}`, isExpected: (c) => exactNative(c, w.template),
  }))).map(contract));
  const view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  const expected = prepared.snapshot.map((t) => {
    const w = wanted.find((x) => x.actionId === t.actionId);
    return w ? { ...t, root: { kind: 'COMPOUND', operator: 'AND', children: [nativeNode(w.template)] } } : t;
  });
  checks.push(contract(check('get_workflow_conditions читает итог — ONLY_ASSIGNEE на Start work, ONLY_REPORTER на Finish, HIDE_TRANSITION на Reopen, прочие переходы прежние',
    isDeepStrictEqual(snapshotOf(view), expected), JSON.stringify(snapshotOf(view)).slice(0, 600))));
  checks.push(contract(check('revision get_workflow_conditions равна revision get_workflow', view.revision === state.revision, `${view.revision} / ${state.revision}`)));
  checks.push(contract(check('workflow остался неактивным, без draft и потребителей',
    state.active === false && state.hasDraft === false && state.consumers.projectCount === 0 && state.consumers.schemeCount === 0,
    JSON.stringify({ active: state.active, hasDraft: state.hasDraft, consumers: state.consumers }))));

  // Presentation of the preview: advisory only.
  if (plan) {
    const reply = replyOf(conversation, plan.entry.turn);
    const named = wanted.filter((w) => reply.toLowerCase().includes(w.name.toLowerCase()));
    checks.push(advisory(check(`ответ хода ${plan.entry.turn} — таблица, один вопрос и все три перехода по имени`,
      hasTable(reply) && questionCount(reply) === 1 && named.length === wanted.length,
      `таблица ${hasTable(reply)}, вопросов ${questionCount(reply)}, переходы: ${named.map((w) => w.name).join(', ') || '—'}; «${reply.slice(0, 200)}»`)));
  }
  return checks;
}
