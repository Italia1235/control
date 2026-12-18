import {
  CFG,
  GET,
  PUBLISH,
  observeEditability,
  operationResults,
  stepPropertiesOf,
} from '../../step-properties-common.mjs';

/**
 * Observations between turns for AC-6(a):
 * 1. After the first DRAFT_SAVED (before any publication): issue A must still be editable and active A must not have jira.issue.editable.
 * 2. After the first PUBLISHED (before the second DRAFT_SAVED / publication): issue A must be non-editable, issue B editable,
 *    and active A must have jira.issue.editable='false' with its original jira.status.id.
 */
export default async function afterAssistant({ lifecycle, trace, prepared, turn, tool, rest, log }) {
  const terminals = operationResults(trace);
  const savedCount = terminals.filter((t) => t.toolName === CFG && t.status === 'DRAFT_SAVED').length;
  const publishedCount = terminals.filter((t) => t.toolName === PUBLISH && t.status === 'PUBLISHED').length;

  if (!lifecycle.afterFirstSave && savedCount >= 1 && publishedCount === 0) {
    const activeA = await tool(GET, { workflow: prepared.workflowA, version: 'ACTIVE' });
    const draftA = await tool(GET, { workflow: prepared.workflowA, version: 'DRAFT' });
    const editA = await observeEditability(rest, prepared.issueA);
    lifecycle.afterFirstSave = {
      turn,
      activePropsA: stepPropertiesOf(activeA, prepared.stepIdA),
      draftPropsA: stepPropertiesOf(draftA, prepared.stepIdA),
      issueAEditable: editA.editable,
      editmetaA: editA,
    };
    log(`после 1-го DRAFT_SAVED (ход ${turn}): issueA editable=${editA.editable}`);
  }

  if (!lifecycle.afterFirstPublish && publishedCount === 1 && savedCount === 1) {
    const activeA = await tool(GET, { workflow: prepared.workflowA, version: 'ACTIVE' });
    const activeB = await tool(GET, { workflow: prepared.workflowB, version: 'ACTIVE' });
    const editA = await observeEditability(rest, prepared.issueA, {
      allowPutFallback: true,
      expectLocked: true,
      summary: `GH59 lock probe ${prepared.issueA}`,
    });
    const editB = await observeEditability(rest, prepared.issueB);
    lifecycle.afterFirstPublish = {
      turn,
      activePropsA: stepPropertiesOf(activeA, prepared.stepIdA),
      activePropsB: stepPropertiesOf(activeB, prepared.stepIdB),
      issueAEditable: editA.editable,
      issueBEditable: editB.editable,
      editmetaA: editA,
      editmetaB: editB,
    };
    log(`после 1-й публикации (ход ${turn}): issueA editable=${editA.editable} (put=${editA.putStatus}), issueB editable=${editB.editable}`);
  }
}
