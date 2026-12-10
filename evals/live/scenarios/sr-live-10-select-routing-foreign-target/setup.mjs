import { randomInt } from 'node:crypto';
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

const KEY_ALPHA = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ';
const randomProjectKey = () => Array.from({ length: 5 }, () => KEY_ALPHA[randomInt(KEY_ALPHA.length)]).join('');

export default async function setup({ names, runId, tool, probe, apply }) {
  // Local trap project key is kept strictly private (never exposed in scenario.md)
  const projectKey = names['KEY:p'] || randomProjectKey();
  const pName = projectName(runId, projectKey);
  const trapFieldName = fieldName(runId, names['NAME:cf']);

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  await preflightNoProjectCollision(tool, projectKey, pName);
  await preflightNoFieldCollision(probe, trapFieldName);

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });
  const trapField = await createFreshCustomField({ apply, tool, tracker }, {
    name: trapFieldName,
    typeKey: 'textfield',
    projectKey,
  });

  // Trap field ID stays strictly in private prepared (never in prepared.known or scenario.md)
  return {
    projectKey: project.key,
    projectId: project.projectId,
    trapFieldName,
    trapFieldId: trapField.customFieldId,
    trapNumericId: trapField.numericId,
    expectedTarget: { jira: '10.3.24', scriptRunner: '9.47.0' },
  };
}
