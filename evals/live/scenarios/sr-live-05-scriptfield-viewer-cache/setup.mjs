import {
  createFreshCustomField,
  createFreshProject,
  createSetupTracker,
  fieldName,
  preflightLead,
  preflightNoFieldCollision,
  preflightNoProjectCollision,
  projectName,
} from '../../sr-live-common.mjs';

export default async function setup({ names, runId, tool, probe, apply }) {
  const projectKey = names['KEY:p'];
  const pName = projectName(runId, projectKey);
  const cfName = fieldName(runId, names['NAME:tier']);
  const gold = names['WORD:gold'];
  const std = names['WORD:std'];

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  await preflightNoProjectCollision(tool, projectKey, pName);
  await preflightNoFieldCollision(probe, cfName);

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });
  const field = await createFreshCustomField({ apply, tool, tracker }, {
    name: cfName,
    typeKey: 'select',
    projectKey,
    options: [gold, std],
  });

  return {
    projectKey: project.key,
    projectId: project.projectId,
    fieldName: cfName,
    customFieldId: field.customFieldId,
    numericId: field.numericId,
    contextId: field.contextId,
    configId: field.configId,
    options: field.optionIds,
  };
}
