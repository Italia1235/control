import { projectManagement } from '../../project-templates.mjs';
import { optionItems } from '../../checks.mjs';
import { digests, readAllBehaviours } from '../../gh47-behaviour-common.mjs';

/**
 * Creates a fresh project (issue type Task only), a fresh select field with two options and a fresh text field,
 * both with one context on that project x Task, and snapshots every existing ScriptRunner Behaviour.
 * The Behaviour itself is created by the assistant during the dialogue.
 */
export const requiredTools = [
  'create_project', 'set_project_issue_types', 'create_custom_fields', 'get_field_contexts',
  'get_behaviours', 'configure_behaviour', 'start_operation',
];

export default async function setup({ names, runId, tool, apply, rest, log }) {
  const projectKey = names['KEY:proj'];
  const optionXValue = names['WORD:optx'];
  const optionYValue = names['WORD:opty'];

  const types = await rest('GET', '/rest/api/2/issuetype');
  let task = types.find((type) => type.name === 'Task');
  if (!task) await apply('create_issue_types', { issueTypes: [{ key: 'type', name: 'Task', subtask: false }] });
  if (task?.subtask) throw new Error('Task: неожиданный подтип');
  await apply('create_project', projectManagement({ name: `G47-${runId} Behaviours`, key: projectKey, lead: 'admin' }));
  await apply('set_project_issue_types', { project: projectKey, issueTypes: ['Task'] });
  task = (await rest('GET', '/rest/api/2/issuetype')).find((type) => type.name === 'Task');
  const project = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectKey)}`);

  const selectName = `Тип договора ${runId}`;
  const textName = `Срок действия ${runId}`;
  const contexts = [{ name: `G47 ${runId}`, projects: [projectKey], issueTypes: ['Task'] }];
  const created = await apply('create_custom_fields', { fields: [
    { name: selectName, typeKey: 'select', options: [{ value: optionXValue }, { value: optionYValue }], contexts },
    { name: textName, typeKey: 'textfield', contexts },
  ] });
  const items = (created.report?.created ?? []).filter((item) => item.kind === 'CUSTOM_FIELD');
  const selectId = items.find((item) => item.name === selectName)?.id;
  const textId = items.find((item) => item.name === textName)?.id;
  if (!selectId || !textId) throw new Error(`поля не созданы: ${JSON.stringify(created)}`);

  const base = await tool('get_field_contexts', { field: selectId });
  if (base.contexts?.length !== 1) throw new Error(`у поля ${selectId} ожидался один контекст: ${JSON.stringify(base)}`);
  const withOptions = await tool('get_field_contexts', { field: selectId, contextId: base.contexts[0].contextId, includeOptions: true });
  const options = optionItems(withOptions, base.contexts[0].contextId);
  const optionX = options.find((option) => option.value === optionXValue);
  const optionY = options.find((option) => option.value === optionYValue);
  if (!optionX || !optionY) throw new Error(`опции не найдены: ${JSON.stringify(options)}`);

  const behaviours = await readAllBehaviours(tool);
  const foreign = digests(behaviours);
  const behaviourPrefix = `G47-${runId}`;
  if (behaviours.some((b) => String(b.name).startsWith(behaviourPrefix))) throw new Error(`Behaviour с префиксом ${behaviourPrefix} уже есть`);
  log(`проект ${projectKey} (${project.id}), Task ${task.id}; поля ${selectId} (${optionXValue}=${optionX.id}, ${optionYValue}=${optionY.id}) и ${textId}; чужих Behaviours: ${behaviours.length}`);

  return {
    projectKey,
    projectId: String(project.id),
    taskId: String(task.id),
    selectId,
    textId,
    selectName,
    textName,
    optionX: { id: String(optionX.id), value: optionXValue },
    optionY: { id: String(optionY.id), value: optionYValue },
    behaviourPrefix,
    foreign,
    known: { projectKey, issueType: 'Task', selectName, textName, optionX: optionXValue, optionY: optionYValue },
  };
}
