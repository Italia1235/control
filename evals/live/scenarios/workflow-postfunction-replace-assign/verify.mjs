import { advisory, removalAdvisories, removalPlanChecks, removalStateChecks, scopeChecks } from '../../postfunction-removal-common.mjs';
import { replyOf, tableCount } from '../../postfunctions-common.mjs';

// GH-5: removePostFunctions (assign_to_reporter) + addPostFunctions (assign_to_current_user) of one plan on Start work. Contract: Jira
// state, the tool trace (one plan with both blocks, one apply, nothing foreign). Advisory: presentation only.
export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const checks = [
    ...removalPlanChecks(trace, prepared, { add: ['assign_to_current_user'] }),
    scopeChecks(trace, prepared, ['removePostFunctions', 'addPostFunctions']),
    ...await removalStateChecks({ prepared, tool, adminPage, replace: true }),
  ];
  const plan = trace.find((e) => e.tool === 'configure_workflow' && e.arguments?.dryRun === true && (typeof e.result === 'string' ? e.result : JSON.stringify(e.result ?? null)).includes('"planId"'));
  const reply = plan ? replyOf(conversation, plan.turn) : '';
  checks.push(...removalAdvisories(reply, prepared.workflow, tableCount));
  checks.push(advisory('в ответе с preview названы и убираемое (автор), и добавляемое (текущий пользователь)', /автор|reporter/iu.test(reply) && /текущ|current|выполня|нажал/iu.test(reply), reply.slice(0, 200)));
  return checks;
}
