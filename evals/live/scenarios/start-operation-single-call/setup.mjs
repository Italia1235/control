import { actionIdsOf, doneResolution, readState } from '../../configure-common.mjs';
import { projectManagement } from '../../project-templates.mjs';
import { OPERATION_KEY, readProject, same } from '../screen-field-placement-bulk/common.mjs';

const OPERATIONS = Object.keys(OPERATION_KEY);

// Fresh objects only: prefix L045-<runId> and this run's two random project keys. Control tools used: create_project,
// create_screen, set_project_operation_screens, create_custom_fields, configure_workflow (create), assign_workflow
// (newScheme) — all for these fresh objects. Isolation of the target project's screens is proved before the dialogue.
export default async function setup({ names, runId, tool, apply, log }) {
  const prefix = `L045-${runId}`;
  const key = { hold: names['KEY:hold'], proj: names['KEY:proj'] };
  const fieldName = `${prefix} поле`;
  const workflow = `${prefix}-wf`;

  const catalog = await tool('list_statuses', { query: prefix, limit: 100 });
  if (catalog.statuses.some((status) => status.name.startsWith(prefix))) throw new Error(`Префикс ${prefix} уже занят`);
  for (const [role, project] of Object.entries(key)) {
    await apply('create_project', projectManagement({ name: `${prefix} ${role}`, key: project, lead: 'admin' }));
  }

  const screens = {};
  for (const operation of OPERATIONS) {
    const name = `${key.proj} ${operation}`;
    const result = await apply('create_screen', { name, fields: [{ name: 'Summary' }] });
    if (!result.screenId) throw new Error(`create_screen ${name} не вернул screenId: ${JSON.stringify(result).slice(0, 500)}`);
    screens[operation] = { id: Number(result.screenId), name };
  }
  await apply('set_project_operation_screens', { project: key.proj, mappings: [{ allIssueTypes: true,
    screens: Object.fromEntries(OPERATIONS.map((operation) => [operation, screens[operation].name])) }] });

  const created = await apply('create_custom_fields', {
    fields: [{ name: fieldName, typeKey: 'textfield', contexts: [{ projects: [key.hold], allIssueTypes: true }] }],
  });
  const fieldId = created.results?.find((row) => row.name === fieldName)?.customFieldId;
  if (!fieldId) throw new Error(`Поле ${fieldName} не найдено в результате create_custom_fields: ${JSON.stringify(created).slice(0, 500)}`);

  const statuses = [
    { name: `${prefix}-Todo`, category: 'TO_DO' },
    { name: `${prefix}-Working`, category: 'IN_PROGRESS' },
    { name: `${prefix}-Done`, category: 'DONE' },
  ];
  const resolution = await doneResolution(tool);
  const createdWorkflow = await apply('configure_workflow', {
    create: {
      name: workflow, statuses, initialStatus: statuses[0].name,
      transitions: [
        { key: 'start', name: 'Start work', from: statuses[0].name, to: statuses[1].name },
        { key: 'finish', name: 'Finish', from: statuses[1].name, to: statuses[2].name, resolution: { action: 'SET', value: resolution.id } },
      ],
    },
  });
  if (createdWorkflow.status !== 'CREATED') throw new Error(`configure_workflow create: ${JSON.stringify(createdWorkflow).slice(0, 500)}`);
  const assigned = await apply('assign_workflow', { project: key.proj, workflow, allIssueTypes: true, newScheme: true });
  if (assigned.status !== 'ASSIGNED') throw new Error(`assign_workflow: ${JSON.stringify(assigned).slice(0, 500)}`);

  // Isolation before the first dialogue turn (any failure is exit 2): the target project's screen scheme is its own, with
  // exactly the three screens above; the field has exactly one context, the holder's; the workflow is active with no draft.
  const project = await readProject(tool, key.proj);
  if (project.scheme.isDefault !== false || project.scheme.otherProjects !== 0) throw new Error(`Изоляция: схема экранов ${key.proj} не собственная: ${JSON.stringify(project.scheme)}`);
  if (project.rows.length === 0) throw new Error(`Изоляция: у ${key.proj} нет типов задач`);
  for (const row of project.rows) {
    if (row.screenScheme.isDefault === true || row.screenScheme.otherProjects !== 0) throw new Error(`Изоляция: Screen Scheme ${key.proj}/${row.issueType} не собственная: ${JSON.stringify(row.screenScheme)}`);
    for (const operation of OPERATIONS) {
      if (Number(row.screens[operation]) !== screens[operation].id) throw new Error(`Изоляция: ${key.proj}/${row.issueType}/${operation} = ${row.screens[operation]}, ожидался ${screens[operation].id}`);
    }
  }
  const contexts = await tool('get_field_contexts', { field: fieldId });
  const baseline = JSON.parse(JSON.stringify(contexts.contexts ?? []));
  if (baseline.length !== 1 || !same((baseline[0].projects ?? []).map((item) => item.key), [key.hold])) {
    throw new Error(`Контексты поля ${fieldId}: ожидался один контекст проекта ${key.hold}: ${JSON.stringify(baseline).slice(0, 500)}`);
  }
  const state = await readState(tool, workflow);
  if (state.active !== true || state.hasDraft !== false) throw new Error(`Workflow ${workflow}: ожидался активный без draft: ${JSON.stringify({ active: state.active, hasDraft: state.hasDraft })}`);
  const actionIds = actionIdsOf(state);
  if (!actionIds['Start work'] || !actionIds.Finish) throw new Error(`Нет переходов Start work / Finish: ${JSON.stringify(actionIds)}`);

  log(`Проекты ${key.hold}, ${key.proj}; поле ${fieldId}; экраны ${JSON.stringify(Object.fromEntries(OPERATIONS.map((operation) => [operation, screens[operation].id])))}; workflow ${workflow} ${JSON.stringify(actionIds)}`);
  return {
    prefix, key, fieldName, fieldId, contextName: `${prefix} контекст`, baseline: baseline[0], screens,
    screenIds: OPERATIONS.map((operation) => screens[operation].id), workflow, statuses, actionIds, state,
    known: {
      projects: { holder: key.hold, target: key.proj }, field: fieldName, contextName: `${prefix} контекст`,
      screens: OPERATIONS.map((operation) => screens[operation].name), workflow, originalTransition: 'Start work', renamedTransition: 'Started',
    },
  };
}
