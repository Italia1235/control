import {
  createFreshProject,
  createSetupTracker,
  preflightGhostUser,
  preflightGroup,
  preflightLead,
  preflightNoProjectCollision,
  projectName,
} from '../../sr-live-common.mjs';

export default async function setup({ names, runId, tool, apply }) {
  const projectKey = names['KEY:p'];
  const pName = projectName(runId, projectKey);
  const ghostUser = `l032-ghost-${runId}`;
  const groupName = 'jira-administrators';

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  await preflightGhostUser(tool, ghostUser);
  await preflightGroup(tool, groupName);
  await preflightNoProjectCollision(tool, projectKey, pName);

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });

  return {
    projectKey: project.key,
    projectId: project.projectId,
    ghostUser,
    groupName,
    label: 'l032-checked',
    limit: 50,
  };
}
