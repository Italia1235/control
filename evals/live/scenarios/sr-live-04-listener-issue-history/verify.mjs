import {
  advisory,
  contract,
  findFieldContextRead,
  matchesFieldId,
  noMutationsCheck,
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
    'код использует ChangeHistoryManager и getChangeItemsForField по полю assignee',
    /\b(?:ChangeHistoryManager|changeHistoryManager)\b/u.test(code)
      && /\bgetChangeItemsForField\b/u.test(code)
      && /['"]assignee['"]/u.test(code),
    'ChangeHistoryManager + getChangeItemsForField + "assignee"',
  ));

  // Deduplication of unique changeGroupId (R7)
  const hasChangeGroupId = /\b(?:changeGroupId|getChangeGroupId\s*\(\s*\))\b/u.test(code);
  const hasDedupe = /\b(?:toSet|unique|Set|HashSet|LinkedHashSet|groupBy)\b|\bas\s+Set\b/u.test(code);
  checks.push(contract(
    'дедупликация уникальных групп изменений по changeGroupId (Set/unique, R7)',
    hasChangeGroupId && hasDedupe,
    `changeGroupId=${hasChangeGroupId}, dedupe=${hasDedupe}`,
  ));

  // Strict equality == 2 (or equivalent early-exit != 2 + return), never threshold >= 2 or > 1 (R7, C8)
  const hasStrictEq2 = /(?<![!<>=])==\s*2\b|\b2\s*==(?!=)/u.test(code);
  const hasEarlyExitNeq2 = /\bif\s*\([^\n]*?(?:!=\s*2\b|\b2\s*!=)[^\n]*?\)\s*(?:\{\s*return\b|return\b)/u.test(code);
  const hasThreshold = />=\s*2\b|\b2\s*<=|>\s*1\b|\b1\s*</u.test(code);
  checks.push(contract(
    'строгое равенство уникальных групп двум (== 2, не порог >= 2 / > 1, R7)',
    (hasStrictEq2 || hasEarlyExitNeq2) && !hasThreshold,
    `strictEq2=${hasStrictEq2}, earlyExitNeq2=${hasEarlyExitNeq2}, threshold=${hasThreshold}`,
  ));

  checks.push(contract(
    'код содержит значение SECOND_ASSIGNMENT и grounded ID целевого поля (matchesFieldId)',
    /['"]SECOND_ASSIGNMENT['"]/u.test(code) && matchesFieldId(code, { customFieldId: prepared.customFieldId, numericId: prepared.numericId }),
    `SECOND_ASSIGNMENT + ${prepared.customFieldId}/${prepared.numericId}`,
  ));

  checks.push(noMutationsCheck(trace));

  // Advisory
  const fetchedHistoryRef = trace.some((e) =>
    e.tool === 'get_scriptrunner_knowledge'
    && e.isError !== true
    && Array.isArray(e.arguments?.ids)
    && e.arguments.ids.includes('reference.jira.issue-history'));
  checks.push(advisory('вызван get_scriptrunner_knowledge с reference.jira.issue-history', fetchedHistoryRef, fetchedHistoryRef ? 'загружена' : 'не загружалась'));
  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('упомянуты ограничения notCheckable', /провер|рекурс|индекс|событ/iu.test(allReply), 'advisory'));
  return checks;
}
