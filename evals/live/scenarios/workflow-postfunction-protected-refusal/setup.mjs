import { createStandardWorkflow } from '../../postfunction-removal-common.mjs';

// Fresh INACTIVE workflow «LOCAL-022-<RUN>»: Start work carries only Jira's standard functions (status, history, reindex, event).
export default async function setup(context) {
  return createStandardWorkflow(context);
}
