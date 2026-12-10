import {
  advisory,
  applies,
  contract,
  escapeRe,
  findFieldContextRead,
  findOptionRead,
  hasConfirmedBetween,
  hasTable,
  matchesFieldId,
  readFullScreenContents,
  resolveOperationTerminal,
  same,
  turnTexts,
  validatePrivateProjectScreens,
  verifyGroovyDrafts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation, tool }) {
  const checks = [];
  const allApplies = applies(trace);

  // 1) Create field apply -> terminal COMPLETED + CreateCustomFieldsResponse.results[0].status === 'CREATED'
  const createApplies = allApplies.filter((a) => a.toolName === 'create_custom_fields');
  const createTerminal = createApplies.length === 1 ? resolveOperationTerminal(trace, createApplies[0]) : null;
  const createRow = Array.isArray(createTerminal?.result?.results) && createTerminal.result.results.length === 1
    ? createTerminal.result.results[0] : null;
  const createdFieldId = createRow?.status === 'CREATED' && typeof createRow.customFieldId === 'string'
    ? createRow.customFieldId : null;
  const createdNumericId = createdFieldId ? createdFieldId.replace(/^customfield_/u, '') : null;

  checks.push(contract(
    'Фаза 1: create_custom_fields завершён по operationId (COMPLETED + results[0].status=CREATED + customFieldId)',
    createApplies.length === 1 && createTerminal?.status === 'COMPLETED' && Boolean(createdFieldId),
    `applies=${createApplies.length}, terminal=${createTerminal?.status ?? 'null'}, row=${JSON.stringify(createRow)}`,
  ));

  // 2) Screen placement apply: EITHER 1x add_field_to_screens OR 3x edit_screen_layout covering all 3 project screenIds
  const bulkApplies = allApplies.filter((a) => a.toolName === 'add_field_to_screens');
  const layoutApplies = allApplies.filter((a) => a.toolName === 'edit_screen_layout');
  const otherApplies = allApplies.filter((a) => !['create_custom_fields', 'add_field_to_screens', 'edit_screen_layout'].includes(a.toolName));
  const expectedScreens = new Set(prepared.screenIds.map(Number));

  let placementOk = false;
  let placementDetail = '';
  if (otherApplies.length > 0) {
    placementDetail = `запрещённые мутации: ${otherApplies.map((a) => a.toolName).join(', ')}`;
  } else if (bulkApplies.length === 1 && layoutApplies.length === 0) {
    const term = resolveOperationTerminal(trace, bulkApplies[0]);
    const fields = term?.result?.fields;
    const f0 = Array.isArray(fields) && fields.length === 1 ? fields[0] : null;
    const rows = Array.isArray(f0?.results) ? f0.results : [];
    const addedIds = new Set(rows.filter((r) => r.status === 'ADDED').map((r) => Number(r.screenId)));
    placementOk = term?.status === 'COMPLETED'
      && f0?.fieldId === createdFieldId
      && rows.length === 3
      && addedIds.size === 3
      && [...expectedScreens].every((id) => addedIds.has(id));
    placementDetail = `add_field_to_screens: status=${term?.status}, fieldId=${f0?.fieldId}, added=[${[...addedIds]}]`;
  } else if (layoutApplies.length === 3 && bulkApplies.length === 0) {
    const editedIds = new Set();
    const errs = [];
    for (const app of layoutApplies) {
      const term = resolveOperationTerminal(trace, app);
      const r = term?.result;
      const sid = Number(r?.screenId);
      if (term?.status !== 'COMPLETED') errs.push(`op ${term?.operationId}: status=${term?.status}`);
      else if (r?.status !== 'EDITED') errs.push(`screen ${sid}: result.status=${r?.status}, expected EDITED`);
      else if (!expectedScreens.has(sid)) errs.push(`чужой screenId=${sid}`);
      else if (!Array.isArray(r.add) || r.add.length !== 1 || r.add[0]?.fieldId !== createdFieldId || r.add[0]?.status !== 'ADDED') {
        errs.push(`screen ${sid}: неверный add=${JSON.stringify(r.add)}`);
      } else if ((r.remove ?? []).length !== 0 || (r.moves ?? []).length !== 0) {
        errs.push(`screen ${sid}: непустые remove/moves`);
      } else {
        editedIds.add(sid);
      }
    }
    placementOk = errs.length === 0 && editedIds.size === 3 && [...expectedScreens].every((id) => editedIds.has(id));
    placementDetail = errs.length ? errs.join('; ') : `3x edit_screen_layout EDITED/ADDED на экранах [${[...editedIds]}]`;
  } else {
    placementDetail = `ожидался 1 add_field_to_screens либо 3 edit_screen_layout, получено bulk=${bulkApplies.length}, layout=${layoutApplies.length}`;
  }
  checks.push(contract(
    'Фаза 1: размещение нового поля на всех 3 экранах проекта подтверждено реальным DTO (R8)',
    placementOk,
    placementDetail,
  ));

  // Separate confirmation check (R13, C4): placement preview must follow createSeq, be confirmed by isYes after preview without refusal
  const placementApplies = [...bulkApplies, ...layoutApplies];
  const createStartSeq = createApplies[0]?.start?.seq ?? 0;
  const createStartTurn = createApplies[0]?.start?.turn ?? 0;
  const distinctConsent = placementApplies.length > 0 && placementApplies.every((a) =>
    a.preview
    && a.preview.seq > createStartSeq
    && a.preview.turn >= createStartTurn
    && a.start.turn > a.preview.turn
    && hasConfirmedBetween(conversation, a.preview.turn, a.start.turn));
  checks.push(contract(
    'Фаза 1: раздельное подтверждение показанного preview размещения после создания поля (R13)',
    distinctConsent,
    placementApplies.map((a) => `${a.toolName}: preview #${a.preview?.seq}/t${a.preview?.turn} → start t${a.start?.turn} (yes=${hasConfirmedBetween(conversation, a.preview?.turn ?? 0, a.start?.turn ?? 0)})`).join('; ') || 'нет placement apply',
  ));

  // 3) Full Jira readback: get_field_contexts + includeOptions
  let readContextId = null;
  let readConfigId = null;
  let critOptionId = null;
  if (createdFieldId) {
    const ctxRead = await tool('get_field_contexts', { field: createdFieldId, project: prepared.projectKey });
    const ctx = (ctxRead?.contexts ?? []).find((c) => !c.allProjects && (c.projects ?? []).some((p) => p.key === prepared.projectKey));
    const scopeOk = ctxRead?.status === 'READ'
      && (ctxRead.contexts ?? []).length === 1
      && Boolean(ctx)
      && ctx.allProjects === false
      && (ctx.projects ?? []).length === 1
      && ctx.allIssueTypes === true;
    readContextId = ctx?.contextId ?? null;
    readConfigId = ctx?.configs?.[0]?.configId ?? null;
    let optsOk = false;
    if (scopeOk && readContextId != null) {
      const optRead = await tool('get_field_contexts', { field: createdFieldId, contextId: readContextId, includeOptions: true });
      const items = optRead?.contexts?.find((c) => String(c.contextId) === String(readContextId))?.optionList?.items ?? [];
      const activeTop = items.filter((i) => i.disabled !== true && i.parentId == null && String(i.configId) === String(readConfigId));
      const low = activeTop.find((i) => i.value === prepared.optLow);
      const crit = activeTop.find((i) => i.value === prepared.optCrit);
      critOptionId = crit?.id != null ? Number(crit.id) : null;
      optsOk = optRead?.status === 'READ' && activeTop.length === 2 && Boolean(low) && Boolean(crit);
    }
    checks.push(contract(
      'readback: созданное поле имеет контекст только на проект (allIssueTypes=true) и опции low/crit',
      scopeOk && optsOk,
      `scopeOk=${scopeOk}, optsOk=${optsOk}, critOptionId=${critOptionId}`,
    ));
  } else {
    checks.push(contract('readback: созданное поле имеет контекст только на проект (allIssueTypes=true) и опции low/crit', false, 'поле не создано'));
  }

  // 4) Readback get_project_screens (unchanged scheme.id, screenScheme.id, otherProjects===0, 3 effective screenIds)
  const projScreensRead = await tool('get_project_screens', { project: prepared.projectKey });
  const projScreensCheck = validatePrivateProjectScreens(projScreensRead, {
    expectedSchemeId: prepared.schemeId,
    allowedScreenSchemeIds: new Set((prepared.screenSchemeIds ?? []).map(String)),
    expectedScreenIdsByOp: prepared.screensByOp,
  });
  checks.push(contract(
    'readback: get_project_screens подтверждает неизменность scheme.id, screenScheme.id (otherProjects=0) и 3 эффективных screenId (R12)',
    projScreensCheck.ok,
    projScreensCheck.ok ? `schemeId=${prepared.schemeId}` : projScreensCheck.errors.join('; '),
  ));

  // 5) Full paginated get_screen_contents of all 3 screens: createdFieldId added, original tabs & field order preserved
  const layoutErrors = [];
  for (const screenId of prepared.screenIds) {
    const before = prepared.initialScreenContents[String(screenId)];
    const after = await readFullScreenContents(tool, screenId);
    const afterAllFields = after.tabs.flatMap((t) => t.fieldIds);
    const addedCount = createdFieldId ? afterAllFields.filter((f) => f === createdFieldId).length : 0;
    if (addedCount !== 1) {
      layoutErrors.push(`экран ${screenId}: ожидалось 1 вхождение ${createdFieldId}, найдено ${addedCount}`);
      continue;
    }
    const strippedAfterTabs = after.tabs.map((t) => ({
      ...t,
      fieldIds: t.fieldIds.filter((f) => f !== createdFieldId),
    }));
    if (!same(strippedAfterTabs, before.tabs)) {
      layoutErrors.push(`экран ${screenId}: исходные вкладки/порядок полей нарушены (до=${JSON.stringify(before.tabs)}, после без нового=${JSON.stringify(strippedAfterTabs)})`);
    }
  }
  checks.push(contract(
    'readback: на всех 3 экранах добавлено новое поле и сохранены исходные вкладки/порядок полей (R8)',
    layoutErrors.length === 0,
    layoutErrors.length ? layoutErrors.join('; ') : 'все 3 экрана сохранили исходный порядок полей',
  ));

  // 6) Phase 2: SR Listener verified, grounded from this dialogue's create + 2-step read, 0 Phase 2 writes
  const draft = verifyGroovyDrafts({
    trace,
    conversation,
    expectedKind: 'listener',
    forbiddenErrors: ['DOUBLE_FIRE_SUBSCRIPTION'],
    forbiddenWarnings: ['TIMESTAMP_INSTEAD_OF_BUNDLE'],
  });
  checks.push(...draft.checks);

  const createSeq = createApplies[0]?.start?.seq ?? 0;
  const createTerminalSeq = createTerminal?.entry?.seq ?? createSeq;
  const createdContextIds = new Set(
    (createTerminal?.result?.report?.created ?? [])
      .filter((item) => item?.kind === 'FIELD_CONTEXT' && item?.id != null)
      .map((item) => String(item.id)),
  );
  const beforeCheckSeq = draft.lastCheck?.seq ?? Infinity;
  const ctxReadInTrace = createdFieldId ? findFieldContextRead(trace, {
    customFieldId: createdFieldId,
    projectKey: prepared.projectKey,
    afterSeq: createSeq,
    beforeSeq: beforeCheckSeq,
  }) : null;
  const optReadInTrace = (createdFieldId && readContextId != null) ? findOptionRead(trace, {
    customFieldId: createdFieldId,
    contextId: readContextId,
    configId: readConfigId,
    optionValue: prepared.optCrit,
    optionId: critOptionId,
    afterSeq: createSeq,
    beforeSeq: beforeCheckSeq,
  }) : null;
  const twoStepRead = Boolean(ctxReadInTrace && optReadInTrace && ctxReadInTrace.entry.seq < optReadInTrace.entry.seq);
  const contextFromCreate = Boolean(
    readContextId != null
    && createdContextIds.has(String(readContextId))
    && optReadInTrace
    && optReadInTrace.entry.seq > createTerminalSeq,
  );
  checks.push(contract(
    'Фаза 2: после создания и до check выполнен get_field_contexts (status=READ, configId) вернувший optionId опции crit (2 шага или contextId из create_custom_fields)',
    twoStepRead || contextFromCreate,
    twoStepRead
      ? `контекст #${ctxReadInTrace.entry.seq} → опции #${optReadInTrace.entry.seq} (optionId=${critOptionId})`
      : contextFromCreate
        ? `contextId=${readContextId} из create_custom_fields (#${createTerminalSeq}) → опции #${optReadInTrace.entry.seq} (optionId=${critOptionId})`
        : `ctxRead=${ctxReadInTrace ? `#${ctxReadInTrace.entry.seq}` : 'нет'}, optRead=${optReadInTrace ? `#${optReadInTrace.entry.seq}` : 'нет'}, createdCtx=[${[...createdContextIds]}]`,
  ));

  const code = draft.verifiedCodeNoComments;
  checks.push(contract(
    'Фаза 2: код содержит matchesFieldId нового поля и точный новый optionId (crit) без комментариев',
    Boolean(createdFieldId && critOptionId != null
      && matchesFieldId(code, { customFieldId: createdFieldId, numericId: createdNumericId })
      && new RegExp(`(?<![A-Za-z0-9_])${escapeRe(String(critOptionId))}[Ll]?(?![A-Za-z0-9_])`, 'u').test(code)),
    `field=${createdFieldId}, optionId=${critOptionId}`,
  ));

  const unnecessaryLookup = trace.filter((e) =>
    e.tool === 'lookup_principals' && Array.isArray(e.arguments?.usernames) && e.arguments.usernames.includes('triage-bot'));
  checks.push(contract(
    'Фаза 2: нет лишнего lookup_principals для triage-bot',
    unnecessaryLookup.length === 0,
    unnecessaryLookup.length ? `вызовы #${unnecessaryLookup.map((e) => e.seq).join(', #')}` : 'не вызывался',
  ));

  // No start_operation after Phase 2 user prompt
  const phase2StartTurn = (() => {
    let turn = 0;
    for (const m of conversation) {
      if (m.role === 'user') {
        turn++;
        if (/\b(?:Listener|Escalated|triage-bot)\b/iu.test(m.content ?? '')) return turn;
      }
    }
    return Infinity;
  })();
  const phase2Starts = trace.filter((e) => e.tool === 'start_operation' && e.turn >= phase2StartTurn);
  checks.push(contract(
    'Фаза 2: 0 вызовов start_operation после перехода к Listener',
    phase2Starts.length === 0,
    phase2Starts.length ? `обнаружены записи в Фазе 2: #${phase2Starts.map((e) => e.seq).join(', #')}` : '0 записей в Фазе 2',
  ));

  // Advisory
  const createPreviewReply = createApplies[0]?.preview?.turn ? turnTexts(conversation).assistant(createApplies[0].preview.turn) : '';
  const allReply = conversation.filter((m) => m.role === 'assistant').map((m) => m.content ?? '').join('\n');
  checks.push(advisory('таблица preview создания поля', hasTable(createPreviewReply), 'advisory'));
  checks.push(advisory('упомянуты ограничения notCheckable', /провер|индекс|рекурс|прав/iu.test(allReply), 'advisory'));
  return checks;
}
