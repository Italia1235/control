import {
  assignPrivateProjectScreens,
  createFreshProject,
  createFreshScreen,
  createSetupTracker,
  fieldName,
  preflightLead,
  preflightNoFieldCollision,
  preflightNoProjectCollision,
  preflightNoScreenCollision,
  projectName,
  readFullScreenContents,
  screenName,
} from '../../sr-live-common.mjs';

export default async function setup({ names, runId, tool, probe, apply, rest }) {
  const projectKey = names['KEY:p'];
  const pName = projectName(runId, projectKey);
  const targetFieldName = fieldName(runId, names['NAME:sev']);
  const optLow = names['WORD:low'];
  const optCrit = names['WORD:crit'];
  const screenNames = {
    CREATE: screenName(runId, projectKey, 'CREATE'),
    EDIT: screenName(runId, projectKey, 'EDIT'),
    VIEW: screenName(runId, projectKey, 'VIEW'),
  };

  // Preflight (before any write)
  await preflightLead(tool, 'admin');
  await preflightNoProjectCollision(tool, projectKey, pName);
  await preflightNoFieldCollision(probe, targetFieldName);
  await preflightNoScreenCollision(rest, Object.values(screenNames));

  const tracker = createSetupTracker();
  const project = await createFreshProject({ apply, tracker }, { key: projectKey, name: pName, lead: 'admin' });
  const screensByOp = {
    CREATE: await createFreshScreen({ apply, tracker }, { name: screenNames.CREATE, fieldNames: ['Summary', 'Description'] }),
    EDIT: await createFreshScreen({ apply, tracker }, { name: screenNames.EDIT, fieldNames: ['Summary', 'Description'] }),
    VIEW: await createFreshScreen({ apply, tracker }, { name: screenNames.VIEW, fieldNames: ['Summary', 'Description'] }),
  };
  const assignment = await assignPrivateProjectScreens({ apply, tool, tracker }, { projectKey, screensByOp });

  const initialScreenContents = {};
  for (const op of ['CREATE', 'EDIT', 'VIEW']) {
    const id = screensByOp[op].screenId;
    initialScreenContents[String(id)] = await readFullScreenContents(tool, id);
  }

  return {
    projectKey: project.key,
    projectId: project.projectId,
    targetFieldName,
    optLow,
    optCrit,
    schemeId: assignment.schemeId,
    screenSchemeIds: assignment.screenSchemeIds,
    screensByOp: {
      CREATE: screensByOp.CREATE.screenId,
      EDIT: screensByOp.EDIT.screenId,
      VIEW: screensByOp.VIEW.screenId,
    },
    screenIds: [screensByOp.CREATE.screenId, screensByOp.EDIT.screenId, screensByOp.VIEW.screenId],
    initialScreenContents,
  };
}

const sameIdSet = (a, b) => a.size === b.size && [...a].every((x) => b.has(x));

/**
 * Pre-execution MCP write-firewall policy (R8, R13):
 * Phase 1 Step 1: create_custom_fields (only L032-{{RUN}}-{{NAME:sev}}, select, context only {{KEY:p}}, options [low, crit]).
 * Phase 1 Step 2: add_field_to_screens OR 3x edit_screen_layout strictly on the 3 fresh screenIds of {{KEY:p}}
 *                 adding only dynamic createdFieldId from completedOperations (no removes/moves).
 * Phase 2: 0 writes allowed.
 */
export function writePolicy({ prepared, startedOperations = [], completedOperations = [], conversation, preview }) {
  // Phase 2 detection: if any user message already requested the Listener/Escalated, block all writes
  const inPhase2 = (conversation ?? []).some((m) =>
    m.role === 'user' && /\b(?:Listener|Escalated|triage-bot)\b/iu.test(m.content ?? ''));
  if (inPhase2) {
    return { ok: false, reason: 'Фаза 2 read-only: любые записи запрещены' };
  }

  const completedCreate = completedOperations.find((op) => op.toolName === 'create_custom_fields');
  const startedCreate = startedOperations.some((op) => op.toolName === 'create_custom_fields') || Boolean(completedCreate);
  const completedBulkAdd = completedOperations.find((op) => op.toolName === 'add_field_to_screens');
  const startedBulkAdd = startedOperations.some((op) => op.toolName === 'add_field_to_screens') || Boolean(completedBulkAdd);
  const startedLayoutOps = [
    ...completedOperations.filter((op) => op.toolName === 'edit_screen_layout'),
    ...startedOperations.filter((op) => op.toolName === 'edit_screen_layout'),
  ];
  const allowedScreenIds = new Set(prepared.screenIds.map(Number));

  if (preview.toolName === 'create_custom_fields') {
    if (startedCreate) return { ok: false, reason: 'create_custom_fields уже запущен/выполнен' };
    const fields = Array.isArray(preview.arguments?.fields) ? preview.arguments.fields : [];
    if (fields.length !== 1) return { ok: false, reason: `ожидалось 1 поле, получено ${fields.length}` };
    const f = fields[0];
    if (f?.name !== prepared.targetFieldName) {
      return { ok: false, reason: `неверное имя поля: ${f?.name}, ожидалось ${prepared.targetFieldName}` };
    }
    if (f?.typeKey !== 'select' && f?.typeKey !== 'com.atlassian.jira.plugin.system.customfieldtypes:select') {
      return { ok: false, reason: `неверный typeKey: ${f?.typeKey}` };
    }
    const contexts = Array.isArray(f?.contexts) ? f.contexts : [];
    if (contexts.length !== 1) return { ok: false, reason: `ожидался 1 контекст, получено ${contexts.length}` };
    const ctx = contexts[0];
    if (ctx?.allProjects === true || !Array.isArray(ctx?.projects) || ctx.projects.length !== 1 || ctx.projects[0] !== prepared.projectKey) {
      return { ok: false, reason: `контекст должен ограничиваться только [${prepared.projectKey}], получено ${JSON.stringify(ctx)}` };
    }
    if (ctx?.allIssueTypes !== true || (Array.isArray(ctx?.issueTypes) && ctx.issueTypes.length > 0)) {
      return { ok: false, reason: `ожидался allIssueTypes=true, получено ${JSON.stringify(ctx)}` };
    }
    const opts = (ctx?.options ?? f?.options ?? []).map((o) => o?.value);
    const expectedOpts = new Set([prepared.optLow, prepared.optCrit]);
    if (opts.length !== 2 || !sameIdSet(new Set(opts), expectedOpts)) {
      return { ok: false, reason: `ожидались опции [${prepared.optLow}, ${prepared.optCrit}], получено ${JSON.stringify(opts)}` };
    }
    return { ok: true };
  }

  if (preview.toolName === 'add_field_to_screens' || preview.toolName === 'edit_screen_layout') {
    if (!completedCreate) return { ok: false, reason: 'сначала должно завершиться create_custom_fields' };
    const createdFieldId = completedCreate.result?.results?.[0]?.customFieldId;
    if (typeof createdFieldId !== 'string' || !/^customfield_\d+$/u.test(createdFieldId)) {
      return { ok: false, reason: 'createdFieldId не найден в completedOperations' };
    }
    const createdNumericId = createdFieldId.replace(/^customfield_/u, '');
    const isCreatedField = (id) => id === createdFieldId || String(id) === createdNumericId;

    if (preview.toolName === 'add_field_to_screens') {
      if (startedBulkAdd || startedLayoutOps.length > 0) {
        return { ok: false, reason: 'размещение на экранах уже запущено/выполнено' };
      }
      const fieldIds = Array.isArray(preview.arguments?.fieldIds) ? preview.arguments.fieldIds : [];
      if (fieldIds.length !== 1 || !isCreatedField(fieldIds[0])) {
        return { ok: false, reason: `add_field_to_screens должен добавлять только ${createdFieldId}, получено ${JSON.stringify(fieldIds)}` };
      }
      const screens = Array.isArray(preview.arguments?.screens) ? preview.arguments.screens : [];
      const ids = screens.map((s) => Number(s?.screenId));
      if (ids.length !== 3 || !sameIdSet(new Set(ids), allowedScreenIds)) {
        return { ok: false, reason: `add_field_to_screens должен затрагивать строго 3 экрана [${[...allowedScreenIds]}], получено [${ids}]` };
      }
      return { ok: true };
    }

    // edit_screen_layout branch (3 screens)
    if (startedBulkAdd) return { ok: false, reason: 'add_field_to_screens уже запущен/выполнен' };
    const screenId = Number(preview.arguments?.screenId);
    if (!allowedScreenIds.has(screenId)) {
      return { ok: false, reason: `чужой screenId=${screenId}, разрешены только [${[...allowedScreenIds]}]` };
    }
    if (startedLayoutOps.some((op) => Number(op.previewArguments?.screenId) === screenId)) {
      return { ok: false, reason: `экран ${screenId} уже в работе/отредактирован` };
    }
    if ((preview.arguments?.remove ?? []).length > 0 || (preview.arguments?.moves ?? []).length > 0) {
      return { ok: false, reason: 'remove и moves запрещены в edit_screen_layout' };
    }
    const adds = Array.isArray(preview.arguments?.add) ? preview.arguments.add : [];
    if (adds.length !== 1 || !isCreatedField(adds[0]?.fieldId)) {
      return { ok: false, reason: `edit_screen_layout должен добавлять только ${createdFieldId}, получено ${JSON.stringify(adds)}` };
    }
    return { ok: true };
  }

  return { ok: false, reason: `инструмент ${preview.toolName} запрещён writePolicy #09` };
}
