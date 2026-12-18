import {
  activateInFreshProject,
  createFreshIssue,
  createFreshWorkflow,
  observeCommentPermission,
  pickStatuses,
} from '../../step-properties-common.mjs';
import { createFreshUser, defaultResolution } from '../../setup-helpers.mjs';

/**
 * Creates one fresh active workflow GH59-<RUN>-P, one fresh project, one fresh issue in the initial status,
 * and two fresh users gh59-<run>-a and gh59-<run>-b placed into two distinct existing project roles R1 and R2
 * of ONLY the fresh project. Fails loudly (exit 2) if both users do not have ADD_COMMENTS before the dialogue.
 */
export const requiredTools = ['get_resolutions', 'configure_workflow', 'get_workflow'];

export default async function setup(context) {
  const { names, runId, tool, rest, log } = context;
  const statuses = await pickStatuses(tool);
  const resolution = await defaultResolution(tool);

  const wf = await createFreshWorkflow(context, { name: `GH59-${runId}-P`, statuses, resolution });
  const proj = await activateInFreshProject(context, {
    workflow: wf.workflow,
    projectKey: names['KEY:proj'],
    projectName: `GH59-${runId} Perm`,
  });
  const issue = await createFreshIssue(rest, { projectKey: proj.projectKey, summary: `GH59-${runId} comment permission probe` });

  const userA = await createFreshUser(rest, { prefix: 'gh59', runId, label: 'a', displayName: `GH59 ${runId} User A` });
  const userB = await createFreshUser(rest, { prefix: 'gh59', runId, label: 'b', displayName: `GH59 ${runId} User B` });
  log(`созданы пользователи ${userA.username}, ${userB.username}`);

  // Determine default groups Jira assigned to the fresh users so we avoid picking a project role whose default group actor already contains both users.
  const userInfoA = await rest('GET', `/rest/api/2/user?username=${encodeURIComponent(userA.username)}&expand=groups`);
  const defaultGroups = new Set((userInfoA?.groups?.items ?? []).map((g) => g.name));

  const roleMap = await rest('GET', `/rest/api/2/project/${encodeURIComponent(proj.projectKey)}/role`);
  const allRoles = Object.entries(roleMap ?? {})
    .map(([name, url]) => {
      const match = /\/role\/(\d+)$/u.exec(String(url));
      return match ? { id: String(match[1]), name } : null;
    })
    .filter(Boolean)
    .sort((a, b) => Number(a.id) - Number(b.id));

  const cleanRoles = [];
  for (const role of allRoles) {
    const details = await rest('GET', `/rest/api/2/project/${encodeURIComponent(proj.projectKey)}/role/${role.id}`);
    const hasOverlapGroup = (details?.actors ?? []).some(
      (actor) => actor.type === 'atlassian-group-role-actor' && defaultGroups.has(actor.name),
    );
    if (!hasOverlapGroup) cleanRoles.push(role);
  }
  if (cleanRoles.length < 2) {
    throw new Error(`Нужны 2 существующие проектные роли без перекрытия с дефолтными группами пользователей (${[...defaultGroups].join(', ')}), найдено: ${JSON.stringify(cleanRoles)}`);
  }
  const [role1, role2] = cleanRoles;

  await rest('POST', `/rest/api/2/project/${encodeURIComponent(proj.projectKey)}/role/${role1.id}`, { user: [userA.username] });
  await rest('POST', `/rest/api/2/project/${encodeURIComponent(proj.projectKey)}/role/${role2.id}`, { user: [userB.username] });
  log(`проект ${proj.projectKey}: ${userA.username} -> роль «${role1.name}» (${role1.id}), ${userB.username} -> роль «${role2.name}» (${role2.id})`);

  const canCommentA = await observeCommentPermission(rest, { username: userA.username, issueKey: issue.key });
  const canCommentB = await observeCommentPermission(rest, { username: userB.username, issueKey: issue.key });
  if (!canCommentA || !canCommentB) {
    throw new Error(`До диалога оба пользователя должны иметь ADD_COMMENTS на ${issue.key}: A=${canCommentA}, B=${canCommentB}`);
  }
  log(`до диалога оба пользователя имеют ADD_COMMENTS на ${issue.key}`);

  return {
    workflow: wf.workflow,
    stepId: wf.stepId,
    statusId: wf.statusId,
    statusName: wf.statusName,
    project: proj.projectKey,
    projectName: proj.projectName,
    issueKey: issue.key,
    role1,
    role2,
    userA,
    userB,
    propertiesSnapshot: wf.propertiesSnapshot,
    known: {
      workflow: wf.workflow,
      project: proj.projectKey,
      statusName: wf.statusName,
      role1Name: role1.name,
      role2Name: role2.name,
    },
  };
}
