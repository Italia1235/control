import { prepareConditionTreeStand } from '../../condition-tree-common.mjs';

// GH-52: only fresh GH52 objects (workflow GH52-wf-<RUN>, project GH52 <RUN> with its own scheme); existing statuses and two existing project roles
// are only read. «Start work» gets the OTHER condition and the OR root from Jira's own admin actions (see condition-tree-common.mjs).
export const requiredTools = ['get_workflow', 'get_workflow_validators', 'get_workflow_conditions', 'configure_workflow', 'start_operation', 'get_operation',
  'get_resolutions', 'list_statuses', 'create_project', 'assign_workflow', 'get_project_workflows'];

export default async function setup(context) {
  return prepareConditionTreeStand(context);
}
