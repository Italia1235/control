import { projectManagement } from '../../project-templates.mjs';
import { createFreshUser } from '../../setup-helpers.mjs';

/**
 * Creates two fresh projects (projectA and projectB via apply), one fresh group gh57-<run>-qa,
 * and one fresh user gh57-<run>-user placed into that group via Jira REST API.
 * Picks an existing project role (preferring Developers) and snapshots its initial actors in both projects.
 */
export const requiredTools = ['create_project', 'get_project_roles', 'set_project_role_actors'];

const normalizeActors = (roleDetails) => (roleDetails?.actors ?? [])
  .map((actor) => `${actor.type}:${actor.name}`)
  .sort();

export default async function setup({ names, runId, apply, rest, log }) {
  const projectA = names['KEY:projectA'];
  const projectB = names['KEY:projectB'];
  const runLower = runId.toLowerCase();
  const groupName = `gh57-${runLower}-qa`;

  await apply('create_project', projectManagement({
    name: `G57-${runId} Primary`,
    key: projectA,
    lead: 'admin',
  }));
  await apply('create_project', projectManagement({
    name: `G57-${runId} Other`,
    key: projectB,
    lead: 'admin',
  }));
  log(`созданы проекты ${projectA} и ${projectB}`);

  const user = await createFreshUser(rest, {
    prefix: 'gh57',
    runId,
    label: 'user',
    displayName: `GH57 ${runId} User`,
  });
  await rest('POST', '/rest/api/2/group', { name: groupName });
  await rest('POST', `/rest/api/2/group/user?groupname=${encodeURIComponent(groupName)}`, { name: user.username });
  log(`созданы группа ${groupName} и пользователь ${user.username}, пользователь добавлен в группу`);

  const roleMap = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectA)}/role`);
  const roles = Object.entries(roleMap ?? {})
    .map(([name, url]) => {
      const match = /\/role\/(\d+)$/u.exec(String(url));
      return match ? { id: String(match[1]), name } : null;
    })
    .filter(Boolean)
    .sort((a, b) => Number(a.id) - Number(b.id));

  const role = roles.find((r) => /^developers$/iu.test(r.name)) ?? roles[0];
  if (!role) {
    throw new Error(`В проекте ${projectA} не найдено ни одной проектной роли`);
  }

  const detailsA = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectA)}/role/${role.id}`);
  const detailsB = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectB)}/role/${role.id}`);
  const projectAInitialActors = normalizeActors(detailsA);
  const projectBInitialActors = normalizeActors(detailsB);

  const userToken = `atlassian-user-role-actor:${user.username}`;
  const groupToken = `atlassian-group-role-actor:${groupName}`;
  if (projectAInitialActors.includes(userToken) || projectAInitialActors.includes(groupToken)) {
    throw new Error(`Свежий пользователь или группа уже присутствуют в роли ${role.name} проекта ${projectA}`);
  }
  log(`выбрана роль «${role.name}» (${role.id}); исходные участники A=${projectAInitialActors.length}, B=${projectBInitialActors.length}`);

  return {
    projectA,
    projectB,
    role,
    groupName,
    username: user.username,
    projectAInitialActors,
    projectBInitialActors,
    known: {
      projectA,
      roleName: role.name,
      groupName,
      username: user.username,
    },
  };
}
