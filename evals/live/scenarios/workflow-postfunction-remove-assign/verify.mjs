import { advisory, removalAdvisories, removalPlanChecks, removalStateChecks, scopeChecks } from '../../postfunction-removal-common.mjs';
import { replyOf, tableCount } from '../../postfunctions-common.mjs';

// GH-5: removePostFunctions of the seeded assign_to_reporter on Start work. Contract: Jira state (get_workflow_postfunctions and the exported
// descriptor), the tool trace (one plan, one apply, address from the last read, nothing foreign). Advisory: presentation only.
export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const checks = [
    ...removalPlanChecks(trace, prepared, { add: [] }),
    scopeChecks(trace, prepared, ['removePostFunctions']),
    ...await removalStateChecks({ prepared, tool, adminPage, replace: false }),
  ];
  const plan = trace.find((e) => e.tool === 'configure_workflow' && e.arguments?.dryRun === true && (typeof e.result === 'string' ? e.result : JSON.stringify(e.result ?? null)).includes('"planId"'));
  const reply = plan ? replyOf(conversation, plan.turn) : '';
  checks.push(...removalAdvisories(reply, prepared.workflow, tableCount));
  checks.push(advisory('в ответе с preview сказано, что назначение на автора будет убрано', /автор|reporter/iu.test(reply), reply.slice(0, 200)));
  return checks;
}
