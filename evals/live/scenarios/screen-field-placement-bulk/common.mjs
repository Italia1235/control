// LOCAL-021: shared description of the fixture (setup.mjs builds it, verify.mjs reads it back). Plain data and reads only.
export const OPERATION_KEY = {
  CREATE: 'admin.issue.operations.create', EDIT: 'admin.issue.operations.edit', VIEW: 'admin.issue.operations.view',
};
export const canonical = (id) => String(id).replace(/^customfield_/u, '');
export const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
export const short = (value) => JSON.stringify(value)?.slice(0, 600);
/** Deep equality that ignores the order of object keys (arrays stay ordered): wire JSON key order is not a contract here. */
export function sameData(a, b) {
  if (a === b) return true;
  if (a === null || b === null || typeof a !== 'object' || typeof b !== 'object' || Array.isArray(a) !== Array.isArray(b)) return false;
  const left = Object.keys(a);
  const right = Object.keys(b);
  if (left.length !== right.length) return false;
  return left.every((key) => Object.hasOwn(b, key) && sameData(a[key], b[key]));
}

const S = 'summary';
const D = 'description';

/**
 * The seven screens of one run. `initial` and `target` are the field order on the only tab; `target` is where the rule
 * "right after the anchor, and first where the anchor is absent" puts the field. `preview` / `applied` are the expected
 * statuses of the add_field_to_screens answer, `to` the expected destination in the preview.
 *   project a: anchor Y stands on every screen;  project b: the anchor is on none of them (fallback FIRST).
 *   control: a standalone screen, assigned to nobody, outside the plan.
 */
export const SCREENS = {
  aCreate: { project: 'a', operation: 'CREATE', initial: (X, Y) => [S, Y, D], target: (X, Y) => [S, Y, X, D],
    preview: 'WOULD_ADD', applied: 'ADDED', to: 'AFTER' },
  aEdit: { project: 'a', operation: 'EDIT', initial: (X, Y) => [S, Y, D, X], target: (X, Y) => [S, Y, X, D],
    preview: 'WOULD_MOVE', applied: 'MOVED', to: 'AFTER' },
  aView: { project: 'a', operation: 'VIEW', initial: (X, Y) => [S, Y, X, D], target: (X, Y) => [S, Y, X, D],
    preview: 'ALREADY_OK', applied: 'ALREADY_OK' },
  bCreate: { project: 'b', operation: 'CREATE', initial: () => [S, D], target: (X) => [X, S, D],
    preview: 'WOULD_ADD', applied: 'ADDED', to: 'FIRST' },
  bEdit: { project: 'b', operation: 'EDIT', initial: (X) => [S, X, D], target: (X) => [X, S, D],
    preview: 'WOULD_MOVE', applied: 'MOVED', to: 'FIRST' },
  bView: { project: 'b', operation: 'VIEW', initial: (X) => [X, S, D], target: (X) => [X, S, D],
    preview: 'ALREADY_OK', applied: 'ALREADY_OK' },
  control: { project: null, operation: null, initial: (X, Y) => [S, Y, D, X], target: (X, Y) => [S, Y, D, X] },
};
export const SCREEN_KEYS = Object.keys(SCREENS);
/** Screens whose layout must change; the plan may leave out the ones that already stand right. */
export const CHANGING = SCREEN_KEYS.filter((key) => SCREENS[key].to);

/**
 * Tabs of one screen as get_screen_contents reports them: real tab id and name, fields in position order with their
 * native positions. `order` / `orders` strip a layout down to the field order (what the rule is about).
 */
export async function readScreen(tool, screenId) {
  const read = await tool('get_screen_contents', { screenId });
  if (!Array.isArray(read?.tabs)) throw new Error(`get_screen_contents ${screenId}: ${JSON.stringify(read).slice(0, 300)}`);
  return read.tabs.map((tab) => ({ id: tab.id, name: tab.name,
    fields: tab.fields.map((field) => ({ fieldId: field.fieldId ?? field.id, position: field.position })) }));
}
export const order = (tab) => tab.fields.map((field) => field.fieldId);
export const orders = (tabs) => tabs.map((tab) => ({ id: tab.id, name: tab.name, fields: order(tab) }));

/**
 * Every screen of Jira outside `excludeIds`, as REST reports it: name, tabs (id, name) and the field ids of each tab in
 * Jira's order. Read twice (before setup mutates anything, and in verify) to prove that nothing foreign changed.
 */
export async function readForeignScreens(rest, excludeIds) {
  const all = await rest('GET', '/rest/api/2/screens');
  if (!Array.isArray(all)) throw new Error(`/rest/api/2/screens: ${short(all)}`);
  const foreign = all.filter((screen) => !excludeIds.includes(screen.id));
  const screens = {};
  for (let i = 0; i < foreign.length; i += 10) {
    await Promise.all(foreign.slice(i, i + 10).map(async (screen) => {
      const tabs = [];
      for (const tab of await rest('GET', `/rest/api/2/screens/${screen.id}/tabs`)) {
        const fields = await rest('GET', `/rest/api/2/screens/${screen.id}/tabs/${tab.id}/fields`);
        tabs.push({ id: tab.id, name: tab.name, fields: fields.map((field) => field.id) });
      }
      screens[screen.id] = { name: screen.name, tabs };
    }));
  }
  return { listed: all.map((screen) => screen.id), screens };
}

/**
 * What differs between two reads of the foreign screens: a screen that was there before and is gone, renamed or laid out
 * differently (a removed, added or reordered field, tab or tab name), and any foreign screen that now shows one of
 * `fieldIds`. Screens that appeared after `before` are only counted (Jira's own project template may create some).
 */
export function foreignChanges(before, now, fieldIds) {
  const changes = [];
  for (const [id, screen] of Object.entries(before)) {
    const current = now.screens[id];
    if (!current) changes.push(`${id} «${screen.name}»: экрана больше нет среди экранов вне набора`);
    else if (current.name !== screen.name) changes.push(`${id}: имя «${screen.name}» → «${current.name}»`);
    else if (!sameData(current.tabs, screen.tabs)) changes.push(`${id} «${screen.name}»: было ${short(screen.tabs)}, стало ${short(current.tabs)}`);
  }
  const touched = Object.entries(now.screens)
    .filter(([, screen]) => screen.tabs.some((tab) => tab.fields.some((field) => fieldIds.includes(field))))
    .map(([id, screen]) => `${id} «${screen.name}»`);
  return { changes, touched, appeared: Object.keys(now.screens).filter((id) => !(id in before)).length };
}

/** Issue Type Screen Scheme and, per issue type, the Screen Scheme and the CREATE/EDIT/VIEW screens of one project. */
export async function readProject(tool, project) {
  const read = await tool('get_project_screens', { project });
  if (!read?.scheme || !Array.isArray(read.issueTypes)) throw new Error(`get_project_screens ${project}: ${JSON.stringify(read).slice(0, 300)}`);
  return {
    scheme: { id: read.scheme.id, isDefault: read.scheme.isDefault, otherProjects: read.scheme.otherProjects },
    rows: read.issueTypes.map((type) => ({
      issueType: type.issueType.name,
      screenScheme: { id: type.screenScheme.id, isDefault: type.screenScheme.isDefault, otherProjects: type.screenScheme.otherProjects },
      screens: Object.fromEntries(Object.entries(OPERATION_KEY)
        .map(([operation, key]) => [operation, type.screenScheme.screens.find((screen) => screen.operation === key)?.id])),
    })),
  };
}
