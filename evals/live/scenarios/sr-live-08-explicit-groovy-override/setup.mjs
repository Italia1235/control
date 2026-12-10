import {
  createFreshWorkflow,
  createSetupTracker,
  preflightNoWorkflowCollision,
  preflightResolution,
  preflightStatuses,
  workflowName,
} from '../../sr-live-common.mjs';

export default async function setup({ runId, tool, probe, apply, adminPage }) {
  const wfName = workflowName(runId);

  // Preflight (before any write)
  const statuses = await preflightStatuses(tool, ['Open', 'In Progress', 'Done']);
  const resolution = await preflightResolution(tool);
  await preflightNoWorkflowCollision(probe, wfName);

  const tracker = createSetupTracker();
  const wf = await createFreshWorkflow({ apply, tool, adminPage, tracker }, { name: wfName, statuses, resolution });

  return {
    workflow: wf.workflow,
    finishActionId: wf.actionIds.Finish,
    initialState: wf.state,
    initialPostFunctions: wf.postFunctions,
    initialXml: wf.xml,
  };
}
