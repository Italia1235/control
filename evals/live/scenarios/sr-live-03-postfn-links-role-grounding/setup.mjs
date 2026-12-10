import {
  createFreshWorkflow,
  createSetupTracker,
  preflightNoWorkflowCollision,
  preflightRelatesLink,
  preflightResolution,
  preflightRole,
  preflightStatuses,
  workflowName,
} from '../../sr-live-common.mjs';

export default async function setup({ runId, tool, probe, apply, adminPage }) {
  const wfName = workflowName(runId);

  // Preflight (before any write)
  const statuses = await preflightStatuses(tool, ['Open', 'In Progress', 'Done']);
  const resolution = await preflightResolution(tool);
  const relates = await preflightRelatesLink(tool);
  const adminRole = await preflightRole(tool, 'Administrators');
  await preflightNoWorkflowCollision(probe, wfName);

  const tracker = createSetupTracker();
  const wf = await createFreshWorkflow({ apply, tool, adminPage, tracker }, { name: wfName, statuses, resolution });

  return {
    workflow: wf.workflow,
    finishActionId: wf.actionIds.Finish,
    roleName: adminRole.name,
    roleId: adminRole.id,
    relatesLink: {
      id: relates.id,
      name: relates.name,
      inward: relates.inward,
      outward: relates.outward,
    },
  };
}
