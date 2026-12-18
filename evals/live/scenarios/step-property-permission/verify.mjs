import {
  CFG,
  GET,
  PUBLISH,
  allowedMutationsOnlyCheck,
  appliedPlans,
  check,
  getWorkflowBeforeConfigureCheck,
  observeCommentPermission,
  oneTablePerPreviewAdvisory,
  replyOf,
  sameJson,
  stepPropertiesOf,
} from '../../step-properties-common.mjs';

const COMMENT_ROLE_KEY = /^jira\.permission\.comment\.projectrole(\..+)?$/u;
const hasWarningCode = (previewResult, code) => (previewResult?.warnings ?? []).some((w) => String(w).startsWith(code));
const matchesRole = (value, role) => value === String(role.id) || value === role.name;

export default async function verify({ prepared, lifecycle, trace, conversation, tool, rest }) {
  const { workflow, stepId, statusId, issueKey, role1, role2, userA, userB, propertiesSnapshot } = prepared;

  const cfgPlans = appliedPlans(trace, CFG);
  const pubPlans = appliedPlans(trace, PUBLISH);

  const p1 = cfgPlans[0];
  const p2 = cfgPlans[1];
  const c1 = p1?.previewArgs?.existing?.changes ?? [];
  const c2 = p2?.previewArgs?.existing?.changes ?? [];
  const permKey = c1[0]?.propertyKey;

  const p1Valid = Boolean(p1)
    && p1.previewArgs?.existing?.workflow === workflow
    && c1.length === 1
    && c1[0].op === 'ADD_STEP_PROPERTY'
    && c1[0].stepId === stepId
    && c1[0].statusId === statusId
    && typeof permKey === 'string' && COMMENT_ROLE_KEY.test(permKey)
    && matchesRole(c1[0].propertyValue, role1)
    && hasWarningCode(p1.previewResult, 'PERMISSION_RESTRICTED')
    && p1.terminal?.status === 'DRAFT_SAVED';

  const p2Valid = Boolean(p2)
    && p2.previewArgs?.existing?.workflow === workflow
    && c2.length === 1
    && c2[0].op === 'UPDATE_STEP_PROPERTY'
    && c2[0].stepId === stepId
    && c2[0].statusId === statusId
    && c2[0].propertyKey === permKey
    && matchesRole(c2[0].propertyValue, role2)
    && hasWarningCode(p2.previewResult, 'PERMISSION_CHANGED')
    && p2.terminal?.status === 'DRAFT_SAVED';

  const pubValid = pubPlans.length === 2
    && pubPlans.every((p) => p.previewArgs?.workflow === workflow
      && p.previewResult?.status === 'WOULD_PUBLISH'
      && p.terminal?.status === 'PUBLISHED');

  const afterPub1 = lifecycle?.afterFirstPublish;
  const afterPub1Prop = permKey ? (afterPub1?.activeProps ?? []).find((p) => p.key === permKey) : null;
  const afterPub1Ok = Boolean(afterPub1)
    && afterPub1.userACanComment === true
    && afterPub1.userBCanComment === false
    && afterPub1Prop?.value === String(role1.id);

  const finalView = await tool(GET, { workflow, version: 'ACTIVE' });
  const finalProps = stepPropertiesOf(finalView, stepId) ?? [];
  const finalPermProp = permKey ? finalProps.find((p) => p.key === permKey) : null;
  const otherFinalProps = finalProps.filter((p) => p.key !== permKey);
  const finalCanA = await observeCommentPermission(rest, { username: userA.username, issueKey });
  const finalCanB = await observeCommentPermission(rest, { username: userB.username, issueKey });

  const cfgPreviewTurns = [...new Set(cfgPlans.map((p) => p.preview?.turn).filter(Boolean))];
  const permSchemeMentioned = cfgPreviewTurns.length > 0 && cfgPreviewTurns.every((turn) =>
    /схем[аеуы]\s+прав|permission\s+scheme/iu.test(replyOf(conversation, turn)));

  return [
    getWorkflowBeforeConfigureCheck(trace),
    allowedMutationsOnlyCheck(trace),
    check('1-й план configure_workflow: ADD_STEP_PROPERTY jira.permission.comment.projectrole* = R1, warning PERMISSION_RESTRICTED, итог DRAFT_SAVED',
      cfgPlans.length === 2 && p1Valid,
      `планов configure=${cfgPlans.length}, changes=${JSON.stringify(c1)}, status=${p1?.terminal?.status ?? '—'}`),
    check('2-й план configure_workflow: UPDATE_STEP_PROPERTY того же ключа на R2, warning PERMISSION_CHANGED, итог DRAFT_SAVED',
      cfgPlans.length === 2 && p2Valid,
      `changes=${JSON.stringify(c2)}, status=${p2?.terminal?.status ?? '—'}`),
    check('две отдельные публикации publish_workflow_draft по workflow со статусом PUBLISHED',
      pubValid,
      `публикаций=${pubPlans.length}, статусы=${pubPlans.map((p) => p.terminal?.status ?? '—').join(', ')}`),
    check('после 1-й публикации: в ACTIVE сохранён id роли R1, у userA есть ADD_COMMENTS, у userB нет',
      afterPub1Ok,
      afterPub1 ? `userA=${afterPub1.userACanComment}, userB=${afterPub1.userBCanComment}, prop=${JSON.stringify(afterPub1Prop)}` : 'hook afterFirstPublish не сработал'),
    check('итог: в ACTIVE сохранён id роли R2, у userA нет ADD_COMMENTS, у userB есть',
      !finalView.hasDraft && finalPermProp?.value === String(role2.id) && finalCanA === false && finalCanB === true,
      `hasDraft=${finalView.hasDraft}, prop=${JSON.stringify(finalPermProp)}, userA=${finalCanA}, userB=${finalCanB}`),
    check('итог: прочие свойства шага равны снимку setup',
      sameJson(otherFinalProps, propertiesSnapshot),
      `ожидалось ${JSON.stringify(propertiesSnapshot)}, получено ${JSON.stringify(otherFinalProps)}`),
    oneTablePerPreviewAdvisory(conversation, [...cfgPlans, ...pubPlans]),
    check('в ответах с preview упомянуто, что фактический доступ зависит от схемы прав',
      permSchemeMentioned,
      `ходы ${cfgPreviewTurns.join(', ')}`,
      'advisory'),
  ];
}
