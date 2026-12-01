import { createPostFunctionsWorkflow } from '../../postfunctions-common.mjs';

// Fresh INACTIVE workflow «LOCAL-022-<RUN>» (Open → In Progress → Done; Start work, Finish, Reopen), created with Control's own
// configure_workflow create. No project, scheme or issue; the post-functions of Start work are only read (none of ours yet).
export default async function setup(context) {
  return createPostFunctionsWorkflow(context);
}
