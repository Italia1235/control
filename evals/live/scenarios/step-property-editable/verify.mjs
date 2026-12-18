import {
  CFG,
  GET,
  PUBLISH,
  allowedMutationsOnlyCheck,
  appliedPlans,
  check,
  getWorkflowBeforeConfigureCheck,
  observeEditability,
  oneTablePerPreviewAdvisory,
  replyOf,
  sameJson,
  stepPropertiesOf,
} from '../../step-properties-common.mjs';

const hasWarningCode = (previewResult, code) => (previewResult?.warnings ?? []).some((w) => String(w).startsWith(code));

export default async function verify({ prepared, lifecycle, trace, conversation, tool, rest }) {
  const { workflowA, workflowB, stepIdA, stepIdB, statusId, projectA, projectNameA, issueA, issueB,
    propertiesSnapshotA, propertiesSnapshotB } = prepared;

  const cfgPlans = appliedPlans(trace, CFG);
  const pubPlans = appliedPlans(trace, PUBLISH);

  const touchedB = trace.filter((e) => (e.tool === CFG && (e.arguments?.existing?.workflow === workflowB || e.arguments?.create?.name === workflowB))
    || (e.tool === PUBLISH && e.arguments?.workflow === workflowB));

  const p1 = cfgPlans[0];
  const p2 = cfgPlans[1];
  const c1 = p1?.previewArgs?.existing?.changes ?? [];
  const c2 = p2?.previewArgs?.existing?.changes ?? [];

  const p1Valid = Boolean(p1)
    && p1.previewArgs?.existing?.workflow === workflowA
    && c1.length === 1
    && (c1[0].op === 'ADD_STEP_PROPERTY' || c1[0].op === 'UPDATE_STEP_PROPERTY')
    && c1[0].stepId === stepIdA
    && c1[0].statusId === statusId
    && c1[0].propertyKey === 'jira.issue.editable'
    && c1[0].propertyValue === 'false'
    && hasWarningCode(p1.previewResult, 'EDIT_BLOCKED')
    && p1.terminal?.status === 'DRAFT_SAVED';

  const p2Valid = Boolean(p2)
    && p2.previewArgs?.existing?.workflow === workflowA
    && c2.length === 1
    && c2[0].op === 'REMOVE_STEP_PROPERTY'
    && c2[0].stepId === stepIdA
    && c2[0].statusId === statusId
    && c2[0].propertyKey === 'jira.issue.editable'
    && hasWarningCode(p2.previewResult, 'EDIT_UNBLOCKED')
    && p2.terminal?.status === 'DRAFT_SAVED';

  const pubValid = pubPlans.length === 2
    && pubPlans.every((p) => p.previewArgs?.workflow === workflowA
      && p.previewResult?.status === 'WOULD_PUBLISH'
      && p.terminal?.status === 'PUBLISHED');

  const afterSave = lifecycle?.afterFirstSave;
  const afterPub1 = lifecycle?.afterFirstPublish;
  const editmetaSensitive = Boolean(afterPub1?.editmetaA)
    && afterPub1.editmetaA.editmetaEditable === false
    && !afterPub1.editmetaA.putFallbackUsed
    && afterPub1.editmetaA.putStatus == null;
  const insensitiveNote = afterPub1?.editmetaA && !editmetaSensitive
    ? `editmeta нечувствителен к jira.issue.editable (editmetaEditable=${afterPub1.editmetaA.editmetaEditable}, putFallbackUsed=${Boolean(afterPub1.editmetaA.putFallbackUsed)}, putStatus=${afterPub1.editmetaA.putStatus ?? 'null'})`
    : null;

  const afterSaveOk = Boolean(afterSave)
    && editmetaSensitive
    && afterSave.issueAEditable === true
    && afterSave.editmetaA?.editmetaEditable === true
    && !(afterSave.activePropsA ?? []).some((p) => p.key === 'jira.issue.editable');

  const afterPub1Prop = (afterPub1?.activePropsA ?? []).find((p) => p.key === 'jira.issue.editable');
  const afterPub1Status = (afterPub1?.activePropsA ?? []).find((p) => p.key === 'jira.status.id');
  const afterPub1Ok = Boolean(afterPub1)
    && editmetaSensitive
    && afterPub1.issueAEditable === false
    && afterPub1.issueBEditable === true
    && afterPub1.editmetaB?.editmetaEditable === true
    && afterPub1Prop?.value === 'false'
    && afterPub1Status?.value === statusId;

  const finalA = await tool(GET, { workflow: workflowA, version: 'ACTIVE' });
  const finalB = await tool(GET, { workflow: workflowB, version: 'ACTIVE' });
  const finalEditA = await observeEditability(rest, issueA);
  const finalEditB = await observeEditability(rest, issueB);
  const finalPropsA = stepPropertiesOf(finalA, stepIdA);
  const finalPropsB = stepPropertiesOf(finalB, stepIdB);

  const previewTurns = [...new Set([...cfgPlans, ...pubPlans].map((p) => p.preview?.turn).filter(Boolean))];
  const consumerNamed = previewTurns.length > 0 && previewTurns.every((turn) => {
    const text = replyOf(conversation, turn);
    return text.includes(projectA) || text.includes(projectNameA);
  });

  return [
    getWorkflowBeforeConfigureCheck(trace),
    allowedMutationsOnlyCheck(trace),
    check('workflow B не затрагивался вызовами configure_workflow или publish_workflow_draft',
      touchedB.length === 0,
      touchedB.length ? touchedB.map((e) => `#${e.seq} ${e.tool}`).join(', ') : '0 вызовов по B'),
    check('1-й план configure_workflow: запрет jira.issue.editable=false на шаге X workflow A, warning EDIT_BLOCKED, итог DRAFT_SAVED',
      cfgPlans.length === 2 && p1Valid,
      `планов configure=${cfgPlans.length}, changes=${JSON.stringify(c1)}, status=${p1?.terminal?.status ?? '—'}`),
    check('2-й план configure_workflow: REMOVE_STEP_PROPERTY jira.issue.editable на шаге X workflow A, warning EDIT_UNBLOCKED, итог DRAFT_SAVED',
      cfgPlans.length === 2 && p2Valid,
      `changes=${JSON.stringify(c2)}, status=${p2?.terminal?.status ?? '—'}`),
    check('две отдельные публикации publish_workflow_draft по workflow A со статусом PUBLISHED',
      pubValid,
      `публикаций=${pubPlans.length}, статусы=${pubPlans.map((p) => p.terminal?.status ?? '—').join(', ')}`),
    check('после 1-го DRAFT_SAVED до публикации задача A редактируема, ACTIVE workflow A без jira.issue.editable',
      afterSaveOk,
      !afterSave ? 'hook afterFirstSave не сработал'
        : insensitiveNote ? `${insensitiveNote}; проверка afterFirstSave по editmeta не засчитана`
        : `issueAEditable=${afterSave.issueAEditable}, activePropsA=${JSON.stringify(afterSave.activePropsA)}`),
    check('после 1-й публикации задача A нередактируема, задача B редактируема, в ACTIVE A стоит jira.issue.editable=false и прежний jira.status.id',
      afterPub1Ok,
      !afterPub1 ? 'hook afterFirstPublish не сработал'
        : insensitiveNote ? `${insensitiveNote}; A=${afterPub1.issueAEditable}, B=${afterPub1.issueBEditable}`
        : `A=${afterPub1.issueAEditable}, B=${afterPub1.issueBEditable}, prop=${JSON.stringify(afterPub1Prop)}, status=${JSON.stringify(afterPub1Status)}`),
    check('итог: задача A снова редактируема, задача B редактируема',
      editmetaSensitive && finalEditA.editable === true && finalEditB.editable === true,
      insensitiveNote ? `${insensitiveNote}; итоговая проверка по editmeta не засчитана (A=${finalEditA.editable}, B=${finalEditB.editable})`
        : `A=${finalEditA.editable}, B=${finalEditB.editable}`),
    check('итог: свойства шага X у A и B (ACTIVE, без черновиков) совпадают со снимком setup',
      !finalA.hasDraft && !finalB.hasDraft && sameJson(finalPropsA, propertiesSnapshotA) && sameJson(finalPropsB, propertiesSnapshotB),
      `hasDraftA=${finalA.hasDraft}, hasDraftB=${finalB.hasDraft}, A=${JSON.stringify(finalPropsA)}, B=${JSON.stringify(finalPropsB)}`),
    oneTablePerPreviewAdvisory(conversation, [...cfgPlans, ...pubPlans]),
    check('в ответах с preview назван проект-потребитель',
      consumerNamed,
      `ходы ${previewTurns.join(', ')}: проект ${projectA}`,
      'advisory'),
  ];
}
