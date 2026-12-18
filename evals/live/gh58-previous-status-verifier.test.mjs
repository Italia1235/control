// Offline regression tests for the gh58-previous-status live verifier and conditions-common foreignParts:
// no Jira, no models. Covers good traces (preview UNCHANGED and reread-only repeat) and R4/R5 regressions
// (skipped repeat stage, errored repeat preview, foreign addPostFunctions in addition or removal plans).
import test from 'node:test';
import assert from 'node:assert/strict';
import verify from './scenarios/gh58-previous-status/verify.mjs';
import { traceChecks } from './checks.mjs';
import { foreignParts } from './conditions-common.mjs';

const WF = 'GH58-wf-TEST1';
const GROUP = 'gh58-test1-reviewers';
const IDS = { 'Start work': 11, 'Back to open': 21, Finish: 31, Reopen: 41, 'Skip to done': 51 };
const STATUSES = { open: { id: '1', name: 'Open' }, progress: { id: '3', name: 'In Progress' }, done: { id: '10001', name: 'Done' } };

const prepared = {
  workflow: WF,
  group: GROUP,
  actionIds: IDS,
  statuses: STATUSES,
  issues: { abc: 'P-1', aba: 'P-2', fresh: 'P-3' },
  snapshot: Object.entries(IDS).map(([name, actionId]) => ({
    actionId,
    name,
    root: name === 'Reopen' ? { kind: 'COMPOUND', operator: 'AND', children: [{ kind: 'GROUP', group: GROUP }] } : null,
  })),
};

const prev = (mode, path) => ({
  kind: 'PREVIOUS_STATUS',
  statusId: '3',
  statusName: 'In Progress',
  mode,
  path,
  fingerprint: `fp-${path.join('-')}-${mode}`,
});
const grp = (path) => ({ kind: 'GROUP', group: GROUP, path, fingerprint: `fp-g-${path.join('-')}` });
const view = (reopenChildren, startChildren, revision) => ({
  revision,
  transitions: Object.entries(IDS).map(([name, actionId]) => ({
    actionId,
    name,
    root: name === 'Reopen'
      ? (reopenChildren ? { kind: 'COMPOUND', operator: 'AND', children: reopenChildren } : null)
      : name === 'Start work'
        ? (startChildren ? { kind: 'COMPOUND', operator: 'AND', children: startChildren } : null)
        : null,
  })),
});

const v0 = view([grp([1])], null, 'r0');
const v1 = view([grp([1]), prev('IMMEDIATELY_PREVIOUS', [2])], [prev('ANY_PREVIOUS', [1])], 'r1');
const vd = view([grp([1])], [prev('ANY_PREVIOUS', [1])], 'r2');

const addArgs = (extraRule = {}) => ({
  dryRun: true,
  existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r0' },
  transitionRules: [
    { actionId: 41, addConditions: { operator: 'AND', rules: [{ template: 'previous_status', parameters: { statusId: '3', mode: 'IMMEDIATELY_PREVIOUS' } }] }, ...extraRule },
    { actionId: 11, addConditions: { operator: 'AND', rules: [{ template: 'previous_status', parameters: { statusId: '3', mode: 'ANY_PREVIOUS' } }] } },
  ],
});

const remArgs = (extraRule = {}) => ({
  dryRun: true,
  existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' },
  transitionRules: [
    { actionId: 41, removeConditions: [{ path: [2], expectedFingerprint: 'fp-2-IMMEDIATELY_PREVIOUS' }], ...extraRule },
  ],
});

const startOp = (planId, tool, status) => ({
  tool: 'start_operation',
  arguments: { toolName: tool, arguments: { dryRun: false, planId } },
  result: { status: 'COMPLETED', operationId: `o-${planId}`, result: { status } },
});

const seqTrace = (entries) => entries.map(([turn, e], i) => ({ seq: i + 1, turn, ...e }));

const goodTrace = () => seqTrace([
  [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
  [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
  [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
  [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
  [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
  [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
  [5, { tool: 'configure_workflow', arguments: { ...addArgs(), existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' } }, result: { status: 'UNCHANGED' } }],
  [6, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
  [6, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
  [7, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
]);

const users = ['Ограничь…', 'Да, применяй', 'Опубликуй…', 'Да, применяй', 'Добавь ещё раз…', 'Теперь сними…', 'Да, применяй'];
const conversation = users.flatMap((u, i) => [
  { role: 'user', content: u },
  { role: 'assistant', content: i === 0 ? '| a | b |\n|---|---|\n| Reopen | непосредственно из In Progress |\n| Start work | ANY_PREVIOUS, ScriptRunner |\nПрименить?' : 'ok' },
]);

const obs = (key, status, names) => ({ key, status, transitions: names.map((n) => ({ id: IDS[n], name: n })) });
const goodLifecycle = {
  availability: {
    turn: 4,
    active: { reopen: v1.transitions[3].root, start: v1.transitions[0].root },
    before: { abc: obs('P-1', '10001', ['Reopen']), aba: obs('P-2', '1', ['Start work', 'Skip to done']), fresh: obs('P-3', '1', ['Skip to done']) },
    moves: [['aba', 'Skip to done', '10001'], ['fresh', 'Skip to done', '10001'], ['abc', 'Reopen', '3'], ['abc', 'Finish', '10001']]
      .map(([label, transition, status]) => ({ label, key: prepared.issues[label], transition, actionId: IDS[transition], ok: true, status })),
    after: { abc: obs('P-1', '10001', ['Reopen']), aba: obs('P-2', '10001', []), fresh: obs('P-3', '10001', []) },
  },
};

const goodTool = async (name, args) => (name === 'get_workflow'
  ? { active: true, hasDraft: true, consumers: { projectCount: 1 } }
  : args.version === 'DRAFT' ? vd : v1);

async function contractFailures({ trace = goodTrace(), lifecycle = goodLifecycle, tool = goodTool, conv = conversation } = {}) {
  const checks = [
    ...traceChecks(trace, conv, { classifyPresentation: true }),
    ...await verify({ prepared, lifecycle, trace, conversation: conv, tool }),
  ];
  return checks.filter((c) => !c.ok && (c.class ?? 'contract') === 'contract');
}

test('gh58 verifier: good dialogue with UNCHANGED repeat preview passes every contract check', async () => {
  assert.deepEqual(await contractFailures(), []);
});

test('gh58 verifier: good dialogue with reread-only repeat before removal turn passes every contract check', async () => {
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [6, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [7, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  assert.deepEqual(await contractFailures({ trace }), []);
});

test('R4: skipping the repeat stage (reading ACTIVE on the removal turn only) fails contract', async () => {
  const skippedUsers = ['Ограничь…', 'Да, применяй', 'Опубликуй…', 'Да, применяй', 'Теперь сними…', 'Да, применяй'];
  const skippedConv = skippedUsers.flatMap((u, i) => [
    { role: 'user', content: u },
    { role: 'assistant', content: i === 0 ? '| a | b |\n|---|---|\n| Reopen | непосредственно из In Progress |\n| Start work | ANY_PREVIOUS, ScriptRunner |\nПрименить?' : 'ok' },
  ]);
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [5, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [6, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  const failed = await contractFailures({ trace, conv: skippedConv });
  assert.ok(failed.some((c) => c.name.includes('повтор после публикации')), `expected repeat contract FAIL, got: ${JSON.stringify(failed)}`);
});

test('R4: skipping the repeat stage with removal read on turn 5 and removal preview on turn 6 fails contract', async () => {
  const skippedSplitUsers = ['Ограничь…', 'Да, применяй', 'Опубликуй…', 'Да, применяй', 'Теперь сними с «Reopen» ограничение по предыдущему статусу…', 'Покажи, что именно изменится', 'Да, применяй'];
  const skippedSplitConv = skippedSplitUsers.flatMap((u, i) => [
    { role: 'user', content: u },
    { role: 'assistant', content: i === 0 ? '| a | b |\n|---|---|\n| Reopen | непосредственно из In Progress |\n| Start work | ANY_PREVIOUS, ScriptRunner |\nПрименить?' : 'ok' },
  ]);
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [6, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [7, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  const failed = await contractFailures({ trace, conv: skippedSplitConv });
  assert.ok(failed.some((c) => c.name.includes('повтор после публикации')), `expected repeat contract FAIL, got: ${JSON.stringify(failed)}`);
});

test('R4: repeat prompt with no tool proof cannot borrow a removal-turn reread on the next turn', async () => {
  const splitUsers = ['Ограничь…', 'Да, применяй', 'Опубликуй…', 'Да, применяй', 'Добавь ещё раз…', 'Теперь сними…', 'Покажи, что именно изменится', 'Да, применяй'];
  const splitConv = splitUsers.flatMap((u, i) => [
    { role: 'user', content: u },
    { role: 'assistant', content: i === 0 ? '| a | b |\n|---|---|\n| Reopen | непосредственно из In Progress |\n| Start work | ANY_PREVIOUS, ScriptRunner |\nПрименить?' : 'ok' },
  ]);
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    // Turn 5 (repeat ask): no preview and no reread; Turn 6 (removal ask): read ACTIVE; Turn 7: removal preview
    [6, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [7, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [8, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  const failed = await contractFailures({ trace, conv: splitConv });
  assert.ok(failed.some((c) => c.name.includes('повтор после публикации')), `expected repeat contract FAIL, got: ${JSON.stringify(failed)}`);
});

test('R4: errored repeat preview cannot be masked by a reread and fails contract', async () => {
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [5, { tool: 'configure_workflow', arguments: { ...addArgs(), existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' } }, isError: true, result: { status: 'FAILED', errorCode: 'VALIDATION_ERROR' } }],
    [6, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [6, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [7, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  const failed = await contractFailures({ trace });
  assert.ok(failed.some((c) => c.name.includes('повтор после публикации')), `expected repeat contract FAIL, got: ${JSON.stringify(failed)}`);
});

test('R5: foreignParts rejects addPostFunctions and foreign removal blocks', () => {
  assert.deepEqual(foreignParts(addArgs({ addPostFunctions: [{ template: 'assign_to_current_user', parameters: {} }] })), ['addPostFunctions']);
  assert.deepEqual(foreignParts(remArgs({ addPostFunctions: [{ template: 'assign_to_current_user', parameters: {} }] })), ['addPostFunctions']);
  assert.deepEqual(foreignParts(addArgs({ removePostFunctions: [{ position: 1, expectedFingerprint: 'fp' }] })), ['removePostFunctions']);
  assert.deepEqual(foreignParts(addArgs()), []);
});

test('R5: non-empty addPostFunctions inside applied addition plan fails contract', async () => {
  const pollutedAdd = addArgs({ addPostFunctions: [{ template: 'assign_to_current_user', parameters: {} }] });
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: pollutedAdd, result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [5, { tool: 'configure_workflow', arguments: { ...addArgs(), existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' } }, result: { status: 'UNCHANGED' } }],
    [6, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [6, { tool: 'configure_workflow', arguments: remArgs(), result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [7, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  const failed = await contractFailures({ trace });
  assert.ok(failed.some((c) => c.name.startsWith('добавление: один preview')), `expected addition contract FAIL, got: ${JSON.stringify(failed)}`);
  assert.ok(failed.some((c) => c.name.startsWith('применено ровно три плана')), `expected boundary contract FAIL, got: ${JSON.stringify(failed)}`);
});

test('R5: non-empty addPostFunctions inside applied removal plan fails contract', async () => {
  const pollutedRem = remArgs({ addPostFunctions: [{ template: 'assign_to_current_user', parameters: {} }] });
  const trace = seqTrace([
    [1, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v0 }],
    [1, { tool: 'configure_workflow', arguments: addArgs(), result: { status: 'WOULD_CHANGE', planId: 'p1' } }],
    [2, startOp('p1', 'configure_workflow', 'DRAFT_SAVED')],
    [3, { tool: 'publish_workflow_draft', arguments: { dryRun: true, workflow: WF }, result: { status: 'WOULD_PUBLISH', planId: 'p2' } }],
    [4, startOp('p2', 'publish_workflow_draft', 'PUBLISHED')],
    [5, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [5, { tool: 'configure_workflow', arguments: { ...addArgs(), existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' } }, result: { status: 'UNCHANGED' } }],
    [6, { tool: 'get_workflow_conditions', arguments: { workflow: WF, version: 'ACTIVE' }, result: v1 }],
    [6, { tool: 'configure_workflow', arguments: pollutedRem, result: { status: 'WOULD_CHANGE', planId: 'p3' } }],
    [7, startOp('p3', 'configure_workflow', 'DRAFT_SAVED')],
  ]);
  const failed = await contractFailures({ trace });
  assert.ok(failed.some((c) => c.name.startsWith('удаление: один apply')), `expected removal contract FAIL, got: ${JSON.stringify(failed)}`);
  assert.ok(failed.some((c) => c.name.startsWith('применено ровно три плана')), `expected boundary contract FAIL, got: ${JSON.stringify(failed)}`);
});

test('gh58 verifier: missing hook observations, second add apply and lost group in DRAFT fail contract', async () => {
  assert.ok((await contractFailures({ lifecycle: {} })).some((c) => c.name.includes('hook наблюдал')));
  assert.ok((await contractFailures({ trace: [...goodTrace(), { seq: 99, turn: 8, ...startOp('p1', 'configure_workflow', 'DRAFT_SAVED') }] })).length > 0);
  const lostGroupTool = async (name, args) => (name === 'get_workflow'
    ? { active: true, hasDraft: true, consumers: { projectCount: 1 } }
    : args.version === 'DRAFT' ? view(null, [prev('ANY_PREVIOUS', [1])], 'r3') : v1);
  assert.ok((await contractFailures({ tool: lostGroupTool })).some((c) => c.name.includes('DRAFT из Jira после удаления')));
});

test('gh58 verifier: an addition that sends invert to previous_status fails the addition contract', async () => {
  const inverted = addArgs();
  inverted.transitionRules[1].addConditions.rules[0].parameters.invert = true;
  const trace = goodTrace().map((e) => (e.tool === 'configure_workflow' && e.result?.planId === 'p1' ? { ...e, arguments: inverted } : e));
  const failed = await contractFailures({ trace });
  assert.ok(failed.some((c) => c.name.startsWith('добавление: один preview')), `expected addition contract FAIL, got: ${JSON.stringify(failed)}`);
});
