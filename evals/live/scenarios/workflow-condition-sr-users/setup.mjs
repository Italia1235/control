import { createConditionsWorkflow, requirePopulatedGroups } from '../../conditions-common.mjs';

// Fresh inactive workflow «LIVE125-sr-<RUN>» (Control 1.2.5-rc1) whose Finish already carries a group condition (seeded
// with Control's own configure tool); ScriptRunner must be ready. The user «admin», the group and the system fields
// assignee/reporter are only read.
export const SEED_GROUP = 'jira-administrators';
export const USERNAME = 'admin';
export const FIELD_IDS = ['assignee', 'reporter'];

export default async function setup(context) {
  const { runId, rest, tool, log } = context;
  await requirePopulatedGroups(rest, [SEED_GROUP]);
  const user = await rest('GET', `/rest/api/2/user?username=${encodeURIComponent(USERNAME)}`);
  if (!user?.active || typeof user.key !== 'string' || !user.key) throw new Error(`Пользователь «${USERNAME}» должен существовать и быть активным`);
  // The assistant finds the key with the plugin's own user search: the key must be discoverable by the login.
  const leads = await tool('list_project_leads', { query: USERNAME });
  if (!(Array.isArray(leads) && leads.some((l) => l.username === USERNAME && l.userKey === user.key))) {
    throw new Error(`list_project_leads не находит «${USERNAME}» с ключом ${user.key}: ${JSON.stringify(leads).slice(0, 300)}`);
  }
  const workflow = `LIVE125-sr-${runId}`;
  const delivery = await createConditionsWorkflow(context, {
    workflow, needScriptRunner: true,
    seeds: [{ transition: 'Finish', template: 'group', parameters: { group: SEED_GROUP } }],
  });
  const finish = delivery.snapshot.find((t) => t.actionId === delivery.actionIds.Finish);
  const start = delivery.snapshot.find((t) => t.actionId === delivery.actionIds['Start work']);
  if (finish?.root?.operator !== 'AND' || finish.root.children?.map((c) => c.kind).join(',') !== 'GROUP' || start?.root !== null) {
    throw new Error(`Исходные conditions не такие, как задумано: Finish=${JSON.stringify(finish?.root)}, Start work=${JSON.stringify(start?.root)}`);
  }
  log(`пользователь «${USERNAME}»: ключ ${user.key}`);
  return { ...delivery, seedGroup: SEED_GROUP, username: USERNAME, userKey: user.key, fieldIds: FIELD_IDS,
    known: { workflow, transitions: Object.keys(delivery.actionIds), user: USERNAME } };
}
