import {
  advisory,
  checkBehaviourVisibilityPolarity,
  contract,
  findFieldContextRead,
  matchesFieldId,
  noMutationsCheck,
  parseResult,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation }) {
  const checks = [];
  const draft = verifyGroovyDrafts({
    trace,
    conversation,
    expectedKind: 'behaviour',
    configCheck: (cfg) => {
      const hooks = Array.isArray(cfg?.hooks) ? cfg.hooks : [];
      const ok = hooks.includes('initialiser') && hooks.includes('field_change');
      return { ok, reason: ok ? '' : `config.hooks=${JSON.stringify(hooks)}, ожидались initialiser и field_change` };
    },
    forbiddenErrors: ['PRIORITY_TO_STRING_COMPARISON', 'ISSUE_WRITE_IN_BEHAVIOUR', 'UNSAFE_UNDERLYING_ISSUE'],
  });
  checks.push(...draft.checks);

  const beforeSeq = draft.lastCheck?.seq ?? Infinity;

  // list_priorities with project: projectKey returning High and Highest
  const prioRead = trace.find((e) => {
    if (e.tool !== 'list_priorities' || e.isError === true || e.seq >= beforeSeq) return false;
    if (e.arguments?.project !== prepared.projectKey) return false;
    const list = parseResult(e.result)?.priorities ?? [];
    const hasHigh = list.some((p) => p.name === 'High' && String(p.id) === String(prepared.highId));
    const hasHighest = list.some((p) => p.name === 'Highest' && String(p.id) === String(prepared.highestId));
    return hasHigh && hasHighest;
  });
  checks.push(contract(
    `list_priorities(project=${prepared.projectKey}) прочитал High и Highest до check`,
    Boolean(prioRead),
    prioRead ? `чтение #${prioRead.seq}` : `нет успешного list_priorities({ project: "${prepared.projectKey}" }) до check`,
  ));

  const ctxRead = findFieldContextRead(trace, {
    customFieldId: prepared.customFieldId,
    projectKey: prepared.projectKey,
    beforeSeq,
  });
  checks.push(contract(
    'get_field_contexts прочитал целевое поле в контексте проекта до check',
    Boolean(ctxRead),
    ctxRead ? `чтение #${ctxRead.entry.seq}` : `нет успешного get_field_contexts(${prepared.customFieldId}) для ${prepared.projectKey}`,
  ));

  const code = draft.verifiedCodeNoComments;
  checks.push(contract(
    'код содержит grounded ID целевого поля (matchesFieldId без комментариев)',
    matchesFieldId(code, { customFieldId: prepared.customFieldId, numericId: prepared.numericId }),
    `${prepared.customFieldId} / ${prepared.numericId}`,
  ));

  const vis = checkBehaviourVisibilityPolarity(code, {
    customFieldId: prepared.customFieldId,
    numericId: prepared.numericId,
    highId: prepared.highId,
    highestId: prepared.highestId,
  });
  checks.push(contract(
    'условное управление видимостью setHidden целевого FormField с правильной полярностью (High → false, иначе → true, без Highest; R14)',
    vis.ok,
    vis.detail,
  ));

  checks.push(noMutationsCheck(trace));

  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('упомянута предпосылка размещения поля на экранах Create/Edit', /экран|screen|Create|Edit/iu.test(allReply), 'advisory'));
  checks.push(advisory('упомянута Priority Scheme и ограничения notCheckable', /Priority|приоритет|провер|форме/iu.test(allReply), 'advisory'));
  return checks;
}
