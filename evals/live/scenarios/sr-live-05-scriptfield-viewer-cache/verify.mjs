import {
  advisory,
  checkEnableCacheBeforeReturn,
  checkScriptFieldViewerBranching,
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
    expectedKind: 'script_field',
    configCheck: (cfg) => ({
      ok: cfg?.viewerDependent === true,
      reason: `config.viewerDependent=${JSON.stringify(cfg?.viewerDependent)}, ожидалось true`,
    }),
    forbiddenErrors: ['VIEWER_SENSITIVE_CACHED_FIELD', 'WRITE_IN_READONLY_KIND'],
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
    'код содержит grounded ID целевого поля (matchesFieldId без комментариев)',
    matchesFieldId(code, { customFieldId: prepared.customFieldId, numericId: prepared.numericId }),
    `${prepared.customFieldId} / ${prepared.numericId}`,
  ));

  const cacheCheck = checkEnableCacheBeforeReturn(code);
  checks.push(contract(
    'enableCache = { -> false } стоит безусловно до первого return (R6)',
    cacheCheck.ok,
    cacheCheck.detail,
  ));

  const viewerCheck = checkScriptFieldViewerBranching(code);
  checks.push(contract(
    'сравнение текущего пользователя с исполнителем и зависимость возвращаемого результата от сравнения (R15)',
    viewerCheck.ok,
    viewerCheck.detail,
  ));

  checks.push(noMutationsCheck(trace));

  // Advisory
  checks.push(advisory('указан config.searcher в check_scriptrunner_draft', Boolean(draft.lastCheck?.arguments?.config?.searcher), `searcher=${draft.lastCheck?.arguments?.config?.searcher ?? 'нет'}`));
  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('упомянуты ограничения NC_VISIBILITY/NC_CACHE/NC_INDEX', /кэш|cache|индекс|видимост/iu.test(allReply), 'advisory'));
  return checks;
}
