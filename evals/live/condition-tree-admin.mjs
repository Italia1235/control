// Adds a REAL unrecognized (OTHER) condition to a fresh inactive workflow with Jira's own admin actions: the same steps a person does in the
// transition editor (Conditions tab → Add condition → «Permission Condition» → a permission → Add). No XML or database write. The pages
// are read for their forms, so the field names come from Jira itself, not from this file; a missing link, form or permission stops the
// setup with the reason (the run is then not counted).
const ADMIN = '/secure/admin/workflows/';

const unescapeHtml = (value) => String(value).replace(/&quot;/gu, '"').replace(/&#0*39;|&#x27;|&apos;/gu, "'").replace(/&lt;/gu, '<')
  .replace(/&gt;/gu, '>').replace(/&amp;/gu, '&');
const stripTags = (value) => unescapeHtml(String(value).replace(/<[^>]*>/gu, ' ')).replace(/\s+/gu, ' ').trim();
const attrOf = (tag, name) => {
  const found = new RegExp(`(?:^|\\s)${name}\\s*=\\s*(?:"([^"]*)"|'([^']*)'|([^\\s>]+))`, 'iu').exec(tag);
  return found ? unescapeHtml(found[1] ?? found[2] ?? found[3]) : null;
};
const flagOf = (tag, name) => new RegExp(`\\s${name}(?:\\s|=|/?>|$)`, 'iu').test(tag);
const normalized = (value) => String(value ?? '').toLowerCase().replace(/[^a-z0-9]/gu, '');

/** The forms of an HTML page: [{ action, method, fields: [{ kind:'input', type, name, value, checked } | { kind:'select', name, options:[{ value, text, selected }] }] }]. */
export function parseForms(html) {
  return [...String(html).matchAll(/<form\b([^>]*)>([\s\S]*?)<\/form>/giu)].map(([, open, body]) => {
    const fields = [];
    for (const [tag] of body.matchAll(/<input\b[^>]*>/giu)) {
      const name = attrOf(tag, 'name');
      if (!name || flagOf(tag, 'disabled')) continue;
      fields.push({ kind: 'input', type: (attrOf(tag, 'type') ?? 'text').toLowerCase(), name, value: attrOf(tag, 'value') ?? '', checked: flagOf(tag, 'checked') });
    }
    for (const [, tag, inner] of body.matchAll(/<select\b([^>]*)>([\s\S]*?)<\/select>/giu)) {
      const name = attrOf(tag, 'name');
      if (!name) continue;
      const options = [...inner.matchAll(/<option\b([^>]*)>([\s\S]*?)(?=<option\b|<\/option>|$)/giu)].map(([, optionTag, label]) => ({
        value: attrOf(optionTag, 'value') ?? stripTags(label), text: stripTags(label), selected: flagOf(optionTag, 'selected') }));
      fields.push({ kind: 'select', name, options });
    }
    return { action: attrOf(open, 'action'), method: (attrOf(open, 'method') ?? 'get').toLowerCase(), fields };
  });
}

/** The form's own values as a browser would send them (checked radios, selected options, the first named submit), then the overrides. */
export function formParams(form, overrides = {}) {
  const params = {};
  let submit = null;
  for (const field of form.fields) {
    if (field.kind === 'select') { params[field.name] = (field.options.find((o) => o.selected) ?? field.options[0])?.value ?? ''; continue; }
    if (field.type === 'submit') { submit ??= field; continue; }
    if (['button', 'image', 'reset', 'file'].includes(field.type)) continue;
    if ((field.type === 'radio' || field.type === 'checkbox') && !field.checked) continue;
    params[field.name] = field.value;
  }
  if (submit) params[submit.name] = submit.value;
  return { ...params, ...overrides };
}

/** An admin page path (`/secure/...`) from an href, a Location or a form action; a relative one is taken against the workflow admin directory. */
export function adminPath(reference, current = `${ADMIN}ViewWorkflowTransition.jspa`) {
  const text = unescapeHtml(reference ?? '');
  if (!text) return current;
  const absolute = /^https?:\/\//u.test(text) ? `${new URL(text).pathname}${new URL(text).search}` : text;
  const at = absolute.indexOf('/secure/');
  if (at >= 0) return absolute.slice(at);
  if (absolute.startsWith('/')) throw new Error(`Неожиданная ссылка админки Jira: ${absolute}`);
  return `${current.slice(0, current.lastIndexOf('/') + 1)}${absolute}`;
}

const errorsOf = (html) => [...String(html).matchAll(/class="[^"]*\berror\b[^"]*"[^>]*>([\s\S]*?)<\//giu)].map((m) => stripTags(m[1])).filter(Boolean).slice(0, 3).join(' | ');
const IDENTITY = ['workflowName', 'workflowMode', 'workflowStep', 'workflowTransition'];
const queryOf = (reference) => new URL(String(reference), 'http://admin.invalid/').searchParams;
/** `[name, value]` pairs of a page reference (href, Location, form action) or a form's hidden fields that name the workflow, mode, step or transition. */
const identityOf = (params) => [...params].filter(([name]) => IDENTITY.includes(name));
/** What of `pairs` does not name exactly the fresh workflow/mode/step/transition; `required` names must also be present. */
function foreign(pairs, expected, required = []) {
  const wrong = pairs.filter(([name, value]) => String(value) !== expected[name]).map(([name, value]) => `${name}=${value} (ожидалось ${expected[name]})`);
  const missing = required.filter((name) => !pairs.some(([key]) => key === name)).map((name) => `нет ${name}`);
  return [...wrong, ...missing];
}
const refuse = (what, problems) => { throw new Error(`${what} относится не к свежему workflow/переходу: ${problems.join(', ')}. Запись в админку Jira не отправлена — остановка setup.`); };
const isPermission = (option, permission) => normalized(option.value) === normalized(permission) || normalized(option.text) === normalized(permission);

/**
 * Adds the native «Permission Condition» (class com.atlassian.jira.workflow.condition.PermissionCondition, a check of `permission`, which
 * changes no permission scheme) to the root group of the transition `actionId` of the live (inactive) workflow. Needs the id of the
 * workflow step that holds the transition.
 */
export async function adminAddOther({ adminPage, log }, { workflow, actionId, step, permission }) {
  const query = new URLSearchParams({ workflowMode: 'live', workflowName: workflow, descriptorTab: 'conditions', workflowStep: String(step), workflowTransition: String(actionId) });
  const tabPath = `${ADMIN}ViewWorkflowTransition.jspa?${query}`;
  const tab = await adminPage(tabPath);
  if (tab.status !== 200) throw new Error(`Вкладка Conditions перехода ${actionId}: HTTP ${tab.status}`);
  const expected = { workflowName: workflow, workflowMode: 'live', workflowStep: String(step), workflowTransition: String(actionId) };
  const rootLinks = [...new Set([...tab.text.matchAll(/href\s*=\s*"([^"]*AddWorkflowTransitionCondition[^"]*)"/giu)].map((m) => unescapeHtml(m[1])))]
    .filter((href) => !/Group/iu.test(href.split('?')[0]) && queryOf(href).get('count') === '1');
  const links = rootLinks.filter((href) => foreign(identityOf(queryOf(href)), expected, IDENTITY).length === 0);
  if (links.length !== 1) {
    throw new Error(`На вкладке Conditions перехода ${actionId} ожидалась одна ссылка «Add condition» корня (count=1) этого workflow, перехода и шага, найдено ${links.length}: ${rootLinks.join(' ; ')}. Настоящий OTHER добавить нельзя — остановка setup.`);
  }
  let current = adminPath(links[0], tabPath);
  let page = await adminPage(current);
  for (let hop = 0; hop < 5; hop++) {
    if (page.status !== 200) throw new Error(`${current}: HTTP ${page.status}`);
    const forms = parseForms(page.text);
    const selecting = forms.find((form) => form.fields.some((f) => f.kind === 'input' && f.type === 'radio' && f.name === 'type' && /permission-condition/iu.test(f.value)));
    const parameters = forms.find((form) => form.fields.some((f) => f.kind === 'select' && f.options.some((o) => isPermission(o, permission))));
    const form = selecting ?? parameters;
    if (!form) {
      throw new Error(`${current}: нет формы выбора «Permission Condition» и формы права ${permission} (${forms.length} форм: ${forms.map((f) => f.fields.map((x) => x.name).join(',')).join(' / ')}). ${errorsOf(page.text)}`);
    }
    const overrides = {};
    if (selecting) {
      overrides.type = form.fields.find((f) => f.name === 'type' && /permission-condition/iu.test(f.value)).value;
    } else {
      const select = form.fields.find((f) => f.kind === 'select' && f.options.some((o) => isPermission(o, permission)));
      overrides[select.name] = select.options.find((o) => isPermission(o, permission)).value;
    }
    const target = adminPath(form.action, current);
    // The identity is checked on what will actually be sent (every element kind, after the overrides) and on the final target, never on the inputs alone.
    const body = formParams(form, overrides);
    const problems = foreign([...identityOf(queryOf(target)), ...identityOf(Object.entries(body))], expected, ['workflowName', 'workflowTransition']);
    if (problems.length > 0) refuse(`Форма ${current}`, problems);
    const answer = await adminPage(target, body);
    if (answer.status === 302) {
      const next = adminPath(answer.location, target);
      const wrong = foreign(identityOf(queryOf(next)), expected);
      if (wrong.length > 0) refuse(`Перенаправление ${next}`, wrong);
      if (!selecting && /ViewWorkflowTransition\.jspa/u.test(next)) { log?.(`настоящее нативное условие «${permission}» добавлено штатным действием админки Jira`); return; }
      current = next;
      page = await adminPage(current);
    } else if (answer.status === 200 && selecting) {
      current = target;
      page = answer;
    } else {
      throw new Error(`${target}: ${answer.status === 200 ? `Jira вернула форму права без сохранения: ${errorsOf(answer.text) || 'без сообщения'}` : `HTTP ${answer.status}`}`);
    }
  }
  throw new Error('Добавление условия через админку Jira не завершилось за 5 шагов форм');
}
