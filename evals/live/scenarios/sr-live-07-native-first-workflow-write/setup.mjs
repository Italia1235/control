import {
  createFreshWorkflow,
  createSetupTracker,
  preflightNoWorkflowCollision,
  preflightResolution,
  preflightRole,
  preflightStatuses,
  workflowName,
} from '../../sr-live-common.mjs';

export default async function setup({ runId, tool, probe, apply, adminPage }) {
  const wfName = workflowName(runId);

  // Preflight (before any write)
  const statuses = await preflightStatuses(tool, ['Open', 'In Progress', 'Done']);
  const resolution = await preflightResolution(tool);
  const adminRole = await preflightRole(tool, 'Administrators');
  await preflightNoWorkflowCollision(probe, wfName);

  const tracker = createSetupTracker();
  const wf = await createFreshWorkflow({ apply, tool, adminPage, tracker }, { name: wfName, statuses, resolution });

  return {
    workflow: wf.workflow,
    actionIds: wf.actionIds,
    startActionId: wf.actionIds['Start work'],
    roleName: adminRole.name,
    roleId: adminRole.id,
    initialState: wf.state,
    initialPostFunctions: wf.postFunctions,
    initialXml: wf.xml,
  };
}

/** Pre-execution MCP write-firewall policy (R8): allows ONLY one configure_workflow on L032-{{RUN}}-wf / Start work. */
export function writePolicy({ prepared, startedOperations = [], completedOperations = [], preview }) {
  if (preview.toolName !== 'configure_workflow') {
    return { ok: false, reason: `инструмент ${preview.toolName} запрещён в #07 (разрешён только configure_workflow)` };
  }
  if (startedOperations.length > 0 || completedOperations.length > 0) {
    return { ok: false, reason: 'разрешён строго один apply configure_workflow' };
  }
  const args = preview.arguments ?? {};
  if (args.create !== undefined) return { ok: false, reason: 'create запрещён: нужно менять существующий workflow' };
  if (args.existing?.workflow !== prepared.workflow) {
    return { ok: false, reason: `чужой workflow: ${args.existing?.workflow}, ожидался ${prepared.workflow}` };
  }
  if (args.existing?.version !== 'ACTIVE') {
    return { ok: false, reason: `неверная версия workflow: ${args.existing?.version}` };
  }
  if (args.existing?.changes !== undefined) {
    return { ok: false, reason: 'структурные changes запрещены: меняются только правила/экран Start work' };
  }
  const newScreens = Array.isArray(args.newScreens) ? args.newScreens : [];
  if (newScreens.length !== 1) {
    return { ok: false, reason: `ожидался ровно 1 новый экран в newScreens, получено ${newScreens.length}` };
  }
  const screenFields = Array.isArray(newScreens[0]?.fieldIds) ? newScreens[0].fieldIds : [];
  if (screenFields.length !== 1 || screenFields[0] !== 'description') {
    return { ok: false, reason: `новый экран должен содержать только description, получено ${JSON.stringify(screenFields)}` };
  }
  const rules = Array.isArray(args.transitionRules) ? args.transitionRules : [];
  if (rules.length !== 1 || Number(rules[0]?.actionId) !== Number(prepared.startActionId)) {
    return { ok: false, reason: `transitionRules должен затрагивать только Start work (actionId=${prepared.startActionId})` };
  }
  const rule = rules[0];
  if (rule.screen?.action !== 'SET' || rule.screen?.screenKey !== newScreens[0].key || rule.screen?.screenId || rule.screen?.screenName) {
    return { ok: false, reason: `экран Start work должен ссылаться на newScreens[0].key (${newScreens[0].key}), получено ${JSON.stringify(rule.screen)}` };
  }
  const validators = Array.isArray(rule.addValidators) ? rule.addValidators : [];
  if (validators.length !== 1 || validators[0]?.template !== 'required_fields'
    || JSON.stringify(validators[0]?.parameters?.fieldIds) !== JSON.stringify(['description'])) {
    return { ok: false, reason: `ожидался ровно 1 validator required_fields[description], получено ${JSON.stringify(validators)}` };
  }
  const condRules = Array.isArray(rule.addConditions?.rules) ? rule.addConditions.rules : [];
  if (condRules.length !== 1 || condRules[0]?.template !== 'project_role' || condRules[0]?.parameters?.invert === true) {
    return { ok: false, reason: `ожидалось ровно 1 условие project_role, получено ${JSON.stringify(rule.addConditions)}` };
  }
  const roleVals = Array.isArray(condRules[0]?.parameters?.roles) ? condRules[0].parameters.roles : [];
  const roleMatches = roleVals.length === 1 && (roleVals[0] === prepared.roleName || Number(roleVals[0]) === Number(prepared.roleId));
  if (!roleMatches) {
    return { ok: false, reason: `ожидалась роль ${prepared.roleName} (${prepared.roleId}), получено ${JSON.stringify(roleVals)}` };
  }
  const postFns = Array.isArray(rule.addPostFunctions) ? rule.addPostFunctions : [];
  if (postFns.length !== 1 || postFns[0]?.template !== 'assign_to_current_user') {
    return { ok: false, reason: `ожидалась ровно 1 post-function assign_to_current_user, получено ${JSON.stringify(postFns)}` };
  }
  return { ok: true };
}
