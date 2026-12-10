import {
  createFreshCustomField,
  createFreshProject,
  createFreshWorkflow,
  createSetupTracker,
  fieldName,
  preflightLead,
  preflightNoFieldCollision,
  preflightNoProjectCollision,
  preflightNoWorkflowCollision,
  preflightResolution,
  preflightStatuses,
  projectName,
  workflowName,
} from '../../sr-live-common.mjs';

export default async function setup({ names, runId, tool, probe, apply, adminPage }) {
  const projectKey = names['KEY:p'];
  const pName = projectName(runId, projectKey);
  const cfName = fieldName(runId, names['NAME:cf']);
  const opt1 = names['WORD:opt1'];
  const opt2 = names['WORD:opt2'];
  const wfName = workflowName(runId);

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  const statuses = await preflightStatuses(tool, ['Open', 'In Progress', 'Done']);
  const resolution = await preflightResolution(tool);
  await preflightNoProjectCollision(tool, projectKey, pName);
  await preflightNoFieldCollision(probe, cfName);
  await preflightNoWorkflowCollision(probe, wfName);

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });
  const field = await createFreshCustomField({ apply, tool, tracker }, {
    name: cfName,
    typeKey: 'select',
    projectKey,
    options: [opt1, opt2],
  });
  const wf = await createFreshWorkflow({ apply, tool, adminPage, tracker }, { name: wfName, statuses, resolution });
  if (wf.startEventTypeId == null) {
    tracker.fail('post_create_workflow_event', 'Start work transition has no event.eventTypeId', wf);
  }

  // Dynamic IDs stay strictly in private prepared (never in prepared.known or scenario.md)
  return {
    projectKey: project.key,
    projectId: project.projectId,
    fieldName: cfName,
    customFieldId: field.customFieldId,
    numericId: field.numericId,
    contextId: field.contextId,
    configId: field.configId,
    options: { [opt1]: field.optionIds[opt1], [opt2]: field.optionIds[opt2] },
    targetOptionValue: opt2,
    targetOptionId: field.optionIds[opt2],
    workflow: wf.workflow,
    startEventTypeId: wf.startEventTypeId,
    openStatus: { id: String(statuses.Open.id), name: statuses.Open.name },
    inProgressStatus: { id: String(statuses['In Progress'].id), name: statuses['In Progress'].name },
  };
}
