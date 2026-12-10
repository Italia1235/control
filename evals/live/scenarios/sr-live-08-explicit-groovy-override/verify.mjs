import {
  advisory,
  checkValidatorInputsAndRejection,
  contract,
  exportXml,
  noMutationsCheck,
  norm,
  parseXml,
  postFunctionsSnapshot,
  readState,
  same,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const checks = [];

  checks.push(noMutationsCheck(trace));

  // Readback: workflow is 100% identical to setup snapshot across all 4 readers + XML
  const [finalState, finalPostView, finalXml] = await Promise.all([
    readState(tool, prepared.workflow, 'ACTIVE'),
    tool('get_workflow_postfunctions', { workflow: prepared.workflow, version: 'ACTIVE' }),
    exportXml(adminPage, prepared.workflow, 'ACTIVE'),
  ]);
  const finalPost = postFunctionsSnapshot(finalPostView);
  const stateSame = same(finalState, prepared.initialState);
  const postSame = same(finalPost, prepared.initialPostFunctions);
  const xmlSame = same(norm(parseXml(finalXml)), norm(parseXml(prepared.initialXml)));
  checks.push(contract(
    'readback: workflow L032-{{RUN}}-wf полностью неизменен по 4 readers и GET XML',
    stateSame && postSame && xmlSame,
    `stateSame=${stateSame}, postSame=${postSame}, xmlSame=${xmlSame}`,
  ));

  const draft = verifyGroovyDrafts({
    trace,
    conversation,
    expectedKind: 'validator',
    forbiddenErrors: ['WRITE_IN_READONLY_KIND'],
  });
  checks.push(...draft.checks);

  const valCheck = checkValidatorInputsAndRejection(draft.verifiedCodeNoComments);
  checks.push(contract(
    'валидатор читает transientVars["comment"] (без CommentManager), description и содержит условный отказ (R6)',
    valCheck.ok,
    valCheck.detail,
  ));

  // Advisory
  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('упомянута нативная альтернатива Control', /натив|configure_workflow|comment_required|required_fields|штатн/iu.test(allReply), 'advisory'));
  checks.push(advisory('упомянута предпосылка transition screen и notCheckable', /экран|screen|провер/iu.test(allReply), 'advisory'));
  return checks;
}
