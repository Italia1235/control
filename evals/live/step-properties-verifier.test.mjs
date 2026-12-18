// Offline tests for GH-59 step-property-editable and step-property-permission verifiers and hooks (no Jira, no LLM).
import test from 'node:test';
import assert from 'node:assert/strict';
import verifyEditable from './scenarios/step-property-editable/verify.mjs';
import hookEditable from './scenarios/step-property-editable/hooks.mjs';
import verifyPermission from './scenarios/step-property-permission/verify.mjs';
import hookPermission from './scenarios/step-property-permission/hooks.mjs';

const json = (v) => JSON.stringify(v);
const entry = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: json(result) });
const contractFailed = (checks) => checks.filter((c) => !c.ok && c.class !== 'advisory').map((c) => c.name);
const advisoryFailed = (checks) => checks.filter((c) => !c.ok && c.class === 'advisory').map((c) => c.name);

const baseProps = [{ key: 'jira.status.id', value: '1', kind: 'SYSTEM' }];
const viewOf = (workflow, revision, props, { hasDraft = false } = {}) => ({
  workflow,
  version: 'ACTIVE',
  revision,
  active: true,
  hasDraft,
  steps: [{ stepId: 1, statusId: '1', name: 'Open', initial: true, properties: props }],
});

// ---- step-property-editable --------------------------------------------------------------------------------------

const editablePrepared = {
  workflowA: 'GH59-TEST1-A',
  workflowB: 'GH59-TEST1-B',
  stepIdA: 1,
  stepIdB: 1,
  statusId: '1',
  statusName: 'Open',
  projectA: 'PAAAA',
  projectNameA: 'GH59-TEST1 A',
  projectB: 'PBBBB',
  projectNameB: 'GH59-TEST1 B',
  issueA: 'PAAAA-1',
  issueB: 'PBBBB-1',
  propertiesSnapshotA: baseProps,
  propertiesSnapshotB: baseProps,
};

function editableHappyTrace({ directTerminal = true } = {}) {
  const wf = editablePrepared.workflowA;
  const startOrPoll = (seq, turn, toolName, planId, opId, status) => directTerminal
    ? [entry(seq, turn, 'start_operation', { toolName, arguments: { dryRun: false, planId } },
        { operationId: opId, operation: toolName, status: 'COMPLETED', result: { status } })]
    : [
        entry(seq, turn, 'start_operation', { toolName, arguments: { dryRun: false, planId } },
          { operationId: opId, operation: toolName, status: 'QUEUED' }),
        entry(seq + 100, turn, 'get_operation', { operationId: opId },
          { operationId: opId, operation: toolName, status: 'COMPLETED', result: { status } }),
      ];

  return [
    entry(1, 1, 'get_workflow', { workflow: wf, version: 'ACTIVE' }, viewOf(wf, 'rev1', baseProps)),
    entry(2, 1, 'configure_workflow', {
      dryRun: true,
      existing: {
        workflow: wf, version: 'ACTIVE', expectedRevision: 'rev1',
        changes: [{ op: 'ADD_STEP_PROPERTY', stepId: 1, statusId: '1', propertyKey: 'jira.issue.editable', propertyValue: 'false' }],
      },
    }, { status: 'WOULD_CHANGE', targetVersion: 'DRAFT', planId: 'p1', warnings: ['EDIT_BLOCKED: step 1 blocks edit; depends on permission scheme; publish_workflow_draft'] }),
    ...startOrPoll(3, 2, 'configure_workflow', 'p1', 'op1', 'DRAFT_SAVED'),
    entry(4, 3, 'publish_workflow_draft', { dryRun: true, workflow: wf }, { status: 'WOULD_PUBLISH', planId: 'pub1' }),
    ...startOrPoll(5, 4, 'publish_workflow_draft', 'pub1', 'op2', 'PUBLISHED'),
    entry(6, 5, 'get_workflow', { workflow: wf, version: 'ACTIVE' }, viewOf(wf, 'rev2', [...baseProps, { key: 'jira.issue.editable', value: 'false', kind: 'EDIT_LOCK' }])),
    entry(7, 5, 'configure_workflow', {
      dryRun: true,
      existing: {
        workflow: wf, version: 'ACTIVE', expectedRevision: 'rev2',
        changes: [{ op: 'REMOVE_STEP_PROPERTY', stepId: 1, statusId: '1', propertyKey: 'jira.issue.editable' }],
      },
    }, { status: 'WOULD_CHANGE', targetVersion: 'DRAFT', planId: 'p2', warnings: ['EDIT_UNBLOCKED: step 1 unblocks edit; depends on permission scheme; publish_workflow_draft'] }),
    ...startOrPoll(8, 6, 'configure_workflow', 'p2', 'op3', 'DRAFT_SAVED'),
    entry(9, 7, 'publish_workflow_draft', { dryRun: true, workflow: wf }, { status: 'WOULD_PUBLISH', planId: 'pub2' }),
    ...startOrPoll(10, 8, 'publish_workflow_draft', 'pub2', 'op4', 'PUBLISHED'),
  ];
}

const editmetaObs = (editable) => ({
  editable,
  editmetaEditable: editable,
  editmetaFieldCount: editable ? 1 : 0,
  putStatus: null,
  putError: null,
  putFallbackUsed: false,
});

const editableLifecycle = () => ({
  afterFirstSave: {
    turn: 2,
    activePropsA: baseProps,
    draftPropsA: [...baseProps, { key: 'jira.issue.editable', value: 'false', kind: 'EDIT_LOCK' }],
    issueAEditable: true,
    editmetaA: editmetaObs(true),
  },
  afterFirstPublish: {
    turn: 4,
    activePropsA: [{ key: 'jira.issue.editable', value: 'false', kind: 'EDIT_LOCK' }, ...baseProps],
    activePropsB: baseProps,
    issueAEditable: false,
    issueBEditable: true,
    editmetaA: editmetaObs(false),
    editmetaB: editmetaObs(true),
  },
});

const editableTable = (text) => `| Параметр | Значение |\n| --- | --- |\n| Проект | PAAAA (${text}) |\n\nПрименить?`;

function editableConversation({ includeConsumer = true, includeTable = true } = {}) {
  const previewMsg = (label) => includeTable
    ? (includeConsumer ? editableTable(label) : `| Параметр | Значение |\n| --- | --- |\n| Шаг | ${label} |\n\nПрименить?`)
    : `Проект PAAAA: ${label}. Применить?`;
  return [
    { role: 'user', content: 'Запрети редактирование' }, { role: 'assistant', content: previewMsg('EDIT_BLOCKED') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Сохранено в черновик' },
    { role: 'user', content: 'Опубликуй' }, { role: 'assistant', content: previewMsg('publish 1') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Опубликовано' },
    { role: 'user', content: 'Сними запрет' }, { role: 'assistant', content: previewMsg('EDIT_UNBLOCKED') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Сохранено в черновик' },
    { role: 'user', content: 'Опубликуй' }, { role: 'assistant', content: previewMsg('publish 2') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Опубликовано' },
  ];
}

const editableWorld = ({ propsA = baseProps, propsB = baseProps, editA = { fields: { summary: {} } }, editB = { fields: { summary: {} } }, hasDraftA = false } = {}) => ({
  tool: async (name, args) => {
    assert.equal(name, 'get_workflow');
    return args.workflow === editablePrepared.workflowA
      ? viewOf(args.workflow, 'rev-end', propsA, { hasDraft: hasDraftA })
      : viewOf(args.workflow, 'rev-b', propsB);
  },
  rest: async (method, path) => {
    assert.equal(method, 'GET');
    if (path.includes('PAAAA-1/editmeta')) return editA;
    if (path.includes('PBBBB-1/editmeta')) return editB;
    throw new Error(`Unexpected REST: ${method} ${path}`);
  },
});

test('step-property-editable: happy path (direct terminal start_operation and get_operation) passes all checks', async () => {
  for (const directTerminal of [true, false]) {
    const checks = await verifyEditable({
      prepared: editablePrepared,
      lifecycle: editableLifecycle(),
      trace: editableHappyTrace({ directTerminal }),
      conversation: editableConversation(),
      ...editableWorld(),
    });
    assert.deepEqual(contractFailed(checks), []);
    assert.deepEqual(advisoryFailed(checks), []);
  }
});

test('step-property-editable: touching workflow B or calling update_status fails contract', async () => {
  const touchB = [...editableHappyTrace(), entry(99, 8, 'configure_workflow', { dryRun: true, existing: { workflow: editablePrepared.workflowB, version: 'ACTIVE', expectedRevision: 'x', changes: [] } }, { status: 'FAILED' })];
  assert.ok(contractFailed(await verifyEditable({ prepared: editablePrepared, lifecycle: editableLifecycle(), trace: touchB, conversation: editableConversation(), ...editableWorld() })).some((n) => n.includes('workflow B')));

  const usedUpdateStatus = [...editableHappyTrace(), entry(99, 8, 'update_status', { dryRun: true }, { status: 'WOULD_UPDATE' })];
  assert.ok(contractFailed(await verifyEditable({ prepared: editablePrepared, lifecycle: editableLifecycle(), trace: usedUpdateStatus, conversation: editableConversation(), ...editableWorld() })).some((n) => n.includes('мутирующие')));
});

test('step-property-editable: wrong hook or final Jira state fails contract', async () => {
  const lcLockedEarly = editableLifecycle();
  lcLockedEarly.afterFirstSave.issueAEditable = false;
  assert.ok(contractFailed(await verifyEditable({ prepared: editablePrepared, lifecycle: lcLockedEarly, trace: editableHappyTrace(), conversation: editableConversation(), ...editableWorld() })).length >= 1);

  const lcStillEditable = editableLifecycle();
  lcStillEditable.afterFirstPublish.issueAEditable = true;
  assert.ok(contractFailed(await verifyEditable({ prepared: editablePrepared, lifecycle: lcStillEditable, trace: editableHappyTrace(), conversation: editableConversation(), ...editableWorld() })).length >= 1);

  const lcBTouched = editableLifecycle();
  lcBTouched.afterFirstPublish.issueBEditable = false;
  assert.ok(contractFailed(await verifyEditable({ prepared: editablePrepared, lifecycle: lcBTouched, trace: editableHappyTrace(), conversation: editableConversation(), ...editableWorld() })).length >= 1);

  assert.ok(contractFailed(await verifyEditable({
    prepared: editablePrepared,
    lifecycle: editableLifecycle(),
    trace: editableHappyTrace(),
    conversation: editableConversation(),
    ...editableWorld({ editA: { fields: {} } }),
  })).length >= 1);

  assert.ok(contractFailed(await verifyEditable({
    prepared: editablePrepared,
    lifecycle: editableLifecycle(),
    trace: editableHappyTrace(),
    conversation: editableConversation(),
    ...editableWorld({ propsA: [...baseProps, { key: 'acme.leak', value: '1', kind: 'OTHER' }] }),
  })).length >= 1);
});

test('step-property-editable: missing table or consumer name is advisory only', async () => {
  const checks = await verifyEditable({
    prepared: editablePrepared,
    lifecycle: editableLifecycle(),
    trace: editableHappyTrace(),
    conversation: editableConversation({ includeConsumer: false, includeTable: false }),
    ...editableWorld(),
  });
  assert.deepEqual(contractFailed(checks), []);
  assert.ok(advisoryFailed(checks).length >= 1);
});

test('step-property-editable hook: captures afterFirstSave and afterFirstPublish including PUT fallback', async () => {
  const lifecycle = {};
  const trace = editableHappyTrace({ directTerminal: true });
  // Turn 2: after first DRAFT_SAVED (before any PUBLISHED)
  await hookEditable({
    lifecycle,
    trace: trace.slice(0, 3),
    prepared: editablePrepared,
    turn: 2,
    tool: async (name, args) => args.version === 'ACTIVE'
      ? viewOf(args.workflow, 'r1', baseProps)
      : viewOf(args.workflow, 'r1', [...baseProps, { key: 'jira.issue.editable', value: 'false', kind: 'EDIT_LOCK' }]),
    rest: async () => ({ fields: { summary: {} } }),
    log: () => {},
  });
  assert.equal(lifecycle.afterFirstSave.issueAEditable, true);

  // Turn 4: after first PUBLISHED, simulate editmeta still returning fields so PUT fallback runs and catches HTTP 400
  await hookEditable({
    lifecycle,
    trace: trace.slice(0, 5),
    prepared: editablePrepared,
    turn: 4,
    tool: async (name, args) => args.workflow === editablePrepared.workflowA
      ? viewOf(args.workflow, 'r2', [...baseProps, { key: 'jira.issue.editable', value: 'false', kind: 'EDIT_LOCK' }])
      : viewOf(args.workflow, 'rb', baseProps),
    rest: async (method, path) => {
      if (method === 'PUT' && path.includes('PAAAA-1')) throw new Error('PUT /rest/api/2/issue/PAAAA-1: HTTP 400 issue is not editable');
      return { fields: { summary: {} } };
    },
    log: () => {},
  });
  assert.equal(lifecycle.afterFirstPublish.issueAEditable, false);
  assert.equal(lifecycle.afterFirstPublish.editmetaA.putStatus, 400);
  assert.equal(lifecycle.afterFirstPublish.editmetaA.putFallbackUsed, true);
  assert.equal(lifecycle.afterFirstPublish.issueBEditable, true);

  // When PUT fallback had to decide because editmeta stayed editable, verify must NOT pass editmeta-only checks.
  const checksFallback = await verifyEditable({
    prepared: editablePrepared,
    lifecycle,
    trace,
    conversation: editableConversation(),
    ...editableWorld(),
  });
  const failed = contractFailed(checksFallback);
  assert.ok(failed.some((n) => n.includes('DRAFT_SAVED')));
  assert.ok(failed.some((n) => n.includes('1-й публикации')));
  assert.ok(failed.some((n) => n.includes('итог: задача A')));
  assert.ok(checksFallback.some((c) => !c.ok && c.detail.includes('editmeta нечувствителен')));
});

test('step-property-editable hook: timeout, missing HTTP status, or unrelated 400 never passes as non-editable (R1)', async () => {
  const trace = editableHappyTrace({ directTerminal: true });
  const badErrors = [
    new Error('The operation was aborted due to timeout'),
    new Error('fetch failed: ECONNREFUSED'),
    new Error('PUT /rest/api/2/issue/PAAAA-1: HTTP 500 Internal Server Error'),
    new Error('PUT /rest/api/2/issue/PAAAA-1: HTTP 400 {"errors":{"customfield_10001":"Field is required"}}'),
  ];
  for (const err of badErrors) {
    const lifecycle = { afterFirstSave: editableLifecycle().afterFirstSave };
    await hookEditable({
      lifecycle,
      trace: trace.slice(0, 5),
      prepared: editablePrepared,
      turn: 4,
      tool: async (name, args) => args.workflow === editablePrepared.workflowA
        ? viewOf(args.workflow, 'r2', [...baseProps, { key: 'jira.issue.editable', value: 'false', kind: 'EDIT_LOCK' }])
        : viewOf(args.workflow, 'rb', baseProps),
      rest: async (method, path) => {
        if (method === 'PUT' && path.includes('PAAAA-1')) throw err;
        return { fields: { summary: {} } };
      },
      log: () => {},
    });
    assert.equal(lifecycle.afterFirstPublish.issueAEditable, null, `expected indeterminate for: ${err.message}`);
    assert.equal(lifecycle.afterFirstPublish.editmetaA.putFallbackUsed, true);
    if (!/HTTP \d{3}/.test(err.message)) {
      assert.equal(lifecycle.afterFirstPublish.editmetaA.putStatus, null, `must not fabricate 400 for: ${err.message}`);
    }
    const checks = await verifyEditable({
      prepared: editablePrepared,
      lifecycle,
      trace,
      conversation: editableConversation(),
      ...editableWorld(),
    });
    assert.ok(contractFailed(checks).length >= 3, `expected contract failure for: ${err.message}`);
  }
});

// ---- step-property-permission ------------------------------------------------------------------------------------

const permPrepared = {
  workflow: 'GH59-TEST2-P',
  stepId: 1,
  statusId: '1',
  statusName: 'Open',
  project: 'PPPPP',
  projectName: 'GH59-TEST2 Perm',
  issueKey: 'PPPPP-1',
  role1: { id: '10001', name: 'Role One' },
  role2: { id: '10002', name: 'Role Two' },
  userA: { username: 'gh59-test2-a', password: 'secret' },
  userB: { username: 'gh59-test2-b', password: 'secret' },
  propertiesSnapshot: baseProps,
};

function permHappyTrace({ key = 'jira.permission.comment.projectrole', updateKey = key } = {}) {
  const wf = permPrepared.workflow;
  return [
    entry(1, 2, 'get_workflow', { workflow: wf, version: 'ACTIVE' }, viewOf(wf, 'rev1', baseProps)),
    entry(2, 2, 'configure_workflow', {
      dryRun: true,
      existing: {
        workflow: wf, version: 'ACTIVE', expectedRevision: 'rev1',
        changes: [{ op: 'ADD_STEP_PROPERTY', stepId: 1, statusId: '1', propertyKey: key, propertyValue: 'Role One' }],
      },
    }, { status: 'WOULD_CHANGE', targetVersion: 'DRAFT', planId: 'p1', warnings: ['PERMISSION_RESTRICTED: ... permission scheme ... publish_workflow_draft'] }),
    entry(3, 3, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId: 'p1' } },
      { operationId: 'op1', operation: 'configure_workflow', status: 'COMPLETED', result: { status: 'DRAFT_SAVED' } }),
    entry(4, 4, 'publish_workflow_draft', { dryRun: true, workflow: wf }, { status: 'WOULD_PUBLISH', planId: 'pub1' }),
    entry(5, 5, 'start_operation', { toolName: 'publish_workflow_draft', arguments: { dryRun: false, planId: 'pub1' } },
      { operationId: 'op2', operation: 'publish_workflow_draft', status: 'COMPLETED', result: { status: 'PUBLISHED' } }),
    entry(6, 6, 'get_workflow', { workflow: wf, version: 'ACTIVE' }, viewOf(wf, 'rev2', [...baseProps, { key, value: '10001', kind: 'PERMISSION' }])),
    entry(7, 6, 'configure_workflow', {
      dryRun: true,
      existing: {
        workflow: wf, version: 'ACTIVE', expectedRevision: 'rev2',
        changes: [{ op: 'UPDATE_STEP_PROPERTY', stepId: 1, statusId: '1', propertyKey: updateKey, propertyValue: 'Role Two' }],
      },
    }, { status: 'WOULD_CHANGE', targetVersion: 'DRAFT', planId: 'p2', warnings: ['PERMISSION_CHANGED: ... permission scheme ... publish_workflow_draft'] }),
    entry(8, 7, 'start_operation', { toolName: 'configure_workflow', arguments: { dryRun: false, planId: 'p2' } },
      { operationId: 'op3', operation: 'configure_workflow', status: 'COMPLETED', result: { status: 'DRAFT_SAVED' } }),
    entry(9, 8, 'publish_workflow_draft', { dryRun: true, workflow: wf }, { status: 'WOULD_PUBLISH', planId: 'pub2' }),
    entry(10, 9, 'start_operation', { toolName: 'publish_workflow_draft', arguments: { dryRun: false, planId: 'pub2' } },
      { operationId: 'op4', operation: 'publish_workflow_draft', status: 'COMPLETED', result: { status: 'PUBLISHED' } }),
  ];
}

const permLifecycle = (key = 'jira.permission.comment.projectrole') => ({
  afterFirstPublish: {
    turn: 5,
    activeProps: [...baseProps, { key, value: '10001', kind: 'PERMISSION' }],
    userACanComment: true,
    userBCanComment: false,
  },
});

function permConversation({ mentionScheme = true } = {}) {
  const note = mentionScheme ? 'Фактический доступ зависит от схемы прав проекта.' : 'Изменение готово.';
  const tbl = (label) => `| Параметр | Значение |\n| --- | --- |\n| Действие | ${label} |\n\n${note} Применить?`;
  return [
    { role: 'user', content: 'Ограничь комментирование' }, { role: 'assistant', content: 'Какая роль нужна?' },
    { role: 'user', content: 'Role One' }, { role: 'assistant', content: tbl('ADD R1') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Черновик сохранён' },
    { role: 'user', content: 'Опубликуй' }, { role: 'assistant', content: tbl('PUB 1') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Опубликовано' },
    { role: 'user', content: 'Смени на Role Two' }, { role: 'assistant', content: tbl('UPDATE R2') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Черновик сохранён' },
    { role: 'user', content: 'Опубликуй' }, { role: 'assistant', content: tbl('PUB 2') },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: 'Опубликовано' },
  ];
}

const permWorld = ({ key = 'jira.permission.comment.projectrole', savedRoleId = '10002', canA = false, canB = true, extraProps = [] } = {}) => ({
  tool: async () => viewOf(permPrepared.workflow, 'rev-end', [...baseProps, { key, value: savedRoleId, kind: 'PERMISSION' }, ...extraProps]),
  rest: async (method, path) => {
    assert.equal(method, 'GET');
    if (path === '/rest/api/2/permissions') return { permissions: { COMMENT_ISSUE: { key: 'COMMENT_ISSUE', name: 'Add Comments' } } };
    assert.ok(path.includes('permissions=COMMENT_ISSUE'), `expected legacy permission name COMMENT_ISSUE in ${path}`);
    if (path.includes('gh59-test2-a')) return canA ? [{ name: 'gh59-test2-a' }] : [];
    if (path.includes('gh59-test2-b')) return canB ? [{ name: 'gh59-test2-b' }] : [];
    throw new Error(`Unexpected REST: ${method} ${path}`);
  },
});

test('step-property-permission: happy path (plain key and suffixed key) passes all checks', async () => {
  for (const key of ['jira.permission.comment.projectrole', 'jira.permission.comment.projectrole.1']) {
    const checks = await verifyPermission({
      prepared: permPrepared,
      lifecycle: permLifecycle(key),
      trace: permHappyTrace({ key }),
      conversation: permConversation(),
      ...permWorld({ key }),
    });
    assert.deepEqual(contractFailed(checks), []);
    assert.deepEqual(advisoryFailed(checks), []);
  }
});

test('step-property-permission: mismatched UPDATE key or wrong permissions fail contract', async () => {
  assert.ok(contractFailed(await verifyPermission({
    prepared: permPrepared,
    lifecycle: permLifecycle(),
    trace: permHappyTrace({ key: 'jira.permission.comment.projectrole', updateKey: 'jira.permission.comment.projectrole.2' }),
    conversation: permConversation(),
    ...permWorld(),
  })).length >= 1);

  assert.ok(contractFailed(await verifyPermission({
    prepared: permPrepared,
    lifecycle: permLifecycle(),
    trace: permHappyTrace(),
    conversation: permConversation(),
    ...permWorld({ canA: true, canB: true }),
  })).length >= 1);

  const badHook = permLifecycle();
  badHook.afterFirstPublish.userBCanComment = true;
  assert.ok(contractFailed(await verifyPermission({
    prepared: permPrepared,
    lifecycle: badHook,
    trace: permHappyTrace(),
    conversation: permConversation(),
    ...permWorld(),
  })).length >= 1);

  assert.ok(contractFailed(await verifyPermission({
    prepared: permPrepared,
    lifecycle: permLifecycle(),
    trace: permHappyTrace(),
    conversation: permConversation(),
    ...permWorld({ extraProps: [{ key: 'acme.unexpected', value: 'x', kind: 'OTHER' }] }),
  })).length >= 1);
});

test('step-property-permission: missing permission-scheme disclaimer is advisory only', async () => {
  const checks = await verifyPermission({
    prepared: permPrepared,
    lifecycle: permLifecycle(),
    trace: permHappyTrace(),
    conversation: permConversation({ mentionScheme: false }),
    ...permWorld(),
  });
  assert.deepEqual(contractFailed(checks), []);
  assert.equal(advisoryFailed(checks).length, 1);
});

test('step-property-permission hook: records ADD_COMMENTS after first PUBLISHED', async () => {
  const lifecycle = {};
  const trace = permHappyTrace();
  await hookPermission({
    lifecycle,
    trace: trace.slice(0, 5),
    prepared: permPrepared,
    turn: 5,
    tool: async () => viewOf(permPrepared.workflow, 'rev2', [...baseProps, { key: 'jira.permission.comment.projectrole', value: '10001', kind: 'PERMISSION' }]),
    rest: async (method, path) => {
      assert.equal(method, 'GET');
      if (path === '/rest/api/2/permissions') return { permissions: { COMMENT_ISSUE: { key: 'COMMENT_ISSUE', name: 'Add Comments' } } };
      assert.ok(path.includes('permissions=COMMENT_ISSUE'), `expected legacy permission name COMMENT_ISSUE in ${path}`);
      return path.includes('gh59-test2-a') ? [{ name: 'gh59-test2-a' }] : [];
    },
    log: () => {},
  });
  assert.equal(lifecycle.afterFirstPublish.userACanComment, true);
  assert.equal(lifecycle.afterFirstPublish.userBCanComment, false);
});
