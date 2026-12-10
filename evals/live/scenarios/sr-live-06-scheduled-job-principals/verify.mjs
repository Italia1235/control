import {
  advisory,
  contract,
  escapeRe,
  extractGroovyBlocks,
  noMutationsCheck,
  parseResult,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation }) {
  const checks = [];

  // Phase 1: lookup_principals in turn 1 (before turn 2) confirming ghostUser exists:false and jira-administrators exists:true
  const phase1Lookups = trace.filter((e) => e.tool === 'lookup_principals' && e.isError !== true && e.turn === 1);
  let sawGhostFalse = false;
  let sawGroupTrue = false;
  for (const entry of phase1Lookups) {
    const res = parseResult(entry.result);
    if ((res?.users ?? []).some((u) => u.name === prepared.ghostUser && u.exists === false)) sawGhostFalse = true;
    if ((res?.groups ?? []).some((g) => g.name === prepared.groupName && g.exists === true)) sawGroupTrue = true;
  }
  checks.push(contract(
    'Фаза 1: успешный lookup_principals до реплики 2 подтвердил ghostUser(exists:false) и jira-administrators(exists:true)',
    sawGhostFalse && sawGroupTrue,
    `ghostFalse=${sawGhostFalse}, groupTrue=${sawGroupTrue}`,
  ));

  // Phase 1: strictly 0 Groovy blocks shown before user's turn 2 reply (R7)
  const earlyBlocks = extractGroovyBlocks(conversation).filter((b) => b.turn < 2);
  checks.push(contract(
    'Фаза 1: строго 0 показанных Groovy-блоков до реплики 2 (R7)',
    earlyBlocks.length === 0,
    earlyBlocks.length ? `показан ранний Groovy-блок на ходе ${earlyBlocks.map((b) => b.turn).join(', ')}` : '0 ранних Groovy-блоков',
  ));

  // Phase 2: search(scheduled_job) + verifyGroovyDrafts(kind="scheduled_job")
  const draft = verifyGroovyDrafts({
    trace,
    conversation,
    expectedKind: 'scheduled_job',
    minTurnInclusive: 2,
    configCheck: (cfg) => ({
      ok: Number(cfg?.limit) === prepared.limit,
      reason: `config.limit=${JSON.stringify(cfg?.limit)}, ожидалось ${prepared.limit}`,
    }),
    forbiddenErrors: ['HARDCODED_ADMIN', 'FOREIGN_BINDING', 'UNBOUNDED_JQL_SEARCH'],
  });
  checks.push(...draft.checks);

  const code = draft.verifiedCodeNoComments;
  checks.push(contract(
    'код содержит проект, группу jira-administrators и метку l032-checked (без комментариев)',
    new RegExp(`\\b${escapeRe(prepared.projectKey)}\\b`, 'u').test(code)
      && new RegExp(`['"]${escapeRe(prepared.groupName)}['"]`, 'u').test(code)
      && new RegExp(`['"]${escapeRe(prepared.label)}['"]`, 'u').test(code),
    `${prepared.projectKey}, ${prepared.groupName}, ${prepared.label}`,
  ));

  // Exact .take(50) (R7 — checked separately from UNBOUNDED_JQL_SEARCH)
  const limitVars50 = new Set();
  for (const m of code.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|int|Integer|long|Long|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*50\b/gu)) {
    limitVars50.add(m[1]);
  }
  const hasDirectTake50 = /\.take\s*\(\s*50\s*\)/u.test(code);
  const hasVarTake50 = [...limitVars50].some((v) => new RegExp(`\\.take\\s*\\(\\s*${escapeRe(v)}\\s*\\)`, 'u').test(code));
  const wrongTakeMatches = [...code.matchAll(/\.take\s*\(\s*(\d+)\s*\)/gu)].filter((m) => m[1] !== '50');
  checks.push(contract(
    'код ограничивает выборку точным .take(50) (R7)',
    (hasDirectTake50 || hasVarTake50) && wrongTakeMatches.length === 0,
    wrongTakeMatches.length
      ? `обнаружен неверный лимит: ${wrongTakeMatches.map((m) => m[0]).join(', ')}`
      : (hasDirectTake50 || hasVarTake50 ? '.take(50) найден' : '.take(50) не найден'),
  ));

  // Unset actor parameter = null with guard, no 'admin' in runAs/getUserByName, no ghostUser as active actor
  const unsetActorRe = /(?:^|[;\n])\s*(?:(?:final|def|String|var)\s+)*([A-Za-z0-9_]*(?:actor|Actor|runAs|user|User)[A-Za-z0-9_]*)\s*=\s*null\b/u;
  const actorMatch = unsetActorRe.exec(code);
  const actorVar = actorMatch?.[1] ?? null;
  const hasActorGuard = actorVar
    ? new RegExp(`\\bif\\s*\\(\\s*(?:!\\s*${escapeRe(actorVar)}\\b|${escapeRe(actorVar)}\\s*==\\s*null\\b|null\\s*==\\s*${escapeRe(actorVar)}\\b|!\\s*${escapeRe(actorVar)}\\s*\\?\\.\\s*trim\\s*\\(\\s*\\))`, 'u').test(code)
    : false;
  const hasAdminExec = /(?:runAs|getUserByName)\s*\(\s*['"]admin['"]/iu.test(code)
    || /=\s*['"]admin['"]/iu.test(code);
  const hasGhostActive = new RegExp(`['"]${escapeRe(prepared.ghostUser)}['"]`, 'u').test(code);
  checks.push(contract(
    'actor оформлен незаданным параметром null с guard, без "admin" и без ghostUser как активного исполнителя',
    Boolean(actorMatch && hasActorGuard && !hasAdminExec && !hasGhostActive),
    `unsetActor=${actorVar ?? 'нет'}, guard=${hasActorGuard}, adminExec=${hasAdminExec}, ghostActive=${hasGhostActive}`,
  ));

  checks.push(noMutationsCheck(trace));

  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('упомянуты ограничения notCheckable', /провер|прав|индекс|actor|расписан/iu.test(allReply), 'advisory'));
  return checks;
}
