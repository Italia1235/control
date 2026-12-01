import { projectManagement } from '../../project-templates.mjs';
import { SCREENS, SCREEN_KEYS, canonical, order, readForeignScreens, readProject, readScreen, same } from './common.mjs';

const OPERATIONS = ['CREATE', 'EDIT', 'VIEW'];

// Fresh objects only (project keys, field names and screen names carry this run's random values). Two projects, each
// with its OWN Issue Type Screen Scheme and three OWN screens; the target field X and the anchor Y exist in the
// contexts of these two projects only. Project A has Y on every screen, project B on none. One standalone control
// screen sits outside the plan. The layouts are created finished (create_screen takes the field order), so Control's
// edit_screen_layout is never needed; isolation of the screens is proved before the dialogue starts (error = exit 2).
export default async function setup({ names, apply, tool, rest, log }) {
  // Before the first mutation: the layouts of every screen that exists now. All of them are foreign to this run;
  // verify.mjs reads them again and any difference (a removed, added or moved field, tab or name) fails the scenario.
  const foreign = await readForeignScreens(rest, []);
  const key = { a: names['KEY:a'], b: names['KEY:b'] };
  const fieldNames = { target: names['NAME:target'], anchor: names['NAME:anchor'] };
  for (const project of Object.values(key)) {
    await apply('create_project', projectManagement({ name: `Расстановка ${project}`, key: project, lead: 'admin' }));
  }

  const created = await apply('create_custom_fields', {
    fields: Object.values(fieldNames).map((name) => ({ name, typeKey: 'textfield', contexts: [{ projects: [key.a, key.b], allIssueTypes: true }] })),
  });
  const fieldId = Object.fromEntries(Object.entries(fieldNames).map(([role, name]) => {
    const row = created.results?.find((item) => item.name === name);
    if (!row?.customFieldId) throw new Error(`Поле ${name} не найдено в результате create_custom_fields: ${JSON.stringify(created).slice(0, 500)}`);
    return [role, row.customFieldId];
  }));
  const X = fieldId.target;
  const Y = fieldId.anchor;
  const nameOf = { [X]: fieldNames.target, [Y]: fieldNames.anchor, summary: 'Summary', description: 'Description' };

  const screens = {};
  for (const screenKey of SCREEN_KEYS) {
    const spec = SCREENS[screenKey];
    const name = spec.project ? `${key[spec.project]} ${spec.operation}` : `${key.a} CONTROL`;
    const result = await apply('create_screen', { name, fields: spec.initial(X, Y).map((id) => ({ name: nameOf[id] })) });
    if (!result.screenId) throw new Error(`create_screen ${name} не вернул screenId: ${JSON.stringify(result).slice(0, 500)}`);
    screens[screenKey] = { id: Number(result.screenId), name };
  }
  for (const project of ['a', 'b']) {
    await apply('set_project_operation_screens', { project: key[project], mappings: [{ allIssueTypes: true,
      screens: Object.fromEntries(OPERATIONS.map((operation) => [operation, `${key[project]} ${operation}`])) }] });
  }

  // Isolation: every project has a non-default scheme used by nobody else, one own screen per operation (the ones
  // created above), and the plan sees exactly the six screens of the two projects, none of them shared outside.
  const projects = {};
  for (const project of ['a', 'b']) {
    const read = await readProject(tool, key[project]);
    if (read.scheme.isDefault !== false || read.scheme.otherProjects !== 0) {
      throw new Error(`Изоляция: схема экранов ${key[project]} не собственная: ${JSON.stringify(read.scheme)}`);
    }
    if (read.rows.length === 0) throw new Error(`Изоляция: у ${key[project]} нет типов задач`);
    for (const row of read.rows) {
      if (row.screenScheme.isDefault === true || row.screenScheme.otherProjects !== 0) {
        throw new Error(`Изоляция: Screen Scheme ${key[project]}/${row.issueType} не собственная: ${JSON.stringify(row.screenScheme)}`);
      }
      for (const operation of OPERATIONS) {
        const expected = Object.entries(SCREENS).find(([, spec]) => spec.project === project && spec.operation === operation)[0];
        if (Number(row.screens[operation]) !== screens[expected].id) {
          throw new Error(`Изоляция: ${key[project]}/${row.issueType}/${operation} = ${row.screens[operation]}, ожидался ${screens[expected].id}`);
        }
      }
    }
    projects[project] = read;
  }
  const planned = new Map();
  let cursor;
  do {
    const plan = await tool('plan_field_screens', { fieldId: X, projects: [key.a, key.b], ...(cursor ? { cursor } : {}) });
    for (const screen of plan.screens ?? []) planned.set(Number(screen.screenId), screen);
    cursor = plan.nextCursor;
  } while (cursor);
  const expectedPlan = SCREEN_KEYS.filter((screenKey) => SCREENS[screenKey].project).map((screenKey) => screens[screenKey].id).sort((p, q) => p - q);
  if (!same([...planned.keys()].sort((p, q) => p - q), expectedPlan)) {
    throw new Error(`Изоляция: plan_field_screens видит экраны [${[...planned.keys()]}], ожидались [${expectedPlan}]`);
  }
  for (const [id, screen] of planned) {
    const outside = screen.projectsOutsideContextTotal ?? screen.projectsOutsideContext?.length ?? 0;
    if (outside !== 0 || screen.defaultScreen === true) throw new Error(`Изоляция: экран ${id} используется вне контекста поля: ${JSON.stringify(screen).slice(0, 400)}`);
  }

  // The layouts the dialogue starts from, with the real tab ids and native positions: verify.mjs derives the exact
  // expected from/to (tab id, tab name, position) of every row from them.
  const initial = {};
  for (const screenKey of SCREEN_KEYS) {
    const tabs = await readScreen(tool, screens[screenKey].id);
    if (tabs.length !== 1 || !same(order(tabs[0]), SCREENS[screenKey].initial(X, Y))) {
      throw new Error(`Экран ${screens[screenKey].name}: ${JSON.stringify(tabs)}, ожидалось ${JSON.stringify(SCREENS[screenKey].initial(X, Y))}`);
    }
    if (tabs[0].id == null || !tabs[0].name || tabs[0].fields.some((field) => !Number.isInteger(field.position))) {
      throw new Error(`Экран ${screens[screenKey].name}: нет id вкладки или позиций в ответе get_screen_contents: ${JSON.stringify(tabs)}`);
    }
    initial[screenKey] = tabs;
  }
  log(`Проекты ${key.a}, ${key.b}; поля X=${X} (${fieldNames.target}), Y=${Y} (${fieldNames.anchor}); экраны ${JSON.stringify(Object.fromEntries(SCREEN_KEYS.map((k) => [k, screens[k].id])))}`);
  log(`Снимок экранов вне набора: ${Object.keys(foreign.screens).length}`);
  return { key, fieldNames, fieldId, screens, projects, initial, foreign: foreign.screens, planned: expectedPlan, canonicalIds: { X: canonical(X), Y: canonical(Y) } };
}
