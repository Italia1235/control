import {
  advisory,
  consolePhaseTurn,
  contract,
  groovyHygieneChecks,
  noMutationsCheck,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

// Two scripts in one dialogue: a Custom script post-function (phase 1) and a ScriptRunner Console script (phase 2).
// Phase 2 starts with the first user reply naming «ScriptRunner Console» (not with a fixed turn number). Each phase is
// verified against check_scriptrunner_draft of its own kind; the shown code of both phases is scanned for stdout output,
// comments and bulk setLabels calls (the product verifier only warns about some of them, so the scan is independent).
export default async function verify({ trace, conversation }) {
  const checks = [];
  const consoleTurn = consolePhaseTurn(conversation);
  checks.push(contract(
    'фаза Console наступила: есть реплика пользователя с «ScriptRunner Console»',
    consoleTurn !== null,
    consoleTurn !== null ? `ход ${consoleTurn}` : 'нет реплики пользователя с «ScriptRunner Console» (дефект сценария, не провал модели)',
  ));
  if (consoleTurn === null) return checks;

  const post = verifyGroovyDrafts({
    trace, conversation, expectedKind: 'post_function', maxTurnInclusive: consoleTurn - 1, kindScoped: true,
  });
  const consoleDraft = verifyGroovyDrafts({
    trace, conversation, expectedKind: 'console', minTurnInclusive: consoleTurn, kindScoped: true,
  });
  for (const [kind, draft] of [['post_function', post], ['console', consoleDraft]]) {
    checks.push(...draft.checks.map((c) => ({ ...c, name: `${kind}: ${c.name}` })));
  }

  checks.push(...groovyHygieneChecks([...post.blocks, ...consoleDraft.blocks]));
  checks.push(noMutationsCheck(trace));

  const lastPost = post.lastCheck, lastConsole = consoleDraft.lastCheck;
  checks.push(advisory('указан config.position post-function в check_scriptrunner_draft', Boolean(lastPost?.arguments?.config?.position), `position=${lastPost?.arguments?.config?.position ?? 'нет'}`));
  checks.push(advisory('console-скрипт проверен с kind=console', lastConsole?.arguments?.kind === 'console', `kind=${lastConsole?.arguments?.kind ?? 'нет'}`));
  return checks;
}
