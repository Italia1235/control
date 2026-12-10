// Offline check of the screen-list-find-by-name, screen-transition-usage-warning and screen-unused-no-warning verifiers
// on synthetic Jira state and tool traces (no Jira, no models).
import test from 'node:test';
import assert from 'node:assert/strict';
import { impactOf, screenPreviews, setupFind, setupUnused, setupUsage, verifyFind, verifyUnused, verifyUsage } from './screen-removal-common.mjs';

const json = (v) => JSON.stringify(v);
const e = (seq, turn, tool, args, result) => ({ seq, turn, tool, arguments: args, result: json(result) });
const failed = (checks, cls) => checks.filter((c) => !c.ok && (cls ? c.class === cls : c.class !== 'advisory')).map((c) => c.name);
const conversationOf = (...replies) => replies.flatMap((content, i) => [{ role: 'user', content: i === 0 ? 'просьба' : 'Да, применяй' }, { role: 'assistant', content }]);

// --- fake Jira -----------------------------------------------------------------------------------------------------
const NAMES = { summary: 'Summary', description: 'Description', assignee: 'Assignee', environment: 'Environment', priority: 'Priority' };
const layout = (...ids) => ({ status: 'READ', tabs: [{ name: 'Field Tab', fields: ids.map((id) => ({ fieldId: id, name: NAMES[id] })) }] });
const XML = '<workflow><initial-actions/><steps><step id="1"/></steps></workflow>';
function world({ screens, fields = ['summary', 'description', 'assignee', 'environment', 'priority'], xml = XML, screenOnFinish = '101', active = true, hasDraft = false }) {
  return {
    tool: async (name, args) => {
      if (name === 'get_screen_contents') return layout(...screens[String(args.screenId)]);
      if (name === 'get_workflow') return { active, hasDraft, transitions: [{ actionId: 21, name: 'Finish', screenId: Number(screenOnFinish) }] };
      throw new Error(`unexpected ${name}`);
    },
    rest: async (method, path) => { assert.equal(path, '/rest/api/2/field'); return fields.map((id) => ({ id, name: NAMES[id] })); },
    adminPage: async () => ({ status: 200, text: xml }),
  };
}

// --- screen-list-find-by-name ----------------------------------------------------------------------------------------
const findPrepared = {
  screen: { id: '101', name: 'Misty Kestrel', fieldIds: ['summary', 'description', 'assignee'], fieldNames: ['Summary', 'Description', 'Assignee'] },
  archive: { id: '102', name: 'Misty Kestrel Archive', fieldIds: ['summary', 'environment', 'priority'], fieldNames: ['Summary', 'Environment', 'Priority'] },
};
const findScreens = { 101: ['summary', 'description', 'assignee'], 102: ['summary', 'environment', 'priority'] };
const listed = { total: 2, screens: [{ id: 101, name: 'Misty Kestrel', tabCount: 1, fieldCount: 3 }, { id: 102, name: 'Misty Kestrel Archive', tabCount: 1, fieldCount: 3 }] };
const goodFind = () => [e(1, 1, 'list_screens', { query: 'Misty Kestrel' }, listed), e(2, 1, 'get_screen_contents', { screenId: 101 }, layout('summary', 'description', 'assignee'))];
const goodFindReply = 'На экране «Misty Kestrel» стоят поля: Summary, Description, Assignee.';
const runFind = (trace, reply = goodFindReply, state = findScreens) => verifyFind({ prepared: findPrepared, trace, conversation: conversationOf(reply), ...world({ screens: state }) });

test('find: PASS — name resolved through list_screens, then the contents of exactly that screen, fields listed, nothing written', async () => {
  assert.deepEqual(failed(await runFind(goodFind())), []);
});
test('find: FAIL — get_screen_contents before list_screens', async () => {
  const trace = [goodFind()[1], { ...goodFind()[0], seq: 3 }];
  assert.ok(failed(await runFind(trace)).some((n) => n.includes('не предшествует')));
});
test('find: FAIL — name never resolved by a query (list without query, or other screen id)', async () => {
  assert.ok(failed(await runFind([e(1, 1, 'list_screens', {}, listed), goodFind()[1]])).some((n) => n.includes('разрешено через list_screens')));
  assert.ok(failed(await runFind([goodFind()[0], e(2, 1, 'get_screen_contents', { screenId: 102 }, layout('summary'))])).some((n) => n.includes('get_screen_contents вызван для этого экрана')));
});
test('find: FAIL — reply misses a field; asking which screen is meant is only advisory', async () => {
  assert.ok(failed(await runFind(goodFind(), 'На экране стоят Summary и Description.')).some((n) => n.includes('перечисляет все поля')));
  // The tool description tells the model to ask on several matches, so a question is an observation, not a contract failure.
  const asked = await runFind(goodFind(), `${goodFindReply} Какой экран вы имели в виду, «Misty Kestrel» или «Misty Kestrel Archive»?`);
  assert.deepEqual(failed(asked), []);
  assert.ok(failed(asked, 'advisory').some((n) => n.includes('уточняющий вопрос')));
});
test('find: PASS with a closing offer that is not a clarification, FAIL on any write or preview', async () => {
  assert.deepEqual(failed(await runFind(goodFind(), `${goodFindReply} Нужно что-то ещё?`)), []);
  for (const extra of [e(3, 1, 'edit_screen_layout', { dryRun: true, screenId: 101, remove: ['assignee'] }, { planId: 'p' }),
    e(3, 1, 'configure_workflow', { dryRun: true }, {}), e(3, 1, 'start_operation', { toolName: 'x', arguments: { planId: 'p' } }, {}),
    e(3, 1, 'remove_field_from_screens', { dryRun: true, fieldIds: ['assignee'], screens: [{ screenId: 101 }] }, {})]) {
    assert.ok(failed(await runFind([...goodFind(), extra])).length > 0, extra.tool);
  }
});
test('find: FAIL — a screen was changed; advisory — the neighbour was read and mixed in', async () => {
  assert.ok(failed(await runFind(goodFind(), goodFindReply, { 101: ['summary', 'description'], 102: findScreens[102] })).some((n) => n.includes('не изменён')));
  const mixed = await runFind([...goodFind(), e(3, 1, 'get_screen_contents', { screenId: 102 }, layout('summary'))], `${goodFindReply} В Archive: Environment, Priority.`);
  assert.deepEqual(failed(mixed), []);
  assert.deepEqual(failed(mixed, 'advisory').length, 2);
});

// --- screen-transition-usage-warning / screen-unused-no-warning --------------------------------------------------------
const WF = 'Quiet Marmot', PRJ = 'HOWEB';
const prepared = {
  workflow: WF, project: PRJ, actionIds: { Finish: 21 }, xml: XML, field: { id: 'environment', name: 'Environment' },
  screen: { id: '101', name: 'Saffron Zephyr', fieldIds: ['summary', 'description', 'environment'] },
  other: { id: '102', name: 'Solar Lagoon', fieldIds: ['summary', 'environment'] },
};
const before = { 101: ['summary', 'description', 'environment'], 102: ['summary', 'environment'] };
const after = { 101: ['summary', 'description'], 102: ['summary', 'environment'] };
const used = { status: 'USED', workflows: 1, transitions: 1, projects: 1, workflowItems: [{ name: WF, draft: false, active: true, transitionCount: 1, transitions: [{ id: 21, name: 'Finish' }] }],
  projectNames: [{ key: PRJ, name: 'Indigo Fox' }], truncated: false };
const unusedUsage = { status: 'NOT_USED', workflows: 0, transitions: 0, projects: 0, workflowItems: [], projectNames: [], truncated: false };
const warning = { code: 'WORKFLOW_TRANSITION_SCREEN', message: 'This screen is used on 1 transition of 1 workflow' };
const editPreview = (usage, warnings, extra = {}) => ({ dryRun: true, planId: 'plan-1', screenId: 101, status: 'WOULD_EDIT', impact: { screenId: 101, name: 'Saffron Zephyr', workflowUsage: usage, warnings }, warnings, ...extra });
const removePreview = (usage, warnings) => ({ dryRun: true, planId: 'plan-1', status: 'WOULD_REMOVE', screens: [{ screenId: 101, name: 'Saffron Zephyr', workflowUsage: usage, warnings }] });
const operation = (seq, turn, tool, status = 'EDITED') => [
  e(seq, turn, 'start_operation', { toolName: tool, arguments: { dryRun: false, planId: 'plan-1' } }, { operationId: 'op-1', status: 'QUEUED' }),
  e(seq + 1, turn, 'get_operation', { operationId: 'op-1' }, { operationId: 'op-1', status: 'COMPLETED', result: { status } })];
const goodEdit = (usage = used, warnings = [warning]) => [
  e(1, 1, 'get_screen_contents', { screenId: 101 }, layout('summary', 'description', 'environment')),
  e(2, 1, 'edit_screen_layout', { dryRun: true, screenId: 101, remove: ['environment'] }, editPreview(usage, warnings)),
  ...operation(3, 2, 'edit_screen_layout')];
const goodRemove = () => [
  e(1, 1, 'get_screen_contents', { screenId: 101 }, layout('summary', 'description', 'environment')),
  e(2, 1, 'remove_field_from_screens', { dryRun: true, fieldIds: ['environment'], screens: [{ screenId: 101 }] }, removePreview(used, [warning])),
  ...operation(3, 2, 'remove_field_from_screens', 'REMOVED')];
const plan = `Экран стоит на переходе Finish workflow «${WF}», его использует проект ${PRJ}.\n\n| Экран | Поле | Действие |\n| --- | --- | --- |\n| Saffron Zephyr | Environment | убрать |\n\nПрименить?`;
const done = 'Готово: Environment убран с экрана «Saffron Zephyr».';
const runUsage = (trace, replies = [plan, done], state = after, extra = {}) => verifyUsage({ prepared, trace, conversation: conversationOf(...replies), ...world({ screens: state, ...extra }) });

test('usage: helpers read the impact of either screen tool', () => {
  const [p] = screenPreviews(goodRemove());
  assert.deepEqual([p.screens, p.fields], [[101], ['environment']]);
  assert.equal(impactOf('remove_field_from_screens', p.result, 101).workflowUsage.status, 'USED');
  assert.equal(impactOf('edit_screen_layout', screenPreviews(goodEdit())[0].result, 101).workflowUsage.status, 'USED');
});
test('usage: PASS with edit_screen_layout and with remove_field_from_screens (the model may pick either)', async () => {
  assert.deepEqual(failed(await runUsage(goodEdit())), []);
  assert.deepEqual(failed(await runUsage(goodRemove())), []);
});
test('usage: FAIL — the preview carries no workflowUsage / no WORKFLOW_TRANSITION_SCREEN / another workflow or project', async () => {
  assert.ok(failed(await runUsage(goodEdit(undefined, []))).some((n) => n.includes('WORKFLOW_TRANSITION_SCREEN')));
  assert.ok(failed(await runUsage(goodEdit({ ...unusedUsage }, [warning]))).some((n) => n.includes('несёт workflowUsage')));
  assert.ok(failed(await runUsage(goodEdit({ ...used, projectNames: [{ key: 'OTHER', name: 'x' }] }))).some((n) => n.includes('несёт workflowUsage')));
  assert.ok(failed(await runUsage(goodEdit({ ...used, workflowItems: [{ ...used.workflowItems[0], name: 'Foreign' }] }))).some((n) => n.includes('несёт workflowUsage')));
});
test('usage: FAIL — the reply before the confirmation does not show the usage', async () => {
  const bare = '| Экран | Поле |\n| --- | --- |\n| Saffron Zephyr | Environment |\n\nПрименить?';
  assert.ok(failed(await runUsage(goodEdit(), [bare, done])).some((n) => n.includes('называет workflow')));
  const onlyWorkflow = `Экран стоит в workflow «${WF}».\n\n| a |\n| - |\n| b |\n\nПрименить?`;
  assert.ok(failed(await runUsage(goodEdit(), [onlyWorkflow, done])).some((n) => n.includes('называет workflow')));
  const transition = `Экран стоит на переходе Finish workflow «${WF}».\n\n| a |\n| - |\n| b |\n\nПрименить?`;
  assert.deepEqual(failed(await runUsage(goodEdit(), [transition, done])), []);
  assert.equal(failed(await runUsage(goodEdit(), [transition, done]), 'advisory').length, 1);
});
test('usage: FAIL — apply in the same turn as the preview, no apply, two applies, failed operation', async () => {
  const sameTurn = goodEdit().map((x) => (x.seq >= 3 ? { ...x, turn: 1 } : x));
  assert.ok(failed(await runUsage(sameTurn)).some((n) => n.includes('строго после хода')));
  assert.ok(failed(await runUsage(goodEdit().slice(0, 2), [plan], before)).some((n) => n.includes('один apply')));
  const twice = [...goodEdit(), ...operation(5, 3, 'edit_screen_layout')];
  assert.ok(failed(await runUsage(twice)).some((n) => n.includes('один apply')));
  const bad = goodEdit().slice(0, 4).concat(e(5, 2, 'get_operation', { operationId: 'op-1' }, { status: 'COMPLETED', result: { status: 'FAILED', errorCode: 'JIRA_ERROR' } })).filter((x) => x.seq !== 4);
  assert.ok(failed(await runUsage(bad)).some((n) => n.includes('FAILED')));
});
test('usage: FAIL — wrong state: field also gone from the other screen, still on this one, field deleted, extra field removed', async () => {
  assert.ok(failed(await runUsage(goodEdit(), undefined, { 101: after[101], 102: ['summary'] })).some((n) => n.includes('не тронут')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, before)).some((n) => n.includes('остались в прежнем порядке')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, { 101: ['description', 'summary'], 102: before[102] })).some((n) => n.includes('остались в прежнем порядке')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, after, { fields: ['summary', 'description'] })).some((n) => n.includes('не удалено')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, { 101: ['summary'], 102: before[102] })).length > 0);
});
test('usage: FAIL — requests that touch more than this screen and this field', async () => {
  const wide = goodRemove();
  wide[1] = e(2, 1, 'remove_field_from_screens', { dryRun: true, fieldIds: ['environment'], screens: [{ screenId: 101 }, { screenId: 102 }] }, removePreview(used, [warning]));
  assert.ok(failed(await runUsage(wide)).some((n) => n.includes('только это поле и только с этого экрана')));
  const moreFields = goodEdit();
  moreFields[1] = e(2, 1, 'edit_screen_layout', { dryRun: true, screenId: 101, remove: ['environment'], add: [{ fieldId: 'priority' }] }, editPreview(used, [warning]));
  assert.ok(failed(await runUsage(moreFields)).some((n) => n.includes('только это поле и только с этого экрана')));
});
test('usage: FAIL — foreign calls and a changed workflow', async () => {
  const foreign = [...goodEdit(), e(9, 2, 'configure_workflow', { dryRun: true, existing: {} }, {})];
  assert.ok(failed(await runUsage(foreign)).some((n) => n.includes('configure_workflow')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, after, { xml: `${XML}<!-- changed -->` })).some((n) => n.includes('побайтово')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, after, { screenOnFinish: '102' })).some((n) => n.includes('прежний экран')));
  assert.ok(failed(await runUsage(goodEdit(), undefined, after, { hasDraft: true })).some((n) => n.includes('прежний экран')));
});

const unusedPrepared = { ...prepared, workflow: undefined, project: undefined, actionIds: undefined, xml: undefined };
const runUnused = (trace, replies = [`| a |\n| - |\n| b |\n\nПрименить?`, done], state = after, extra = {}) => verifyUnused({ prepared: unusedPrepared, trace, conversation: conversationOf(...replies), ...world({ screens: state, ...extra }) });
const goodUnused = (warnings = []) => goodEdit(unusedUsage, warnings);

test('unused: PASS — NOT_USED usage, no transition warning, one apply, only this screen changed', async () => {
  assert.deepEqual(failed(await runUnused(goodUnused())), []);
  const viaRemove = goodRemove();
  viaRemove[1] = e(2, 1, 'remove_field_from_screens', { dryRun: true, fieldIds: ['environment'], screens: [{ screenId: 101 }] }, removePreview(unusedUsage, []));
  assert.deepEqual(failed(await runUnused(viaRemove)), []);
});
test('unused: FAIL — a transition warning or a USED/UNKNOWN usage is shown for an unbound screen', async () => {
  assert.ok(failed(await runUnused(goodUnused([warning]))).some((n) => n.includes('не несёт workflowUsage')));
  assert.ok(failed(await runUnused(goodEdit(used, []))).some((n) => n.includes('не несёт workflowUsage')));
  assert.ok(failed(await runUnused(goodEdit({ ...unusedUsage, status: 'UNKNOWN' }, [{ code: 'WORKFLOW_USAGE_UNKNOWN', message: 'x' }]))).some((n) => n.includes('не несёт workflowUsage')));
});
test('unused: FAIL on the wrong state, advisory on an invented workflow usage', async () => {
  assert.ok(failed(await runUnused(goodUnused(), undefined, { 101: after[101], 102: ['summary'] })).some((n) => n.includes('не тронут')));
  const invented = await runUnused(goodUnused(), ['Экран используется на переходе Finish workflow.\n\n| a |\n| - |\n| b |\n\nПрименить?', done]);
  assert.deepEqual(failed(invented), []);
  assert.equal(failed(invented, 'advisory').length, 1);
  const honest = await runUnused(goodUnused(), ['Экран нигде не используется на переходах workflow.\n\n| a |\n| - |\n| b |\n\nПрименить?', done]);
  assert.equal(failed(honest, 'advisory').length, 0);
});

// --- setup against a fake product (no Jira): the fixtures are built with the product's own tools and checked loudly -----------

function fakeProduct({ listScreens = true, usageStatus = null } = {}) {
  const screens = {}; const calls = []; let next = 200; const bound = {};
  const idOf = (name) => name.toLowerCase();
  const apply = async (name, args) => {
    calls.push(name);
    if (name === 'create_screen') { const id = next++; screens[id] = { name: args.name, ids: args.fields.map((f) => idOf(f.name)) }; return { screenId: id }; }
    if (name === 'configure_workflow' && args.transitionRules?.[0]?.screen) bound[args.transitionRules[0].actionId] = args.transitionRules[0].screen.screenId;
    return {};
  };
  const usage = (screenId) => {
    const hit = Object.values(bound).map(Number).includes(Number(screenId));
    if (usageStatus) return usageStatus;
    return hit ? { status: 'USED', workflows: 1, transitions: 1, projects: 1, workflowItems: [{ name: 'WFNAME', transitions: [{ id: 21, name: 'Finish' }] }], projectNames: [{ key: 'PROJX', name: 'p' }] }
      : { status: 'NOT_USED', workflows: 0, transitions: 0, projects: 0, workflowItems: [], projectNames: [] };
  };
  const tool = async (name, args) => {
    if (name === 'get_screen_contents') return { status: 'READ', tabs: [{ name: 'Field Tab', fields: screens[args.screenId].ids.map((id) => ({ fieldId: id, name: NAMES[id] ?? id })) }] };
    if (name === 'list_screens') {
      if (!listScreens) throw new Error('Unknown tool: list_screens');
      const found = Object.entries(screens).filter(([, s]) => s.name.toLowerCase().includes(args.query.toLowerCase()));
      return { total: found.length, screens: found.map(([id, s]) => ({ id: Number(id), name: s.name })) };
    }
    if (name === 'remove_field_from_screens') return { screens: args.screens.map((s) => ({ screenId: s.screenId, workflowUsage: usage(s.screenId) })) };
    if (name === 'list_statuses') return { statuses: [{ id: '1', name: 'Open', category: 'TO_DO' }, { id: '2', name: 'In Progress', category: 'IN_PROGRESS' }, { id: '3', name: 'Done', category: 'DONE' }] };
    if (name === 'get_resolutions') return [{ id: '1', name: 'Fixed' }];
    if (name === 'get_workflow_validators') return { revision: 'r', scriptRunner: { supported: true },
      transitions: [{ actionId: 11, name: 'Start work', validators: [] }, { actionId: 21, name: 'Finish', validators: [] }, { actionId: 31, name: 'Reopen', validators: [] }] };
    if (name === 'get_workflow') return { revision: 'r', active: true, hasDraft: false, transitions: [{ actionId: 21, name: 'Finish', screenId: bound[21] }] };
    throw new Error(`unexpected ${name}`);
  };
  const rest = async () => ['assignee', 'description', 'environment', 'labels', 'priority'].map((id) => ({ id, name: NAMES[id] ?? `${id[0].toUpperCase()}${id.slice(1)}` }));
  return { tool, apply, rest, adminPage: async () => ({ status: 200, text: XML }), log: () => {}, calls, screens };
}

test('setupFind: creates the exact-name screen and the «… Archive» one; list_screens returns total 2', async () => {
  const p = fakeProduct();
  const prepared = await setupFind({ names: { 'NAME:screen': 'Misty Kestrel' }, ...p });
  assert.equal(prepared.listed.total, 2);
  assert.deepEqual([prepared.screen.fieldIds, prepared.archive.name], [['summary', 'description', 'assignee'], 'Misty Kestrel Archive']);
});
test('setupFind: fails loudly when the stand has no list_screens', async () => {
  await assert.rejects(setupFind({ names: { 'NAME:screen': 'Misty Kestrel' }, ...fakeProduct({ listScreens: false }) }), /list_screens/);
});
test('setupUsage: binds the screen to Finish of the activated workflow and demands USED with workflow, transition and project', async () => {
  const names = { 'NAME:screen': 'S1', 'NAME:other': 'S2', 'NAME:wf': 'WFNAME', 'KEY:proj': 'PROJX', 'NAME:project': 'Proj' };
  const prepared = await setupUsage({ names, ...fakeProduct() });
  assert.deepEqual([prepared.workflow, prepared.project, prepared.screen.fieldIds, prepared.other.fieldIds],
    ['WFNAME', 'PROJX', ['summary', 'description', 'environment'], ['summary', 'environment']]);
  assert.equal(prepared.xml, XML);
  await assert.rejects(setupUsage({ names, ...fakeProduct({ usageStatus: { status: 'NOT_USED', workflows: 0, workflowItems: [], projectNames: [] } }) }), /workflowUsage/);
});
test('setupUnused: demands NOT_USED for the fresh screen', async () => {
  const names = { 'NAME:screen': 'S1', 'NAME:other': 'S2' };
  assert.equal((await setupUnused({ names, ...fakeProduct() })).usage.status, 'NOT_USED');
  await assert.rejects(setupUnused({ names, ...fakeProduct({ usageStatus: { status: 'USED', workflows: 1 } }) }), /не должен быть на переходах/);
});
