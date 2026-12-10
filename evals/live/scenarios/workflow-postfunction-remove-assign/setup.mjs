import { createAssignedWorkflow } from '../../postfunction-removal-common.mjs';

// Fresh INACTIVE workflow «LOCAL-022-<RUN>» (Open → In Progress → Done; Start work, Finish, Reopen) created with Control's own
// configure_workflow; assign_to_reporter is then added to Start work with the same tool (one preview, one apply). Fails loudly when the
// stand does not show exactly one removable ASSIGN_TO_REPORTER in front of the history function.
export default async function setup(context) {
  return createAssignedWorkflow(context);
}
