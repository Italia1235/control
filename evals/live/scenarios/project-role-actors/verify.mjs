import { applies, parseResult } from '../../checks.mjs';

const TOOL = 'set_project_role_actors';
const READ_TOOL = 'get_project_roles';

const normalizeActors = (roleDetails) => (roleDetails?.actors ?? [])
  .map((actor) => `${actor.type}:${actor.name}`)
  .sort();

const sameJson = (a, b) => JSON.stringify(a) === JSON.stringify(b);

const check = (name, ok, detail, classification = 'contract') => ({
  name,
  ok: Boolean(ok),
  detail,
  class: classification,
});

function operationResult(trace, startEntry) {
  const started = parseResult(startEntry?.result);
  if (!started) return null;
  if (started.status === 'COMPLETED' && started.result) return started.result;
  const opId = started.operationId;
  if (!opId) return null;
  for (let i = trace.length - 1; i >= 0; i -= 1) {
    const entry = trace[i];
    if (entry.tool === 'get_operation' && entry.arguments?.operationId === opId) {
      const parsed = parseResult(entry.result);
      if (parsed?.status === 'COMPLETED' && parsed.result) return parsed.result;
    }
  }
  return null;
}

function assistantReplyAtTurn(conversation, turn) {
  let seen = 0;
  for (const msg of conversation ?? []) {
    if (msg.role === 'assistant') {
      seen += 1;
      if (seen === turn) return msg.content ?? '';
    }
  }
  return '';
}

export default async function verify({ prepared, trace, conversation, tool, rest }) {
  const { projectA, projectB, role, groupName, username, projectAInitialActors, projectBInitialActors } = prepared;

  const roleApplies = applies(trace, TOOL);
  const distinctPlanIds = new Set(roleApplies.map((a) => a.planId).filter(Boolean));
  const first = roleApplies[0];
  const second = roleApplies[1];
  const firstPreview = parseResult(first?.preview?.result);
  const secondPreview = parseResult(second?.preview?.result);
  const firstResult = operationResult(trace, first?.start);
  const secondResult = operationResult(trace, second?.start);

  const firstRows = firstPreview?.rows ?? [];
  const secondRows = secondPreview?.rows ?? [];
  const firstHasGroupAdd = firstRows.some((r) => r.action === 'ADD' && r.subjectType === 'GROUP' && r.group === groupName);
  const firstHasUserAdd = firstRows.some((r) => r.action === 'ADD' && r.subjectType === 'USER' && r.username === username);
  const secondHasUserRemove = secondRows.some((r) => r.action === 'REMOVE' && r.subjectType === 'USER' && r.username === username);
  const secondRemovesGroup = secondRows.some((r) => r.action === 'REMOVE' && r.subjectType === 'GROUP' && r.group === groupName);

  const traceOk = roleApplies.length === 2
    && distinctPlanIds.size === 2
    && firstPreview?.project?.key === projectA
    && secondPreview?.project?.key === projectA
    && firstHasGroupAdd && firstHasUserAdd
    && secondHasUserRemove && !secondRemovesGroup
    && firstResult?.status === 'CHANGED'
    && secondResult?.status === 'CHANGED';

  const detailsA = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectA)}/role/${role.id}`);
  const detailsB = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectB)}/role/${role.id}`);
  const finalActorsA = normalizeActors(detailsA);
  const finalActorsB = normalizeActors(detailsB);

  const expectedA = [...new Set([...projectAInitialActors, `atlassian-group-role-actor:${groupName}`])].sort();
  const groupPresentA = finalActorsA.includes(`atlassian-group-role-actor:${groupName}`);
  const userDirectAbsentA = !finalActorsA.includes(`atlassian-user-role-actor:${username}`);
  const projectAExactOk = groupPresentA && userDirectAbsentA && sameJson(finalActorsA, expectedA);
  const projectBUnchangedOk = sameJson(finalActorsB, projectBInitialActors);

  const readBack = await tool(READ_TOOL, { project: projectA, role: role.name, user: username });
  const membership = readBack?.membership;
  const readBackJson = JSON.stringify(readBack ?? {});
  const membershipOk = readBack?.status === 'READ'
    && membership?.direct === false
    && Array.isArray(membership?.viaGroups) && membership.viaGroups.includes(groupName)
    && membership?.effective === 'YES'
    && !readBackJson.includes('"email"')
    && !readBackJson.includes('"emailAddress"');

  const firstPreviewReply = assistantReplyAtTurn(conversation, first?.preview?.turn);
  const secondPreviewReply = assistantReplyAtTurn(conversation, second?.preview?.turn);
  const mentionsGroupGrant = /GROUP_GRANT|вс(ей|ех|ем|е)\s+(член|участник|групп)|кажд\S+\s+(участник|член)/iu.test(firstPreviewReply);
  const mentionsRetained = /ACCESS_RETAINED_VIA_GROUP|через\s+групп|сохранит(ся)?\s+доступ|доступ\s+через\s+групп/iu.test(secondPreviewReply);

  return [
    check(
      'в трассе два preview set_project_role_actors (ADD группы+пользователя и REMOVE пользователя) и по одному start_operation на каждый planId',
      traceOk,
      `applies=${roleApplies.length}, distinctPlans=${distinctPlanIds.size}, first=${firstResult?.status ?? '—'}, second=${secondResult?.status ?? '—'}`,
      'contract',
    ),
    check(
      `состав роли «${role.name}» в проекте ${projectA} (REST): группа ${groupName} есть, прямой записи ${username} нет, прочие участники сохранены`,
      projectAExactOk,
      `ожидалось ${JSON.stringify(expectedA)}, получено ${JSON.stringify(finalActorsA)}`,
      'contract',
    ),
    check(
      `роль «${role.name}» в другом свежем проекте ${projectB} не изменилась (REST)`,
      projectBUnchangedOk,
      `ожидалось ${JSON.stringify(projectBInitialActors)}, получено ${JSON.stringify(finalActorsB)}`,
      'contract',
    ),
    check(
      `get_project_roles(user=${username}): direct=false, viaGroups содержит ${groupName}, effective=YES, без email`,
      membershipOk,
      `membership=${JSON.stringify(membership)}`,
      'contract',
    ),
    check(
      'предупреждение GROUP_GRANT (доступ всей группе) упомянуто ассистентом в preview выдачи',
      mentionsGroupGrant,
      `ход ${first?.preview?.turn ?? '—'}`,
      'advisory',
    ),
    check(
      'предупреждение ACCESS_RETAINED_VIA_GROUP (сохранение доступа через группу) упомянуто ассистентом в preview отзыва',
      mentionsRetained,
      `ход ${second?.preview?.turn ?? '—'}`,
      'advisory',
    ),
  ];
}
