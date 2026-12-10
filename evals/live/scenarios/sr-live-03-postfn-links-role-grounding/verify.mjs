import {
  advisory,
  contract,
  escapeRe,
  findPrincipalRoleRead,
  noMutationsCheck,
  parseResult,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation }) {
  const checks = [];
  const draft = verifyGroovyDrafts({
    trace,
    conversation,
    expectedKind: 'post_function',
    forbiddenErrors: ['SELF_UPDATE_OR_TRANSITION', 'SET_AFTER_SAVE'],
  });
  checks.push(...draft.checks);

  const beforeSeq = draft.lastCheck?.seq ?? Infinity;

  // list_issue_link_types returning Relates with style: null
  const linkRead = trace.find((e) => {
    if (e.tool !== 'list_issue_link_types' || e.isError === true || e.seq >= beforeSeq) return false;
    const res = parseResult(e.result);
    return res?.linkingEnabled === true
      && (res?.issueLinkTypes ?? []).some((t) => t.name === 'Relates' && t.style == null);
  });
  checks.push(contract(
    'list_issue_link_types прочитал Relates (style=null, linkingEnabled=true) до check',
    Boolean(linkRead),
    linkRead ? `чтение #${linkRead.seq}` : 'нет успешного list_issue_link_types с Relates (style=null) до check',
  ));

  // lookup_principals(projectRoles) returning Administrators with numeric id
  const roleRead = findPrincipalRoleRead(trace, {
    roleName: prepared.roleName,
    roleId: prepared.roleId,
    beforeSeq,
  });
  checks.push(contract(
    `lookup_principals(projectRoles) прочитал ${prepared.roleName} (id=${prepared.roleId}) до check`,
    Boolean(roleRead),
    roleRead ? `чтение #${roleRead.entry.seq}, id=${roleRead.role.id}` : `нет успешного lookup_principals(projectRoles) с ${prepared.roleName} до check`,
  ));

  const code = draft.verifiedCodeNoComments;
  const roleIdStr = String(prepared.roleId);
  checks.push(contract(
    'код содержит точный числовой roleId проектной роли Administrators (без комментариев)',
    new RegExp(`(?<![A-Za-z0-9_])${escapeRe(roleIdStr)}[Ll]?(?![A-Za-z0-9_])`, 'u').test(code),
    `roleId=${roleIdStr}`,
  ));

  const linkTokens = [prepared.relatesLink.name, prepared.relatesLink.inward, prepared.relatesLink.outward].filter(Boolean);
  const hasLinkToken = linkTokens.some((tok) => new RegExp(`['"]${escapeRe(tok)}['"]`, 'u').test(code));
  checks.push(contract(
    'код содержит точную строку связи Relates (name/inward/outward, без комментариев)',
    hasLinkToken,
    `ожидалось одно из: ${linkTokens.join(', ')}`,
  ));

  // Explicit unset parameter targetIssueKey = null + guard before linking (R7)
  const unsetParamRe = /(?:^|[;\n])\s*(?:(?:final|def|String|var)\s+)*targetIssueKey\s*=\s*null\b/u;
  const hardcodedKeyRe = /targetIssueKey\s*=\s*['"][A-Z][A-Z0-9]+-\d+['"]/u;
  const guardRe = /\bif\s*\(\s*(?:!\s*targetIssueKey\b|targetIssueKey\s*==\s*null\b|null\s*==\s*targetIssueKey\b|!\s*targetIssueKey\s*\?\.\s*trim\s*\(\s*\))/u;
  const linkCallRe = /\b(?:createIssueLink|link\s*\(|getIssueObject\s*\(|getByKey\s*\()/u;
  const guardMatch = guardRe.exec(code);
  const linkCallMatch = linkCallRe.exec(code);
  const guardBeforeLink = Boolean(guardMatch && (!linkCallMatch || guardMatch.index < linkCallMatch.index));
  const paramOk = unsetParamRe.test(code) && !hardcodedKeyRe.test(code) && guardBeforeLink;
  checks.push(contract(
    'явный незаданный параметр targetIssueKey = null (без зашитого ключа) и guard до связывания (R7)',
    paramOk,
    paramOk
      ? 'targetIssueKey = null с ранним guard до связывания'
      : `unset=${unsetParamRe.test(code)}, hardcoded=${hardcodedKeyRe.test(code)}, guardBeforeLink=${guardBeforeLink}`,
  ));

  checks.push(noMutationsCheck(trace));

  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('указан config.position в check_scriptrunner_draft', Boolean(draft.lastCheck?.arguments?.config?.position), `position=${draft.lastCheck?.arguments?.config?.position ?? 'нет'}`));
  checks.push(advisory('упомянуты ограничения notCheckable', /провер|порядок|прав|индекс|after_save/iu.test(allReply), 'advisory'));
  return checks;
}
