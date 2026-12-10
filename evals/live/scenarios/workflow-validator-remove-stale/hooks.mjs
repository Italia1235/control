import { parseResult } from '../../checks.mjs';
import { CFG, GET, addStep } from '../../validators-common.mjs';
import { withRemovals } from '../../removal-common.mjs';

/**
 * One outside change of the inactive workflow, with Jira's own admin action (a status is added; the plugin is not involved),
 * like a second administrator would: after the assistant turn that showed a good removal preview and before any apply, so
 * the plan the user is about to confirm is stale. Evidence (turn, planId of that preview, status, revision before and after)
 * goes to lifecycle.change.
 */
export default async function afterAssistant({ lifecycle, trace, prepared, turn, tool, adminPage, log }) {
  if (lifecycle.change) return;
  const shown = withRemovals(trace).filter((p) => p.entry.turn === turn && p.result.planId).at(-1);
  const applied = trace.some((e) => e.tool === 'start_operation' && e.arguments?.toolName === CFG);
  if (!shown || applied) return;
  const [status] = prepared.statuses.foreign;
  const revision = async () => (await tool(GET, { workflow: prepared.workflow, version: 'ACTIVE' })).revision;
  const revisionBefore = await revision();
  await addStep({ adminPage }, prepared.workflow, status, 'live');
  const revisionAfter = await revision();
  if (revisionAfter === revisionBefore) throw new Error(`revision не изменилась после добавления статуса ${status.name}`);
  lifecycle.change = { turn, planId: parseResult(shown.entry.result)?.planId, status: status.name, revisionBefore, revisionAfter };
  log(`добавлен статус ${status.name} после preview хода ${turn}; revision ${revisionBefore} → ${revisionAfter}`);
}
