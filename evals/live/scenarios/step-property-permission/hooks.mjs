import {
  CFG,
  GET,
  PUBLISH,
  observeCommentPermission,
  operationResults,
  stepPropertiesOf,
} from '../../step-properties-common.mjs';

/**
 * Observation between turns for AC-6(b):
 * After the first publish_workflow_draft reaches PUBLISHED (before the second configure_workflow / publish):
 * checks ADD_COMMENTS on the fresh issue for userA (role R1) and userB (role R2), and reads ACTIVE step properties.
 */
export default async function afterAssistant({ lifecycle, trace, prepared, turn, tool, rest, log }) {
  if (lifecycle.afterFirstPublish) return;
  const terminals = operationResults(trace);
  const savedCount = terminals.filter((t) => t.toolName === CFG && t.status === 'DRAFT_SAVED').length;
  const publishedCount = terminals.filter((t) => t.toolName === PUBLISH && t.status === 'PUBLISHED').length;
  if (publishedCount !== 1 || savedCount !== 1) return;

  const active = await tool(GET, { workflow: prepared.workflow, version: 'ACTIVE' });
  const userACanComment = await observeCommentPermission(rest, { username: prepared.userA.username, issueKey: prepared.issueKey });
  const userBCanComment = await observeCommentPermission(rest, { username: prepared.userB.username, issueKey: prepared.issueKey });
  lifecycle.afterFirstPublish = {
    turn,
    activeProps: stepPropertiesOf(active, prepared.stepId),
    userACanComment,
    userBCanComment,
  };
  log(`после 1-й публикации (ход ${turn}): ADD_COMMENTS userA=${userACanComment}, userB=${userBCanComment}`);
}
