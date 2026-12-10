import { createGh7Workflow, listScreens } from '../../gh7-live-common.mjs';

export default async function setup(context) {
  const wf = await createGh7Workflow(context);
  const initial = wf.state.graph.find((t) => t.kind === 'INITIAL');
  if (!initial) throw new Error('Setup: у свежего workflow нет начального перехода Create');
  return {
    workflow: wf.workflow,
    state: wf.state,
    finishActionId: wf.actionIds.Finish,
    createActionId: initial.actionId,
    // The screens that existed before the run: the verifier counts only screens that appear after it (parallel tasks are ignored).
    screensBefore: await listScreens(context.rest),
  };
}
