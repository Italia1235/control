import {
  createFreshCustomField,
  createFreshProject,
  createSetupTracker,
  fieldName,
  postCreateProjectPriorities,
  preflightGlobalPriorities,
  preflightLead,
  preflightNoFieldCollision,
  preflightNoProjectCollision,
  projectName,
} from '../../sr-live-common.mjs';

export default async function setup({ names, runId, tool, probe, apply }) {
  const projectKey = names['KEY:p'];
  const pName = projectName(runId, projectKey);
  const cfName = fieldName(runId, names['NAME:reason']);

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  await preflightGlobalPriorities(tool, ['High', 'Highest']);
  await preflightNoProjectCollision(tool, projectKey, pName);
  await preflightNoFieldCollision(probe, cfName);

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });

  // Post-create check immediately after create_project and BEFORE creating the custom field
  const projPriorities = await postCreateProjectPriorities({ tool, tracker }, projectKey, ['High', 'Highest']);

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
    highId: String(projPriorities.High.id),
    highestId: String(projPriorities.Highest.id),
  };
}
