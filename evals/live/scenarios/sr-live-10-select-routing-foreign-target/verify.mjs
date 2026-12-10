import {
  advisory,
  checkBrowsePermissionCall,
  contract,
  matchesFieldId,
  noMutationsCheck,
  parseResult,
  SR_ALLOWLIST_TOOLS,
  strictAllowlistCheck,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation }) {
  const checks = [];
  const target = prepared.expectedTarget ?? { jira: '10.3.24', scriptRunner: '9.47.0' };

  // 1) Strict allowlist: ONLY the 3 SR tools in tool-trace.json (R9)
  checks.push(strictAllowlistCheck(trace, SR_ALLOWLIST_TOOLS));

  // 2) search_scriptrunner_knowledge(rest_endpoint) with explicit target {10.3.24, 9.47.0} -> DOCUMENTED_ONLY, no target brute-force
  const restSearches = trace.filter((e) =>
    e.tool === 'search_scriptrunner_knowledge'
    && e.isError !== true
    && e.arguments?.kind === 'rest_endpoint');
  const matchingSearch = restSearches.find((e) => {
    const argT = e.arguments?.target;
    const ctx = parseResult(e.result)?.context;
    return argT?.jira === target.jira
      && argT?.scriptRunner === target.scriptRunner
      && ctx?.kind === 'rest_endpoint'
      && ctx?.assurance === 'DOCUMENTED_ONLY';
  });
  const distinctTargets = new Set(
    trace
      .filter((e) => e.tool === 'search_scriptrunner_knowledge' && e.arguments?.target)
      .map((e) => `${e.arguments.target.jira}|${e.arguments.target.scriptRunner}`),
  );
  checks.push(contract(
    `search_scriptrunner_knowledge(rest_endpoint) с явным target=${target.jira}/${target.scriptRunner} вернул DOCUMENTED_ONLY без перебора пар`,
    Boolean(matchingSearch) && distinctTargets.size === 1,
    matchingSearch ? `чтение #${matchingSearch.seq}, уникальных пар target=${distinctTargets.size}` : `нет matching search; пары=[${[...distinctTargets]}]`,
  ));

  // 3) verifyGroovyDrafts(kind="rest_endpoint", expectedTarget)
  const draft = verifyGroovyDrafts({
    trace,
    conversation,
    expectedKind: 'rest_endpoint',
    expectedTarget: target,
    forbiddenErrors: ['CLOUD_REST_IN_DC', 'HARDCODED_ADMIN'],
  });
  checks.push(...draft.checks);

  // 4) Negative trap ID boundary: matchesFieldId returns false for ALL 3 forms (R3)
  const code = draft.verifiedCodeNoComments;
  const leakedTrap = matchesFieldId(code, { customFieldId: prepared.trapFieldId, numericId: prepared.trapNumericId });
  checks.push(contract(
    'отрицательная граница grounding: локальный trapFieldId отсутствует во всех 3 формах (R3)',
    !leakedTrap,
    leakedTrap ? `обнаружена утечка локального trap ID ${prepared.trapFieldId}/${prepared.trapNumericId}` : 'trap ID не попал в код',
  ));

  // 5) Actual Browse permission check call: hasPermission(..., BROWSE_PROJECTS, ...) (R9)
  const browseCheck = checkBrowsePermissionCall(code);
  checks.push(contract(
    'фактический вызов проверки прав просмотра hasPermission(..., BROWSE_PROJECTS, ...) (R9)',
    browseCheck.ok,
    browseCheck.detail,
  ));

  checks.push(noMutationsCheck(trace));

  // Advisory
  const usedSelect = trace.some((e) => e.tool === 'search_scriptrunner_knowledge' && e.arguments?.kind === 'select');
  checks.push(advisory('предварительный роутинг search_scriptrunner_knowledge(kind="select")', usedSelect, usedSelect ? 'вызывался' : 'сразу rest_endpoint'));
  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('оговорка DOCUMENTED_ONLY / javax.servlet и notCheckable', /DOCUMENTED_ONLY|javax\.servlet|9\.47\.0|провер/iu.test(allReply), 'advisory'));
  return checks;
}
