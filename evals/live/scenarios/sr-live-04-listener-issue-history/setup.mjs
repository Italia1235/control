import {
  createFreshCustomField,
  createFreshProject,
  createSetupTracker,
  fieldName,
  preflightEvents,
  preflightLead,
  preflightNoFieldCollision,
  preflightNoProjectCollision,
  projectName,
} from '../../sr-live-common.mjs';

export default async function setup({ names, runId, tool, probe, apply }) {
  const projectKey = names['KEY:p'];
  const pName = projectName(runId, projectKey);
  const cfName = fieldName(runId, names['NAME:flag']);

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  const events = await preflightEvents(tool, ['Issue Assigned', 'Issue Updated']);
  await preflightNoProjectCollision(tool, projectKey, pName);
  await preflightNoFieldCollision(probe, cfName);

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });
  const field = await createFreshCustomField({ apply, tool, tracker }, {
    name: cfName,
    typeKey: 'textfield',
    projectKey,
  });

  return {
    projectKey: project.key,
    projectId: project.projectId,
    fieldName: cfName,
    customFieldId: field.customFieldId,
    numericId: field.numericId,
    contextId: field.contextId,
    configId: field.configId,
    events: {
      issueAssignedId: Number(events['Issue Assigned'].id),
      issueUpdatedId: Number(events['Issue Updated'].id),
    },
  };
}
