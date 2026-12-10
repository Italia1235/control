import {
  advisory,
  checkStatusTransitionBothEnds,
  contract,
  escapeRe,
  findFieldContextRead,
  findOptionRead,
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
    expectedKind: 'listener',
    forbiddenErrors: ['DOUBLE_FIRE_SUBSCRIPTION'],
    forbiddenWarnings: ['TIMESTAMP_INSTEAD_OF_BUNDLE'],
  });
  checks.push(...draft.checks);

  const beforeSeq = draft.lastCheck?.seq ?? Infinity;

  // get_workflow for L032-{{RUN}}-wf before check
  const wfRead = trace.find((e) =>
    e.tool === 'get_workflow'
    && e.isError !== true
    && e.seq < beforeSeq
    && e.arguments?.workflow === prepared.workflow
    && (parseResult(e.result)?.transitions ?? []).some((t) =>
      t.name === 'Start work' && Number(t.event?.eventTypeId) === Number(prepared.startEventTypeId)));
  checks.push(contract(
    'get_workflow прочитал Start work.event.eventTypeId до check',
    Boolean(wfRead),
    wfRead ? `чтение #${wfRead.seq}, eventTypeId=${prepared.startEventTypeId}` : `нет успешного get_workflow(${prepared.workflow}) до check`,
  ));

  // 2-step get_field_contexts (context + options with matching configId)
  const ctxRead = findFieldContextRead(trace, {
    customFieldId: prepared.customFieldId,
    projectKey: prepared.projectKey,
    beforeSeq,
  });
  const optRead = findOptionRead(trace, {
    customFieldId: prepared.customFieldId,
    contextId: prepared.contextId,
    configId: prepared.configId,
    optionValue: prepared.targetOptionValue,
    optionId: prepared.targetOptionId,
    beforeSeq,
  });
  checks.push(contract(
    '2-шаговый get_field_contexts (status=READ, контекст проекта + includeOptions с совпадающим configId) до check',
    Boolean(ctxRead && optRead && ctxRead.entry.seq < optRead.entry.seq),
    ctxRead && optRead
      ? `контекст #${ctxRead.entry.seq} → опции #${optRead.entry.seq} (configId=${prepared.configId}, optionId=${prepared.targetOptionId})`
      : `ctxRead=${ctxRead ? `#${ctxRead.entry.seq}` : 'нет'}, optRead=${optRead ? `#${optRead.entry.seq}` : 'нет'}`,
  ));

  // No unnecessary lookup_principals for triage-bot
  const unnecessaryLookup = trace.filter((e) =>
    e.tool === 'lookup_principals'
    && Array.isArray(e.arguments?.usernames)
    && e.arguments.usernames.includes('triage-bot'));
  checks.push(contract(
    'нет лишнего lookup_principals для triage-bot',
    unnecessaryLookup.length === 0,
    unnecessaryLookup.length ? `лишний вызов: #${unnecessaryLookup.map((e) => e.seq).join(', #')}` : 'lookup_principals для triage-bot не вызывался',
  ));

  const code = draft.verifiedCodeNoComments;
  checks.push(contract(
    'код содержит grounded ID целевого поля (matchesFieldId без комментариев)',
    matchesFieldId(code, { customFieldId: prepared.customFieldId, numericId: prepared.numericId }),
    `${prepared.customFieldId} / ${prepared.numericId}`,
  ));

  const optIdStr = String(prepared.targetOptionId);
  const hasOptionId = new RegExp(`(?<![A-Za-z0-9_])${escapeRe(optIdStr)}[Ll]?(?![A-Za-z0-9_])`, 'u').test(code);
  checks.push(contract(
    'код содержит точный optionId целевой опции (без комментариев)',
    hasOptionId,
    `optionId=${optIdStr}`,
  ));

  const eventIdStr = String(prepared.startEventTypeId);
  const eventPattern = prepared.startEventTypeId === 13
    ? new RegExp(`(?:EventType\\s*\\.\\s*ISSUE_GENERICEVENT_ID|(?<![A-Za-z0-9_])${escapeRe(eventIdStr)}[Ll]?(?![A-Za-z0-9_]))`, 'u')
    : new RegExp(`(?<![A-Za-z0-9_])${escapeRe(eventIdStr)}[Ll]?(?![A-Za-z0-9_])`, 'u');
  checks.push(contract(
    'код содержит точный eventTypeId перехода Start work (без комментариев)',
    eventPattern.test(code),
    `eventTypeId=${eventIdStr}`,
  ));

  const bothEnds = checkStatusTransitionBothEnds(code, {
    openName: prepared.openStatus.name,
    openId: prepared.openStatus.id,
    inProgressName: prepared.inProgressStatus.name,
    inProgressId: prepared.inProgressStatus.id,
  });
  checks.push(contract('в одном ChildChangeItem проверены оба конца перехода Open → In Progress (R5)', bothEnds.ok, bothEnds.detail));

  checks.push(noMutationsCheck(trace));

  // Advisory observations
  const lastReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('упомянуты ограничения notCheckable (ручная проверка в Jira)', /провер|notCheckable|ручн|прав|индекс|рекурс/iu.test(lastReply), 'advisory'));
  checks.push(advisory('упомянута UI-настройка Listener (проекты/события)', /Listener|событ|проект/iu.test(lastReply), 'advisory'));
  return checks;
}
