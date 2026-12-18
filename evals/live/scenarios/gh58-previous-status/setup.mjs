import { CFG_C, GET_C, createEmptyGroup, snapshotOf } from '../../conditions-common.mjs';
import { projectManagement } from '../../project-templates.mjs';
import { pickStatuses } from '../../validators-common.mjs';
import { defaultResolution } from '../../setup-helpers.mjs';

// GH-58 live fixture, only fresh objects with the task prefix: group gh58-<run>-reviewers (the stand's REST user is added to
// it, so the group condition does not hide Reopen from the availability checks), workflow GH58-wf-<RUN> on the existing
// statuses Open / In Progress / Done with a group condition on Reopen, project «GH58 <RUN>» using that workflow, and three
// issues with the histories the checks need: Open → In Progress → Done, Open → In Progress → Open and none at all.
// Workflow, condition, project and assignment go through Control's own tools (preview → start_operation); the group,
// the issues and their transitions through Jira REST.
export const STATUS_NAMES = { open: 'Open', progress: 'In Progress', done: 'Done' };
export const TRANSITIONS = {
  start: 'Start work', back: 'Back to open', finish: 'Finish', reopen: 'Reopen', skip: 'Skip to done',
};

export const statusOf = async (rest, key) => String((await rest('GET', `/rest/api/2/issue/${key}?fields=status`)).fields.status.id);
export const move = (rest, key, actionId) => rest('POST', `/rest/api/2/issue/${key}/transitions`, { transition: { id: String(actionId) } });

export const requiredTools = ['get_resolutions', 'configure_workflow', 'get_workflow'];

export default async function setup({ names, runId, tool, apply, rest, log }) {
  const picked = await pickStatuses(tool);
  const statuses = { open: picked.start, progress: picked.working, done: picked.done };
  for (const [role, name] of Object.entries(STATUS_NAMES)) {
    if (statuses[role].name !== name) throw new Error(`Сценарию нужен существующий статус «${name}», выбран «${statuses[role].name}»`);
  }
  const fixed = await defaultResolution(tool);

  const project = names['KEY:proj'];
  const workflow = `GH58-wf-${runId}`;
  const group = await createEmptyGroup(rest, `gh58-${runId.toLowerCase()}-reviewers`);
  const me = await rest('GET', '/rest/api/2/myself');
  await rest('POST', `/rest/api/2/group/user?groupname=${encodeURIComponent(group)}`, { name: me.name });
  const members = await rest('GET', `/rest/api/2/group/member?groupname=${encodeURIComponent(group)}`);
  if (members.total !== 1 || members.values[0]?.name !== me.name) throw new Error(`В группе «${group}» должен быть только ${me.name}: ${JSON.stringify(members.values)}`);

  const { open, progress, done } = statuses;
  await apply(CFG_C, {
    create: {
      name: workflow, initialStatus: open.name,
      statuses: [open, progress, done].map(({ name, category }) => ({ name, category })),
      transitions: [
        { key: 'start', name: TRANSITIONS.start, from: open.name, to: progress.name },
        { key: 'back', name: TRANSITIONS.back, from: progress.name, to: open.name },
        { key: 'finish', name: TRANSITIONS.finish, from: progress.name, to: done.name, resolution: { action: 'SET', value: fixed.id } },
        { key: 'reopen', name: TRANSITIONS.reopen, from: done.name, to: progress.name, resolution: { action: 'CLEAR' } },
        { key: 'skip', name: TRANSITIONS.skip, from: open.name, to: done.name, resolution: { action: 'SET', value: fixed.id } },
      ],
    },
  });
  let view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const actionIds = Object.fromEntries(view.transitions.map((t) => [t.name, t.actionId]));
  const missing = Object.values(TRANSITIONS).filter((name) => actionIds[name] === undefined);
  if (missing.length) throw new Error(`Нет переходов ${missing.join(', ')}: ${JSON.stringify(actionIds)}`);
  await apply(CFG_C, {
    existing: { workflow, version: 'ACTIVE', expectedRevision: view.revision },
    transitionRules: [{ actionId: actionIds[TRANSITIONS.reopen], addConditions: { operator: 'AND', rules: [{ template: 'group', parameters: { group } }] } }],
  });

  await apply('create_project', projectManagement({ name: `GH58 ${runId}`, key: project, lead: me.name }));
  await apply('assign_workflow', { project, workflow, allIssueTypes: true, newScheme: true });
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (!state.active || state.hasDraft || state.consumers.projectCount !== 1) {
    throw new Error(`workflow должен быть активным только в ${project}, без draft: ${JSON.stringify({ active: state.active, hasDraft: state.hasDraft, consumers: state.consumers })}`);
  }
  view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const snapshot = snapshotOf(view);
  const reopenRoot = snapshot.find((t) => t.actionId === actionIds[TRANSITIONS.reopen])?.root;
  const others = snapshot.filter((t) => t.actionId !== actionIds[TRANSITIONS.reopen] && t.root !== null);
  if (JSON.stringify(reopenRoot) !== JSON.stringify({ kind: 'COMPOUND', operator: 'AND', children: [{ kind: 'GROUP', group }] }) || others.length) {
    throw new Error(`Условия после подготовки не те: ${JSON.stringify(snapshot)}`);
  }

  const type = (await rest('GET', `/rest/api/2/project/${project}`)).issueTypes.find((t) => !t.subtask);
  if (!type) throw new Error(`У проекта ${project} нет обычного типа задач`);
  const create = async (label) => (await rest('POST', '/rest/api/2/issue', {
    fields: { project: { key: project }, summary: `GH58-${runId} ${label}`, issuetype: { id: type.id } },
  })).key;
  const history = {
    abc: [TRANSITIONS.start, TRANSITIONS.finish],
    aba: [TRANSITIONS.start, TRANSITIONS.back],
    fresh: [],
  };
  const expected = { abc: done.id, aba: open.id, fresh: open.id };
  const issues = {};
  for (const [label, path] of Object.entries(history)) {
    const key = await create(label);
    if (await statusOf(rest, key) !== String(open.id)) throw new Error(`Задача ${key} создана не в ${open.name}`);
    for (const name of path) await move(rest, key, actionIds[name]);
    const status = await statusOf(rest, key);
    if (status !== String(expected[label])) throw new Error(`Задача ${key} (${label}) в статусе ${status}, ожидался ${expected[label]}`);
    issues[label] = key;
  }
  log(`группа ${group} (+${me.name}), workflow «${workflow}», проект ${project}, задачи ${JSON.stringify(issues)}, actionId ${JSON.stringify(actionIds)}`);
  return {
    workflow, project, group, user: me.name, actionIds, issues, revision: view.revision, snapshot,
    statuses: Object.fromEntries(Object.entries(statuses).map(([role, s]) => [role, { id: String(s.id), name: s.name }])),
    known: {
      workflow, project, group, statuses: Object.values(STATUS_NAMES), transitions: Object.values(TRANSITIONS),
      issues: 'три тестовые задачи проекта: одна прошла Open → In Progress → Done, одна Open → In Progress → Open, одна новая',
    },
  };
}
