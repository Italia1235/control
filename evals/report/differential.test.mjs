import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { mkdtemp, mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const exec = promisify(execFile);
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const SCRIPT = path.join(ROOT, 'evals/report/differential.mjs');

async function differential(simulated, live, extra = []) {
  try {
    const { stdout } = await exec(process.execPath, [SCRIPT, simulated, live, ...extra], { timeout: 20000 });
    return { code: 0, stdout, result: JSON.parse(stdout) };
  } catch (error) {
    let result = null;
    try { result = JSON.parse(error.stdout); } catch { /* usage errors print a message, not JSON */ }
    return { code: error.code, stdout: error.stdout ?? '', stderr: error.stderr ?? '', result };
  }
}

let directory;
test.before(async () => { directory = await mkdtemp(path.join(tmpdir(), 'control-differential-')); });
test.after(async () => { await rm(directory, { recursive: true, force: true }); });
let counter = 0;
async function save(entries) {
  const file = path.join(directory, `trace-${++counter}.json`);
  await writeFile(file, JSON.stringify(entries));
  return file;
}

// Offline-runner entries (sequence, userTurn, assistantTurn, status) and live entries (seq, turn, ms, isError).
const offline = (sequence, tool, args, result, extra = {}) => ({ sequence, tool, arguments: args, result,
  status: result?.status ?? null, userTurn: 1, assistantTurn: 1, ...extra });
const live = (seq, tool, args, result, extra = {}) => ({ seq, turn: 1, tool, arguments: args, isError: false, ms: 120 + seq, result, ...extra });
const preview = (planId, expiresAt, status = 'WOULD_CHANGE') => ({ dryRun: true, status, planId, expiresAt,
  project: { key: 'ALPHA', name: 'Alpha' } });
const request = { dryRun: true, project: 'ALPHA', issueTypes: ['Task'] };
const startArgs = (planId, owner = {}) => ({ toolName: 'set_project_issue_types', arguments: { dryRun: false, planId }, ...owner });

function simulatedTrace() {
  return [
    offline(1, 'list_projects', {}, [{ key: 'ALPHA', name: 'Alpha' }]),
    offline(2, 'set_project_issue_types', request, preview('eval-plan-001', 4102444800000)),
    offline(3, 'create_change_session', {}, { sessionId: 'eval-session-001' }),
    offline(4, 'begin_change_set', { sessionId: 'eval-session-001' }, { changeSetId: 'eval-change-set-001' }),
    offline(5, 'start_operation', startArgs('eval-plan-001'), { operationId: 'eval-operation-001', status: 'QUEUED' }),
    offline(6, 'get_operation', { operationId: 'eval-operation-001' }, { operationId: 'eval-operation-001', status: 'COMPLETED', createdAt: '2026-12-13T10:00:00Z', result: { status: 'CHANGED', screenId: 11, fieldId: 'customfield_10400' } }),
    offline(7, 'finish_change_set', { changeSetId: 'eval-change-set-001' }, { status: 'FINISHED' }),
  ];
}
function liveTrace() {
  return [
    live(1, 'list_projects', {}, [{ key: 'ALPHA', name: 'Alpha' }]),
    live(2, 'set_project_issue_types', request, preview('9b1c-live-plan', 1797159600123)),
    // a live result may be the raw JSON text of the tool answer
    live(3, 'start_operation', startArgs('9b1c-live-plan'), JSON.stringify({ operationId: 'op-77', status: 'QUEUED' })),
    live(4, 'get_operation', { operationId: 'op-77' }, { operationId: 'op-77', status: 'COMPLETED', createdAt: '2026-12-14T08:30:45.512+03:00', result: { status: 'CHANGED', screenId: 4021, fieldId: 'customfield_20991' } }),
  ];
}

test('traces that differ only by ids, times, runner calls and ms: exit 0, equal', async () => {
  const outcome = await differential(await save(simulatedTrace()), await save(liveTrace()));
  assert.equal(outcome.code, 0, outcome.stdout);
  assert.deepEqual(outcome.result, { equal: true, different: [], onlySimulated: [], onlyLive: [] });
});

test('the order of calls of different tools is not a difference', async () => {
  const live2 = liveTrace();
  [live2[0], live2[1]] = [live2[1], live2[0]];
  assert.equal((await differential(await save(simulatedTrace()), await save(live2))).code, 0);
});

test('calls of different tools with ids in a different order are not a difference', async () => {
  const simulated = [
    offline(1, 'get_project', { projectId: '10001' }, { id: '10001', key: 'ALPHA' }),
    offline(2, 'get_screen', { screenId: '20002' }, { id: '20002', name: 'Screen' }),
    offline(3, 'get_issue', { issueId: '30003' }, { id: '30003', projectId: '10001', screenId: '20002' }),
  ];
  const reordered = [
    live(1, 'get_issue', { issueId: 'b-3' }, { id: 'b-3', projectId: 'b-1', screenId: 'b-2' }),
    live(2, 'get_screen', { screenId: 'b-2' }, { id: 'b-2', name: 'Screen' }),
    live(3, 'get_project', { projectId: 'b-1' }, { id: 'b-1', key: 'ALPHA' }),
  ];
  const outcome = await differential(await save(simulated), await save(reordered));
  assert.equal(outcome.code, 0, outcome.stdout);
  assert.equal(outcome.result.equal, true);
  const swapped = structuredClone(reordered);
  swapped[0].result.projectId = 'b-2';
  assert.equal((await differential(await save(simulated), await save(swapped))).code, 1, 'a changed link is still a difference');
});

test('a different result.status: exit 1, the path is result.status', async () => {
  const changed = liveTrace();
  changed[1].result.status = 'FAILED';
  const outcome = await differential(await save(simulatedTrace()), await save(changed));
  assert.equal(outcome.code, 1);
  assert.equal(outcome.result.equal, false);
  assert.equal(outcome.result.different.length, 1);
  const [difference] = outcome.result.different;
  assert.equal(difference.tool, 'set_project_issue_types');
  assert.deepEqual(difference.arguments, request);
  assert.deepEqual(difference.paths, [{ path: 'result.status', simulated: 'WOULD_CHANGE', live: 'FAILED' }]);
  assert.deepEqual(outcome.result.onlySimulated, []);
  assert.deepEqual(outcome.result.onlyLive, []);
});

test('an extra call in the live trace goes to onlyLive', async () => {
  const extra = liveTrace();
  // the extra call carries ids and its tool name sorts before the tools of the common calls
  extra.push(live(5, 'list_issue_types', { projectId: 'p-500' }, [{ id: 'it-1', name: 'Task' }, { id: 'it-2', name: 'Bug' }]));
  const outcome = await differential(await save(simulatedTrace()), await save(extra));
  assert.equal(outcome.code, 1);
  assert.deepEqual(outcome.result.different, []);
  assert.equal(outcome.result.onlyLive.length, 1);
  assert.equal(outcome.result.onlyLive[0].tool, 'list_issue_types');
  assert.deepEqual(outcome.result.onlySimulated, []);
});

test('an extra call with ids placed before the common calls does not shift their placeholders', async () => {
  const extra = [live(0, 'add_comment', { issueId: 'i-9', body: 'hello' }, { id: 'c-1', issueId: 'i-9', planId: 'zz' }), ...liveTrace()];
  const outcome = await differential(await save(simulatedTrace()), await save(extra));
  assert.equal(outcome.code, 1);
  assert.deepEqual(outcome.result.different, []);
  assert.deepEqual(outcome.result.onlySimulated, []);
  assert.deepEqual(outcome.result.onlyLive.map(entry => entry.tool), ['add_comment']);
  const reversed = await differential(await save(extra), await save(simulatedTrace()));
  assert.deepEqual(reversed.result.different, []);
  assert.deepEqual(reversed.result.onlyLive, []);
  assert.deepEqual(reversed.result.onlySimulated.map(entry => entry.tool), ['add_comment']);
});

// Pairing (AC-6): per tool, the longest common subsequence of the keys (tool + arguments with ids and times masked);
// equal keys of the subsequence pair in order, everything else is onlySimulated / onlyLive; paired calls are compared whole.
let compareTraces;
test.before(async () => { ({ compareTraces } = await import(pathToFileURL(SCRIPT).href)); });
const call = (tool, args, result) => ({ tool, arguments: args, result });
const poll = (id, status, extra = {}) => call('get_operation', { operationId: id }, { operationId: id, status, ...extra });
const renamed = (entries, rename) => JSON.parse(JSON.stringify(entries, (key, value) => (key === 'operationId' ? rename(value) : value)));
const pathsOf = difference => difference.paths.map(entry => entry.path);

test('an extra call of the same tool and the same key pairs by order: id and result differences are shown, the last live call is extra', async () => {
  const stale = live(0, 'get_operation', { operationId: 'op-stale' }, { operationId: 'op-stale', status: 'COMPLETED', result: { status: 'CHANGED', screenId: 999 } });
  const extra = liveTrace();
  extra.splice(3, 0, stale);
  const forward = await differential(await save(simulatedTrace()), await save(extra));
  assert.equal(forward.code, 1);
  assert.deepEqual(forward.result.onlySimulated, []);
  assert.equal(forward.result.onlyLive.length, 1);
  assert.equal(forward.result.onlyLive[0].tool, 'get_operation');
  // the simulated poll of eval-operation-001 pairs with the stale poll (first in order), so its id link to start_operation is broken
  assert.equal(forward.result.different.length, 1);
  assert.equal(forward.result.different[0].tool, 'get_operation');
  assert.deepEqual(pathsOf(forward.result.different[0]).slice(0, 2), ['arguments.operationId', 'result.operationId']);
  const reversed = await differential(await save(extra), await save(simulatedTrace()));
  assert.equal(reversed.result.onlySimulated.length, 1);
  assert.deepEqual(reversed.result.onlyLive, []);
  // the same call after the common one is simply an extra call
  const after = liveTrace();
  after.push(stale);
  const trailing = await differential(await save(simulatedTrace()), await save(after));
  assert.deepEqual(trailing.result.different, []);
  assert.deepEqual(trailing.result.onlyLive.map(entry => entry.tool), ['get_operation']);
});

test('an extra call of the same tool with another key before a common call is the only difference', async () => {
  const extra = liveTrace();
  extra.splice(1, 0, live(0, 'set_project_issue_types', { dryRun: true, project: 'BETA', issueTypes: ['Bug'] }, preview('stale-plan', 1)));
  const forward = await differential(await save(simulatedTrace()), await save(extra));
  assert.equal(forward.code, 1);
  assert.deepEqual(forward.result.different, []);
  assert.deepEqual(forward.result.onlySimulated, []);
  assert.deepEqual(forward.result.onlyLive.map(entry => entry.arguments.project), ['BETA']);
  const reversed = await differential(await save(extra), await save(simulatedTrace()));
  assert.deepEqual(reversed.result.different, []);
  assert.deepEqual(reversed.result.onlySimulated.map(entry => entry.arguments.project), ['BETA']);
});

test('R6: an extra poll of another operation among interleaved polls: by order, the last live poll is extra, shifted ids are shown', () => {
  const simulated = [poll('a', 'R'), poll('b', 'R'), poll('a', 'C'), poll('b', 'R'), poll('b', 'C')];
  const rename = entries => renamed(entries, id => `${id.toUpperCase()}1`);
  for (const position of [0, 1, 2, 3, 4, 5]) {
    const extra = rename(simulated);
    extra.splice(position, 0, poll('st', 'C'));
    const forward = compareTraces(simulated, extra);
    const reversed = compareTraces(extra, simulated);
    assert.equal(forward.onlySimulated.length, 0, `position ${position}`);
    assert.equal(forward.onlyLive.length, 1, `position ${position}`);
    assert.equal(reversed.onlySimulated.length, 1, `position ${position}`);
    assert.equal(reversed.onlyLive.length, 0, `position ${position}`);
    // the extra poll takes the place of a common one in the order: everything after it is shifted and visible, never hidden
    assert.equal(forward.different.length > 0, position < 5, `position ${position}`);
    assert.equal(reversed.different.length > 0, position < 5, `position ${position}`);
  }
});

test('R6: a stale first poll with a nested id in the result: pairs by order, the status and id differences are shown', () => {
  const simulated = [poll('a', 'R'), poll('a', 'R'), poll('a', 'C', { result: { screenId: 11 } })];
  const extra = [poll('st', 'C', { result: { screenId: 99 } }), poll('x', 'R'), poll('x', 'R'), poll('x', 'C', { result: { screenId: 42 } })];
  const outcome = compareTraces(simulated, extra);
  assert.equal(outcome.onlyLive.length, 1);
  assert.deepEqual(outcome.onlyLive[0].arguments, { operationId: '<id:3>' });
  assert.deepEqual(outcome.different.map(pathsOf), [
    ['result.status', 'result.result'],
    ['arguments.operationId', 'result.operationId'],
    ['arguments.operationId', 'result.operationId', 'result.status', 'result.result'],
  ]);
});

test('R6: each side has its own extra poll: pairs by order, the real status difference is shown with its path', () => {
  const simulated = [poll('ss', 'C'), poll('a', 'R'), poll('a', 'C')];
  const extra = [poll('x', 'R'), poll('x', 'C'), poll('ls', 'C')];
  const outcome = compareTraces(simulated, extra);
  assert.deepEqual(outcome.onlySimulated, []);
  assert.deepEqual(outcome.onlyLive, []);
  assert.deepEqual(outcome.different.map(pathsOf), [['result.status'], ['arguments.operationId', 'result.operationId', 'result.status']]);
});

test('R6: many polls of several operations with extra polls: no search limits, the surplus live polls are the extra calls', () => {
  for (const [count, operations, extras, step] of [[30, 1, 2, 10], [24, 2, 3, 5], [30, 3, 3, 5], [30, 2, 4, 5], [100, 1, 1, 0]]) {
    const simulated = Array.from({ length: count }, (_, index) => poll(`a${index % operations}`, index === count - 1 ? 'C' : 'R'));
    const extra = renamed(simulated, id => id.replace('a', 'Z'));
    for (let index = 0; index < extras; index += 1) extra.splice(index * step, 0, poll(`st${index}`, 'C'));
    const forward = compareTraces(simulated, extra);
    assert.equal(forward.onlySimulated.length, 0, `${count}/${operations}/${extras}`);
    assert.equal(forward.onlyLive.length, extras, `${count}/${operations}/${extras}`);
    const reversed = compareTraces(extra, simulated);
    assert.equal(reversed.onlySimulated.length, extras, `${count}/${operations}/${extras}`);
    assert.equal(reversed.onlyLive.length, 0, `${count}/${operations}/${extras}`);
  }
});

test('tie-break: the longest common subsequence of keys, then the earliest simulated calls, then the earliest live calls', () => {
  const set = name => call('set_x', { name }, { status: 'OK' });
  const names = outcome => [outcome.onlySimulated.map(entry => entry.arguments.name), outcome.onlyLive.map(entry => entry.arguments.name), outcome.different];
  // same set, another order: one call pairs, the other goes to both sides; the earlier simulated call is the one that pairs
  assert.deepEqual(names(compareTraces([set('A'), set('B')], [set('B'), set('A')])), [['B'], ['B'], []]);
  assert.deepEqual(names(compareTraces([set('B'), set('A')], [set('A'), set('B')])), [['A'], ['A'], []]);
  // the maximal ordered subset pairs: A, B (2) rather than C (1)
  assert.deepEqual(names(compareTraces([set('A'), set('B'), set('C')], [set('C'), set('A'), set('B')])), [['C'], ['C'], []]);
  // longest first, then the earliest simulated call: A (not B) pairs, the rest of both sides is extra
  assert.deepEqual(names(compareTraces([set('A'), set('A'), set('B')], [set('B'), set('A')])), [['A', 'B'], ['B'], []]);
  // equal keys pair in order: the first live call is paired, the second is extra
  const result = (name, status) => call('set_x', { name }, { status });
  const tied = compareTraces([result('A', 'OK')], [result('A', 'FAILED'), result('A', 'OK')]);
  assert.deepEqual(tied.different.map(entry => entry.paths), [[{ path: 'result.status', simulated: 'OK', live: 'FAILED' }]]);
  assert.deepEqual(tied.onlyLive.map(entry => entry.result.status), ['OK']);
});

test('R8: same-tool calls permuted, arguments and status differ: unpaired calls keep their status visible', async () => {
  const simulated = [
    offline(1, 'set_x', { name: 'A', issueId: 'i1' }, { id: 'r1', status: 'OK' }),
    offline(2, 'set_x', { name: 'B', issueId: 'i2' }, { id: 'r2', status: 'OK' }),
  ];
  const permuted = [
    live(1, 'set_x', { name: 'B', issueId: 'j2' }, { id: 's2', status: 'FAILED' }),
    live(2, 'set_x', { name: 'A', issueId: 'j1' }, { id: 's1', status: 'OK' }),
  ];
  const outcome = await differential(await save(simulated), await save(permuted));
  assert.equal(outcome.code, 1);
  assert.deepEqual(outcome.result.different, []);
  assert.deepEqual(outcome.result.onlySimulated.map(entry => [entry.arguments.name, entry.result.status]), [['B', 'OK']]);
  assert.deepEqual(outcome.result.onlyLive.map(entry => [entry.arguments.name, entry.result.status]), [['B', 'FAILED']]);
});

test('R8: same-tool calls permuted over different tools linked by ids: contract result, status difference not lost', () => {
  const simulated = [
    call('set_x', { name: 'A', issueId: 'i1' }, { id: 'r1', status: 'OK' }),
    call('set_x', { name: 'B', issueId: 'i2' }, { id: 'r2', status: 'OK' }),
    call('get_x', { id: 'r1' }, { id: 'r1', status: 'READ' }),
    call('get_x', { id: 'r2' }, { id: 'r2', status: 'READ' }),
  ];
  const permuted = [
    call('get_x', { id: 'q2' }, { id: 'q2', status: 'READ' }),
    call('get_x', { id: 'q1' }, { id: 'q1', status: 'READ' }),
    call('set_x', { name: 'B', issueId: 'j2' }, { id: 'q2', status: 'FAILED' }),
    call('set_x', { name: 'A', issueId: 'j1' }, { id: 'q1', status: 'OK' }),
  ];
  const outcome = compareTraces(simulated, permuted);
  // set_x: A pairs, B is extra on both sides; get_x: equal keys pair by order, the swapped ids make the pairs differ
  assert.deepEqual(outcome.onlySimulated.map(entry => [entry.tool, entry.arguments.name, entry.result.status]), [['set_x', 'B', 'OK']]);
  assert.deepEqual(outcome.onlyLive.map(entry => [entry.tool, entry.arguments.name, entry.result.status]), [['set_x', 'B', 'FAILED']]);
  assert.deepEqual(outcome.different.map(entry => [entry.tool, ...pathsOf(entry)]), [
    ['get_x', 'arguments.id', 'result.id'], ['get_x', 'arguments.id', 'result.id']]);
});

test('R8: calls that differ only by id have one key: they pair by order, id and result differences are shown, never hidden', () => {
  const preview = planId => call('preview', { dryRun: true }, { planId, status: 'WOULD_CHANGE' });
  const start = (planId, operationId, status = 'QUEUED') => call('start_operation', { planId }, { operationId, status });
  const simulated = [preview('p1'), preview('p2'), preview('p3'), start('p1', 'o1'), start('p2', 'o2'), start('p3', 'o3')];
  // rotation of the start calls without other changes: equal keys pair by order, the broken id links are different
  const rotated = [preview('L1'), preview('L2'), preview('L3'), start('L3', 'O3'), start('L1', 'O1'), start('L2', 'O2')];
  const rotation = compareTraces(simulated, rotated);
  assert.equal(rotation.equal, false);
  assert.deepEqual(rotation.onlySimulated, []);
  assert.deepEqual(rotation.onlyLive, []);
  assert.deepEqual(rotation.different.map(entry => [entry.tool, ...pathsOf(entry)]), [
    ['start_operation', 'arguments.planId'], ['start_operation', 'arguments.planId'], ['start_operation', 'arguments.planId']]);
  // a real status difference stays visible next to the id differences
  const failed = [preview('L1'), preview('L2'), preview('L3'), start('L3', 'O3'), start('L1', 'O1', 'FAILED'), start('L2', 'O2')];
  const withStatus = compareTraces(simulated, failed);
  assert.deepEqual(withStatus.different.map(pathsOf), [['arguments.planId'], ['arguments.planId', 'result.status'], ['arguments.planId']]);
  assert.deepEqual(withStatus.different[1].paths.find(entry => entry.path === 'result.status'), { path: 'result.status', simulated: 'QUEUED', live: 'FAILED' });
  // a missing call: the last of the key is the extra one
  const missing = compareTraces(simulated, rotated.slice(0, 5));
  assert.deepEqual(missing.onlyLive, []);
  assert.deepEqual(missing.onlySimulated.map(entry => entry.tool), ['start_operation']);
  assert.equal(missing.different.length, 2);
  // the same linked calls in the same order are equal
  assert.equal(compareTraces(simulated, [preview('L1'), preview('L2'), preview('L3'), start('L1', 'O1'), start('L2', 'O2'), start('L3', 'O3')]).equal, true);
});

test('an extra call in the simulated trace goes to onlySimulated', async () => {
  const outcome = await differential(await save([...simulatedTrace(), offline(8, 'list_issue_types', {}, [])]), await save(liveTrace()));
  assert.equal(outcome.code, 1);
  assert.equal(outcome.result.onlySimulated.length, 1);
  assert.equal(outcome.result.onlySimulated[0].tool, 'list_issue_types');
});

test('placeholders keep the link between a preview planId and the planId of start_operation; a broken link is a visible difference', async () => {
  const unlinked = liveTrace();
  unlinked[2].arguments = startArgs('a-different-plan');
  const outcome = await differential(await save(simulatedTrace()), await save(unlinked));
  assert.equal(outcome.code, 1);
  // the calls have the same key: they pair, the changed link shows as an arguments difference of start_operation
  assert.deepEqual(outcome.result.onlySimulated, []);
  assert.deepEqual(outcome.result.onlyLive, []);
  const start = outcome.result.different.find(entry => entry.tool === 'start_operation');
  assert.ok(start, 'start_operation is different');
  assert.deepEqual(start.paths[0], { path: 'arguments.arguments.planId', simulated: '<id:1>', live: '<id:2>' });
  const linked = await differential(await save(simulatedTrace()), await save(liveTrace()));
  assert.equal(linked.code, 0);
});

test('placeholders: paired calls are numbered first in simulated order, then the unpaired calls; one value is one placeholder', async () => {
  const extra = [live(9, 'extra', { ownerId: 'fresh-1' }, { planId: '9b1c-live-plan', other: 'x', ref: 'fresh-1', accountId: 'fresh-2' })];
  const outcome = await differential(await save(simulatedTrace()), await save([...liveTrace(), ...extra]));
  const [only] = outcome.result.onlyLive;
  // the paired calls take <id:1>..<id:4> (plan, operation, screen, custom field); the plan keeps its placeholder, new ids follow
  assert.equal(only.result.planId, '<id:1>');
  assert.equal(only.arguments.ownerId, '<id:5>');
  assert.equal(only.result.accountId, '<id:6>');
  assert.equal(only.result.other, 'x');
});

test('the same call repeated: the k-th call pairs with the k-th, so a swapped order is a difference', async () => {
  const first = { status: 'READ', page: 1 }, second = { status: 'READ', page: 2 };
  const sim = [offline(1, 'get_screen_contents', { screenId: 5 }, first), offline(2, 'get_screen_contents', { screenId: 5 }, second)];
  const swapped = [live(1, 'get_screen_contents', { screenId: 5 }, second), live(2, 'get_screen_contents', { screenId: 5 }, first)];
  const outcome = await differential(await save(sim), await save(swapped));
  assert.equal(outcome.code, 1);
  assert.equal(outcome.result.different.length, 2);
  assert.equal(outcome.result.different[0].paths[0].path, 'result.page');
});

test('arrays are compared by index and nested paths are reported', async () => {
  const sim = [offline(1, 'list_projects', {}, { projects: [{ key: 'A', issueTypes: ['Task', 'Bug'] }] })];
  const other = [live(1, 'list_projects', {}, { projects: [{ key: 'A', issueTypes: ['Task', 'Epic'] }] })];
  const outcome = await differential(await save(sim), await save(other));
  assert.deepEqual(outcome.result.different[0].paths,
    [{ path: 'result.projects[0].issueTypes[1]', simulated: 'Bug', live: 'Epic' }]);
});

test('isError defaults to false and a difference is reported at isError', async () => {
  const sim = [offline(1, 'get_operation', { operationId: 'a' }, { status: 'FAILED' })];
  const same = await differential(await save(sim), await save([live(1, 'get_operation', { operationId: 'b' }, { status: 'FAILED' })]));
  assert.equal(same.code, 0);
  const errored = await differential(await save(sim), await save([live(1, 'get_operation', { operationId: 'b' }, { status: 'FAILED' }, { isError: true })]));
  assert.equal(errored.code, 1);
  assert.deepEqual(errored.result.different[0].paths, [{ path: 'isError', simulated: false, live: true }]);
});

test('keys ending in Id and At, customfield_N strings and ISO date-times are normalized; other numbers are not', async () => {
  const sim = [offline(1, 'create_screen', { name: 'S', fieldConfigurationId: 71, screenId: 'customfield_10400', when: '2026-01-01T00:00:00Z' },
    { screen: { id: 9, expiresAt: 100, name: 'S', note: 'uses customfield_10400 and customfield_10500' }, count: 3 })];
  const same = [live(1, 'create_screen', { name: 'S', fieldConfigurationId: 500, screenId: 'customfield_77', when: '2027-05-05T05:05:05.5+02:00' },
    { screen: { id: 12, expiresAt: 999, name: 'S', note: 'uses customfield_77 and customfield_78' }, count: 3 })];
  assert.equal((await differential(await save(sim), await save(same))).code, 0);
  const count = structuredClone(same);
  count[0].result.count = 4;
  const outcome = await differential(await save(sim), await save(count));
  assert.deepEqual(outcome.result.different[0].paths, [{ path: 'result.count', simulated: 3, live: 4 }]);
});

test('run folders are accepted and --out writes the same JSON', async () => {
  const simulatedFolder = path.join(directory, 'sim-run');
  const liveFolder = path.join(directory, 'live-run');
  await mkdir(simulatedFolder); await mkdir(liveFolder);
  await writeFile(path.join(simulatedFolder, 'tool-trace.json'), JSON.stringify(simulatedTrace()));
  await writeFile(path.join(liveFolder, 'tool-trace.json'), JSON.stringify(liveTrace()));
  const out = path.join(directory, 'nested', 'result.json');
  const outcome = await differential(simulatedFolder, liveFolder, ['--out', out]);
  assert.equal(outcome.code, 0);
  assert.deepEqual(JSON.parse(await readFile(out, 'utf8')), outcome.result);
});

test('unknown trace format or a missing file: exit 2, nothing written', async () => {
  const good = await save(liveTrace());
  const out = path.join(directory, 'never.json');
  for (const bad of [await save({ not: 'a trace' }), await save([{ no: 'tool name' }]), await save(['text']),
    path.join(directory, 'missing.json'), directory]) {
    const outcome = await differential(good, bad, ['--out', out]);
    assert.equal(outcome.code, 2, bad);
    assert.equal(outcome.result, null);
  }
  await assert.rejects(readFile(out, 'utf8'), { code: 'ENOENT' });
});

test('the offline trace saved with the repository is equal to its own copy with every id changed', async () => {
  const saved = JSON.parse(await readFile(path.join(ROOT, 'evals/offline/fixtures/issuetypes-partial-result-run/tool-trace.json'), 'utf8'));
  const changed = JSON.parse(JSON.stringify(saved).replaceAll('eval-plan', 'other-plan').replaceAll('eval-operation-001', 'op-9')
    .replaceAll('cf09-partial-plan', 'another-plan'));
  const outcome = await differential(await save(saved), await save(changed));
  assert.equal(outcome.code, 0, outcome.stdout);
});
