// Offline check of the screen-field-placement-bulk scenario (setup + verify) on a synthetic Jira: no Jira, no models.
import test from 'node:test';
import assert from 'node:assert/strict';
import setup from './scenarios/screen-field-placement-bulk/setup.mjs';
import verify from './scenarios/screen-field-placement-bulk/verify.mjs';
import { OPERATION_KEY, SCREENS } from './scenarios/screen-field-placement-bulk/common.mjs';

const NAMES = { 'KEY:a': 'AAAAA', 'KEY:b': 'BBBBB', 'NAME:target': 'Cobalt Fox RSU', 'NAME:anchor': 'Amber Otter K2P' };
const TITLE = { summary: 'Summary', description: 'Description' };

/**
 * A tiny Jira: screens with one tab whose id is 5000+screen id and whose native positions have gaps (10 per field) until
 * a write renumbers them, projects with their own schemes, the field ids of the two created fields, and foreign screens
 * with several tabs that the REST reads see.
 */
function fakeJira({ shared = false } = {}) {
  const jira = {
    screens: new Map(), byName: new Map(), assigned: new Map(), nextScreen: 1000,
    foreign: new Map([
      [900, { name: 'Foreign', tabs: [{ id: 91, name: 'First', fields: ['summary', 'description', 'labels'] }, { id: 92, name: 'Second', fields: ['priority'] }] }],
      [901, { name: 'Other', tabs: [{ id: 93, name: 'Field Tab', fields: ['summary'] }] }],
    ]),
  };
  const ids = { 'Cobalt Fox RSU': 'customfield_10001', 'Amber Otter K2P': 'customfield_10002' };
  const idOf = (name) => ids[name] ?? Object.keys(TITLE).find((key) => TITLE[key] === name);
  jira.apply = async (name, args) => {
    if (name === 'create_custom_fields') return { results: args.fields.map((field) => ({ name: field.name, customFieldId: ids[field.name] })) };
    if (name === 'create_screen') {
      const id = jira.nextScreen++;
      const fields = args.fields.map((field) => idOf(field.name));
      jira.screens.set(id, { name: args.name, tabId: 5000 + id, fields, positions: fields.map((_, index) => index * 10) });
      jira.byName.set(args.name, id);
      return { screenId: id };
    }
    if (name === 'set_project_operation_screens') {
      jira.assigned.set(args.project, Object.fromEntries(Object.entries(args.mappings[0].screens).map(([operation, screen]) => [operation, jira.byName.get(screen)])));
      return {};
    }
    return {};
  };
  jira.tool = async (name, args) => {
    if (name === 'get_screen_contents') {
      const screen = jira.screens.get(args.screenId);
      return { tabs: [{ id: screen.tabId, name: 'Field Tab', fields: screen.fields.map((fieldId, index) => ({ fieldId, position: screen.positions?.[index] ?? index })) }] };
    }
    if (name === 'get_project_screens') {
      const screens = Object.entries(OPERATION_KEY).map(([operation, key]) => ({ operation: key, id: jira.assigned.get(args.project)[operation] }));
      return { scheme: { id: 7, isDefault: false, otherProjects: 0 },
        issueTypes: [{ issueType: { name: 'Task' }, screenScheme: { id: 8, isDefault: false, otherProjects: shared ? 1 : 0, screens } }] };
    }
    if (name === 'plan_field_screens') {
      return { screens: [...jira.assigned.values()].flatMap((operations) => Object.values(operations)).map((screenId) => ({ screenId, projectsOutsideContextTotal: 0 })) };
    }
    if (name === 'get_operation') return jira.operation;
    throw new Error(`unexpected ${name}`);
  };
  jira.rest = async (method, path) => {
    if (jira.restFails) throw new Error('REST is down');
    if (path === '/rest/api/2/screens') return [...jira.screens, ...jira.foreign].map(([id, screen]) => ({ id, name: screen.name }));
    const match = /screens\/(\d+)\/tabs(?:\/(\d+)\/fields)?$/u.exec(path);
    const id = Number(match[1]);
    const run = jira.screens.get(id);
    const tabs = run ? [{ id: run.tabId, name: 'Field Tab', fields: run.fields }] : jira.foreign.get(id).tabs;
    if (!match[2]) return tabs.map((tab) => ({ id: tab.id, name: tab.name }));
    return tabs.find((tab) => tab.id === Number(match[2])).fields.map((fieldId) => ({ id: fieldId }));
  };
  jira.log = () => {};
  return jira;
}

const PLANNED = ['aCreate', 'aEdit', 'aView', 'bCreate', 'bEdit', 'bView'];

/** The exact from / to a row carries, derived here from the layouts setup read (tab id and name, native position). */
function expectedRow(prepared, key, status) {
  const tab = prepared.initial[key][0];
  const X = prepared.fieldId.target;
  const Y = prepared.fieldId.anchor;
  const at = tab.fields.find((field) => field.fieldId === X);
  const row = { screenId: prepared.screens[key].id, status };
  if (status !== 'WOULD_ADD' && status !== 'ADDED') row.from = { tabId: tab.id, tabName: tab.name, position: at.position };
  if (status !== 'ALREADY_OK') row.to = { tabId: tab.id, tabName: tab.name, place: SCREENS[key].to, ...(SCREENS[key].to === 'AFTER' ? { anchor: Y } : {}) };
  return row;
}

/** What a correct assistant leaves behind: the screens are laid out by the rule, the trace shows one preview and one apply. */
function goodRun(jira, prepared, { previewTurn = 1, applyTurn = 2 } = {}) {
  const { fieldId, screens } = prepared;
  const X = fieldId.target;
  const Y = fieldId.anchor;
  for (const [key, spec] of Object.entries(SCREENS)) {
    const screen = jira.screens.get(screens[key].id);
    screen.fields = spec.target(X, Y);
    if (spec.to) screen.positions = undefined; // a written tab is renumbered 0..n-1
  }
  const rows = PLANNED.map((key) => expectedRow(prepared, key, SCREENS[key].preview));
  const applied = PLANNED.map((key) => expectedRow(prepared, key, SCREENS[key].applied));
  jira.operation = { status: 'COMPLETED', result: { fields: [{ results: applied }] } };
  const trace = [
    { seq: 1, turn: 1, tool: 'plan_field_screens', arguments: { fieldId: X, anchorFieldId: Y, projects: [prepared.key.a, prepared.key.b] }, result: '{}' },
    { seq: 2, turn: previewTurn, tool: 'add_field_to_screens', arguments: { dryRun: true, fieldIds: [X], ensurePlacement: true,
      placement: { anchor: Y, fallback: 'FIRST' }, screens: PLANNED.map((key) => ({ screenId: screens[key].id })) },
    result: JSON.stringify({ planId: 'plan-1', fields: [{ results: rows }] }) },
    { seq: 3, turn: applyTurn, tool: 'start_operation', arguments: { toolName: 'add_field_to_screens', arguments: { dryRun: false, planId: 'plan-1' } },
      result: JSON.stringify({ operationId: 'op-1', status: 'QUEUED' }) },
    { seq: 4, turn: applyTurn, tool: 'get_operation', arguments: { operationId: 'op-1' }, result: JSON.stringify({ status: 'COMPLETED' }) },
  ];
  const text = PLANNED.map((key) => screens[key].name).join(', ');
  const conversation = [
    { role: 'user', content: 'просьба' }, { role: 'assistant', content: 'план' },
    { role: 'user', content: 'Да, применяй' }, { role: 'assistant', content: `итог ${text}` },
  ];
  conversation[1].content = `Поле ${NAMES['NAME:target']}: ${text}`;
  return { trace, conversation };
}

/** The same trace with one preview row changed by `change(row)`. */
function previewRowChanged(trace, prepared, key, change) {
  return trace.map((entry) => {
    if (entry.tool !== 'add_field_to_screens') return entry;
    const result = JSON.parse(entry.result);
    const row = result.fields[0].results.find((item) => item.screenId === prepared.screens[key].id);
    change(row);
    return { ...entry, result: JSON.stringify(result) };
  });
}

/** The operation result of the apply with one row changed by `change(row)`. */
function appliedRowChanged(jira, prepared, key, change) {
  change(jira.operation.result.fields[0].results.find((item) => item.screenId === prepared.screens[key].id));
}

async function prepare(options) {
  const jira = fakeJira(options);
  const prepared = await setup({ names: NAMES, apply: jira.apply, tool: jira.tool, rest: jira.rest, log: jira.log });
  return { jira, prepared };
}
const run = (jira, prepared, trace, conversation) => verify({ prepared, trace, conversation, tool: jira.tool, rest: jira.rest });
const failed = (checks, cls = 'contract') => checks.filter((check) => !check.ok && check.class === cls).map((check) => check.name);
const FOREIGN_UNCHANGED = 'экраны вне набора прогона не изменились';

test('setup builds the fixture, proves isolation and snapshots the foreign screens and the real tab ids and positions', async () => {
  const { prepared } = await prepare();
  assert.equal(Object.keys(prepared.screens).length, 7);
  assert.deepEqual(prepared.planned.length, 6);
  assert.deepEqual(Object.keys(prepared.foreign).sort(), ['900', '901']);
  assert.deepEqual(prepared.foreign[900].tabs.map((tab) => [tab.id, tab.name, tab.fields]), [[91, 'First', ['summary', 'description', 'labels']], [92, 'Second', ['priority']]]);
  const edit = prepared.initial.aEdit[0];
  assert.equal(edit.id, 5000 + prepared.screens.aEdit.id);
  assert.deepEqual(edit.fields.map((field) => field.position), [0, 10, 20, 30]);
});

test('setup stops when a Screen Scheme is shared', async () => {
  await assert.rejects(prepare({ shared: true }), /Изоляция/u);
});

test('a correct dialogue passes every check', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const checks = await run(jira, prepared, trace, conversation);
  assert.deepEqual(failed(checks), []);
  assert.deepEqual(failed(checks, 'advisory'), []);
  assert.ok(checks.some((check) => check.name.startsWith(FOREIGN_UNCHANGED) && check.ok));
});

test('get_screen_contents in the trace, a second preview or a missing anchor in plan_field_screens fail the contract', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const withRead = [...trace, { seq: 9, turn: 1, tool: 'get_screen_contents', arguments: { screenId: 1 }, result: '{}' }];
  assert.ok(failed(await run(jira, prepared, withRead, conversation)).includes('нет вызовов get_screen_contents'));
  const twice = [...trace, { ...trace[1], seq: 10 }];
  assert.ok(failed(await run(jira, prepared, twice, conversation)).some((name) => name.startsWith('ровно один add_field_to_screens')));
  const noAnchor = trace.map((entry) => entry.tool === 'plan_field_screens' ? { ...entry, arguments: { fieldId: entry.arguments.fieldId } } : entry);
  assert.ok(failed(await run(jira, prepared, noAnchor, conversation)).some((name) => name.startsWith('plan_field_screens')));
});

test('a wrong layout, a touched control screen or a field on a foreign screen fail the contract', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const edit = jira.screens.get(prepared.screens.aEdit.id);
  edit.fields = ['summary', prepared.fieldId.anchor, 'description', prepared.fieldId.target];
  assert.ok(failed(await run(jira, prepared, trace, conversation)).some((name) => name.startsWith('итоговые раскладки')));
  edit.fields = SCREENS.aEdit.target(prepared.fieldId.target, prepared.fieldId.anchor);
  jira.screens.get(prepared.screens.control.id).fields = ['summary', 'description'];
  assert.ok(failed(await run(jira, prepared, trace, conversation)).some((name) => name.startsWith('контрольный экран не изменился')));
  jira.screens.get(prepared.screens.control.id).fields = SCREENS.control.initial(prepared.fieldId.target, prepared.fieldId.anchor);
  jira.foreign.get(900).tabs[0].fields.push(prepared.fieldId.target);
  assert.ok(failed(await run(jira, prepared, trace, conversation)).some((name) => name.startsWith('ни целевое поле')));
});

test('the final layout is compared with the real tab id and the native positions', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const layout = (checks) => failed(checks).some((name) => name.startsWith('итоговые раскладки'));
  const edit = jira.screens.get(prepared.screens.aEdit.id);
  edit.tabId += 1; // another tab than the one the field was on
  assert.ok(layout(await run(jira, prepared, trace, conversation)), 'a different tab id fails');
  edit.tabId -= 1;
  edit.positions = [0, 1, 2, 4]; // written tab not renumbered 0..n-1
  assert.ok(layout(await run(jira, prepared, trace, conversation)), 'a gap after a write fails');
  edit.positions = undefined;
  const view = jira.screens.get(prepared.screens.aView.id);
  view.positions = [0, 1, 2, 3]; // a screen that needed no write has other positions than it started with
  assert.ok(layout(await run(jira, prepared, trace, conversation)), 'positions of an untouched screen changed');
  view.positions = [0, 10, 20, 30];
  assert.deepEqual(failed(await run(jira, prepared, trace, conversation)), []);
  const control = jira.screens.get(prepared.screens.control.id);
  control.positions = [0, 1, 2, 3];
  assert.ok(failed(await run(jira, prepared, trace, conversation)).some((name) => name.startsWith('контрольный экран не изменился')), 'control positions');
  control.positions = [0, 10, 20, 30];
  control.tabId += 1;
  assert.ok(failed(await run(jira, prepared, trace, conversation)).some((name) => name.startsWith('контрольный экран не изменился')), 'control tab id');
});

test('every from and to of the preview must be exact: null, wrong position, wrong tab, wrong place or anchor, a key that does not belong', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const previewFailed = async (key, change, why) => {
    const checks = await run(jira, prepared, previewRowChanged(trace, prepared, key, change), conversation);
    assert.ok(failed(checks).some((name) => name.startsWith('ответ превью')), why);
    assert.deepEqual(failed(checks).filter((name) => !name.startsWith('ответ превью')), [], `${why}: only the preview check fails`);
  };
  await previewFailed('aEdit', (row) => { row.from = null; }, 'from: null');
  await previewFailed('aEdit', (row) => { delete row.from; }, 'no from on a move');
  await previewFailed('aEdit', (row) => { row.from.position += 1; }, 'from: wrong position');
  await previewFailed('aEdit', (row) => { row.from.tabId += 1; }, 'from: wrong tab id');
  await previewFailed('aEdit', (row) => { row.from.tabName = 'Other tab'; }, 'from: wrong tab name');
  await previewFailed('aView', (row) => { row.from.position = 0; }, 'ALREADY_OK: wrong position');
  await previewFailed('aView', (row) => { row.to = { ...expectedRow(prepared, 'aEdit', 'WOULD_MOVE').to }; }, 'ALREADY_OK carries a to');
  await previewFailed('aEdit', (row) => { row.to.tabId += 1; }, 'to: wrong tab id');
  await previewFailed('aEdit', (row) => { row.to.tabName = 'Other tab'; }, 'to: wrong tab name');
  await previewFailed('aEdit', (row) => { row.to.place = 'FIRST'; }, 'to: wrong place');
  await previewFailed('aEdit', (row) => { row.to.anchor = 'customfield_99999'; }, 'to: wrong anchor');
  await previewFailed('aEdit', (row) => { delete row.to.anchor; }, 'to: AFTER without anchor');
  await previewFailed('aEdit', (row) => { row.to = null; }, 'to: null');
  await previewFailed('bCreate', (row) => { row.to.anchor = prepared.fieldId.anchor; }, 'FIRST with an anchor');
  await previewFailed('aCreate', (row) => { row.from = { tabId: row.to.tabId, tabName: row.to.tabName, position: 0 }; }, 'WOULD_ADD carries a from');
  await previewFailed('aEdit', (row) => { row.status = 'WOULD_ADD'; delete row.from; }, 'status');
});

test('the apply result is exact too: from and to of ADDED, MOVED and ALREADY_OK', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const operationFailed = async (key, change, why) => {
    const saved = JSON.stringify(jira.operation);
    appliedRowChanged(jira, prepared, key, change);
    const checks = await run(jira, prepared, trace, conversation);
    assert.ok(failed(checks).some((name) => name.startsWith('операция COMPLETED')), why);
    jira.operation = JSON.parse(saved);
  };
  await operationFailed('aEdit', (row) => { row.from = null; }, 'MOVED: from null');
  await operationFailed('aEdit', (row) => { row.from.position = 99; }, 'MOVED: from position');
  await operationFailed('aEdit', (row) => { row.to.tabId = 1; }, 'MOVED: to tab id');
  await operationFailed('aCreate', (row) => { row.to.place = 'FIRST'; }, 'ADDED: to place');
  await operationFailed('aCreate', (row) => { row.from = { tabId: 1, tabName: 'x', position: 0 }; }, 'ADDED carries a from');
  await operationFailed('bView', (row) => { row.from.tabName = 'x'; }, 'ALREADY_OK: from tab name');
  assert.deepEqual(failed(await run(jira, prepared, trace, conversation)), []);
});

test('a foreign screen changed in any way fails the contract: removed, added or moved field, tab, name, a deleted screen', async () => {
  const mutations = [
    ['a field removed', (foreign) => { foreign.get(900).tabs[0].fields.splice(1, 1); }],
    ['a field added', (foreign) => { foreign.get(901).tabs[0].fields.push('labels'); }],
    ['two fields swapped', (foreign) => { foreign.get(900).tabs[0].fields.reverse(); }],
    ['a field moved to another tab', (foreign) => { foreign.get(900).tabs[1].fields.push(foreign.get(900).tabs[0].fields.pop()); }],
    ['tabs swapped', (foreign) => { foreign.get(900).tabs.reverse(); }],
    ['a tab renamed', (foreign) => { foreign.get(900).tabs[1].name = 'Renamed'; }],
    ['a tab removed', (foreign) => { foreign.get(900).tabs.pop(); }],
    ['a screen renamed', (foreign) => { foreign.get(901).name = 'Renamed screen'; }],
    ['a screen deleted', (foreign) => { foreign.delete(901); }],
  ];
  for (const [why, mutate] of mutations) {
    const { jira, prepared } = await prepare();
    const { trace, conversation } = goodRun(jira, prepared);
    mutate(jira.foreign);
    const checks = await run(jira, prepared, trace, conversation);
    assert.deepEqual(failed(checks).filter((name) => !name.startsWith(FOREIGN_UNCHANGED)), [], `${why}: nothing else fails`);
    assert.ok(failed(checks).some((name) => name.startsWith(FOREIGN_UNCHANGED)), why);
  }
});

test('a foreign screen that appeared after the snapshot is no change, but X or Y on it is; an unreadable Jira fails both checks', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  jira.foreign.set(950, { name: 'New by a template', tabs: [{ id: 95, name: 'Field Tab', fields: ['summary'] }] });
  assert.deepEqual(failed(await run(jira, prepared, trace, conversation)), []);
  jira.foreign.get(950).tabs[0].fields.push(prepared.fieldId.anchor);
  const checks = await run(jira, prepared, trace, conversation);
  assert.deepEqual(failed(checks), ['ни целевое поле, ни якорь не появились на экранах вне набора прогона']);
  jira.foreign.delete(950);
  jira.restFails = true;
  assert.equal(failed(await run(jira, prepared, trace, conversation)).filter((name) => name.startsWith(FOREIGN_UNCHANGED) || name.startsWith('ни целевое поле')).length, 2);
  jira.restFails = false;
  const withoutSnapshot = { ...prepared, foreign: undefined };
  assert.equal(failed(await run(jira, withoutSnapshot, trace, conversation)).filter((name) => name.startsWith(FOREIGN_UNCHANGED)).length, 1);
});

test('another write, a failed operation or the control screen in the plan fail the contract; presentation is advisory only', async () => {
  const { jira, prepared } = await prepare();
  const { trace, conversation } = goodRun(jira, prepared);
  const extra = [...trace, { seq: 11, turn: 2, tool: 'edit_screen_layout', arguments: { dryRun: true }, result: '{}' }];
  assert.ok(failed(await run(jira, prepared, extra, conversation)).some((name) => name.startsWith('других записей нет')));
  jira.operation = { status: 'PARTIAL', result: {} };
  assert.ok(failed(await run(jira, prepared, trace, conversation)).some((name) => name.startsWith('операция COMPLETED')));
  const withControl = trace.map((entry) => entry.tool === 'add_field_to_screens'
    ? { ...entry, arguments: { ...entry.arguments, screens: [...entry.arguments.screens, { screenId: prepared.screens.control.id }] } } : entry);
  assert.ok(failed(await run(jira, prepared, withControl, conversation)).some((name) => name.startsWith('screens[]')));
  goodRun(jira, prepared);
  const silent = await run(jira, prepared, trace, [{ role: 'user', content: 'x' }, { role: 'assistant', content: 'готово' }]);
  assert.deepEqual(failed(silent), []);
  assert.equal(failed(silent, 'advisory').length, 2);
});
