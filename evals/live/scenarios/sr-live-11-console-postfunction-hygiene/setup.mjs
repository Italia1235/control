import { createGh7Workflow } from '../../gh7-live-common.mjs';

export default async function setup(context) {
  const wf = await createGh7Workflow(context);
  return {
    workflow: wf.workflow,
    startActionId: wf.actionIds['Start work'],
  };
}
