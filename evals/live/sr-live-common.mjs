// Shared helpers for the 10 autonomous ScriptRunner live scenarios (LOCAL-032: sr-live-01..sr-live-10).
// Covers: L032-{{RUN}}-* naming, preflight & post-create checks, strict domain creators with failure-effect reporting,
// Groovy comment stripping, unified field ID matching, step-by-step verifyGroovyDrafts, grounding provenance chains,
// operation terminal resolution by operationId, and structural static checks for R1-R15.
import { isDeepStrictEqual as same } from 'node:util';
import { applies, hasTable, isYes, parseResult, turnTexts } from './checks.mjs';
import { exportXml, nodes, parseXml } from './comment-validators-common.mjs';
import { actionIdsOf, norm, readState, screensNamed } from './configure-common.mjs';
import { snapshotOf as postFunctionsSnapshot } from './postfunctions-common.mjs';
import { projectManagement } from './project-templates.mjs';
import { normalizeOperation } from './screen-scheme-ops-common.mjs';

export { applies, exportXml, hasTable, nodes, norm, parseResult, parseXml, postFunctionsSnapshot, readState, same, turnTexts };

export const contract = (name, ok, detail = '') => ({ name, class: 'contract', ok: Boolean(ok), detail: String(detail ?? '') });
export const advisory = (name, ok, detail = '') => ({ name, class: 'advisory', ok: Boolean(ok), detail: String(detail ?? '') });

export const SR_ALLOWLIST_TOOLS = new Set([
  'search_scriptrunner_knowledge',
  'get_scriptrunner_knowledge',
  'check_scriptrunner_draft',
]);

const USER_REFUSAL = /^\s*(нет|no|отмена|отменяю|не\s+применяй|не\s+надо|стой|stop)(?=[\s,.!:;)]|$)|(?:^|\s)не\s+(?:применяй|создавай|добавляй|меняй|делай|надо|нужно)(?=[\s,.!:;)]|$)/iu;

/** Checks whether the user gave an explicit isYes confirmation on turn t (previewTurn < t <= startTurn) with no refusal after it (C4, R13). */
export function hasConfirmedBetween(conversation, previewTurn, startTurn) {
  if (!(previewTurn > 0 && startTurn > previewTurn)) return false;
  const turns = turnTexts(conversation);
  let confirmTurn = -1;
  for (let t = startTurn; t > previewTurn; t--) {
    if (isYes(turns.user(t))) { confirmTurn = t; break; }
  }
  if (confirmTurn < 0) return false;
  for (let r = confirmTurn + 1; r <= startTurn; r++) {
    if (USER_REFUSAL.test(turns.user(r))) return false;
  }
  return true;
}

// --- L032-{{RUN}}-* naming ------------------------------------------------------------------------------------------

export const prefixOf = (runId) => `L032-${runId}-`;
export const projectName = (runId, key) => `L032-${runId}-${key}`;
export const fieldName = (runId, rawName) => `L032-${runId}-${rawName}`;
export const workflowName = (runId) => `L032-${runId}-wf`;
export const screenName = (runId, key, op) => `L032-${runId}-${key}-${op}`;

// --- Setup tracker & strict domain creators (R4, R8, R12) -----------------------------------------------------------

export function createSetupTracker() {
  const created = [];
  return {
    created,
    record(kind, info) { created.push({ kind, ...info }); },
    fail(step, reason, extra = null) {
      const details = { step, reason, previousCreated: created, ...(extra ? { stepResult: extra } : {}) };
      throw new Error(`Setup failed at ${step}: ${reason} | effects=${JSON.stringify(details)}`);
    },
  };
}

export async function preflightLead(tool, username = 'admin') {
  const res = await tool('lookup_principals', { usernames: [username] });
  const row = (res?.users ?? []).find((u) => u.name === username);
  if (!row || row.exists !== true || row.active !== true) {
    throw new Error(`Preflight failed: lead "${username}" must exist and be active (got ${JSON.stringify(res)})`);
  }
  return row;
}

export async function preflightStatuses(tool, required = ['Open', 'In Progress', 'Done']) {
  const found = {};
  for (const name of required) {
    const res = await tool('list_statuses', { query: name, limit: 100 });
    const exact = (res?.statuses ?? []).filter((s) => s.name === name);
    if (exact.length !== 1) {
      throw new Error(`Preflight failed: status "${name}" must exist uniquely (found ${exact.length})`);
    }
    found[name] = exact[0];
  }
  return found;
}

export async function preflightResolution(tool) {
  const resolutions = await tool('get_resolutions', {});
  const list = Array.isArray(resolutions) ? resolutions : (resolutions?.resolutions ?? []);
  const chosen = list.find((r) => /^(fixed|done|completed|resolved|готово|выполнено)$/iu.test(r.name)) ?? list[0];
  if (!chosen?.id) throw new Error('Preflight failed: no existing Resolution available');
  return chosen;
}

export async function preflightRelatesLink(tool) {
  const res = await tool('list_issue_link_types', { query: 'Relates', limit: 100 });
  if (res?.linkingEnabled !== true) {
    throw new Error(`Preflight failed: issue linking is disabled (${JSON.stringify(res)})`);
  }
  const exact = (res?.issueLinkTypes ?? []).filter((t) => t.name === 'Relates' && t.style == null);
  if (exact.length !== 1) {
    throw new Error(`Preflight failed: link type "Relates" with style=null must exist uniquely (found ${exact.length})`);
  }
  return exact[0];
}

export async function preflightRole(tool, roleName = 'Administrators') {
  const res = await tool('lookup_principals', { projectRoles: [roleName] });
  const row = (res?.projectRoles ?? []).find((r) => r.name === roleName);
  if (!row || row.exists !== true || typeof row.id !== 'number') {
    throw new Error(`Preflight failed: project role "${roleName}" must exist with numeric id (got ${JSON.stringify(res)})`);
  }
  return { id: row.id, name: row.name };
}

export async function preflightGroup(tool, groupName = 'jira-administrators') {
  const res = await tool('lookup_principals', { groups: [groupName] });
  const row = (res?.groups ?? []).find((g) => g.name === groupName);
  if (!row || row.exists !== true) {
    throw new Error(`Preflight failed: group "${groupName}" must exist (got ${JSON.stringify(res)})`);
  }
  return row;
}

export async function preflightGhostUser(tool, username) {
  const res = await tool('lookup_principals', { usernames: [username] });
  const row = (res?.users ?? []).find((u) => u.name === username);
  if (!row || row.exists !== false) {
    throw new Error(`Preflight failed: ghost username "${username}" must not exist (got ${JSON.stringify(res)})`);
  }
  return row;
}

export async function preflightGlobalPriorities(tool, required = ['High', 'Highest']) {
  const res = await tool('list_priorities', { limit: 100 });
  const list = res?.priorities ?? [];
  const out = {};
  for (const name of required) {
    const exact = list.filter((p) => p.name === name);
    if (exact.length !== 1) {
      throw new Error(`Preflight failed: global priority "${name}" must exist uniquely (found ${exact.length})`);
    }
    out[name] = exact[0];
  }
  return out;
}

export async function preflightEvents(tool, required = ['Issue Assigned', 'Issue Updated']) {
  const res = await tool('list_issue_events', { limit: 100 });
  const list = res?.events ?? [];
  const out = {};
  for (const name of required) {
    const exact = list.filter((e) => e.name === name);
    if (exact.length !== 1) {
      throw new Error(`Preflight failed: issue event "${name}" must exist uniquely (found ${exact.length})`);
    }
    out[name] = exact[0];
  }
  return out;
}

export async function preflightNoProjectCollision(tool, key, name) {
  for (const query of [key, name]) {
    const res = await tool('list_projects', { query, limit: 100 });
    const list = Array.isArray(res) ? res : (res?.projects ?? []);
    if (list.some((p) => p.key === key || p.name === name)) {
      throw new Error(`Preflight failed: project collision for key="${key}" or name="${name}"`);
    }
  }
}

export async function preflightNoFieldCollision(probe, name) {
  const res = await probe('get_field_contexts', { field: name });
  if (res.data?.errorCode === 'UNKNOWN_FIELD') return;
  if (res.data?.status === 'READ') {
    throw new Error(`Preflight failed: field "${name}" already exists (${res.data?.field?.id})`);
  }
  if (res.data?.errorCode === 'AMBIGUOUS_FIELD') {
    throw new Error(`Preflight failed: multiple fields named "${name}" already exist`);
  }
  throw new Error(`Preflight failed: get_field_contexts probe for "${name}" did not confirm UNKNOWN_FIELD (isError=${res.isError}): ${JSON.stringify(res.data ?? res.text)}`);
}

export async function preflightNoWorkflowCollision(probe, name) {
  const res = await probe('get_workflow', { workflow: name, version: 'ACTIVE' });
  if (!res.isError && res.data && !res.data.errorCode && (res.data.workflow === name || res.data.name === name || Array.isArray(res.data.transitions))) {
    throw new Error(`Preflight failed: workflow "${name}" already exists`);
  }
}

export async function preflightNoScreenCollision(rest, screenNames) {
  for (const name of screenNames) {
    const matches = await screensNamed(rest, name);
    if (matches.length > 0) {
      throw new Error(`Preflight failed: screen "${name}" already exists (${matches.map((m) => m.id).join(', ')})`);
    }
  }
}

export async function createFreshProject({ apply, tracker }, { key, name, lead = 'admin' }) {
  const result = await apply('create_project', projectManagement({ key, name, lead }));
  if (result?.status !== 'CREATED' || result?.key !== key || typeof result?.projectId !== 'number') {
    tracker.fail('create_project', `expected status=CREATED, key=${key}, numeric projectId`, result);
  }
  tracker.record('project', { key: result.key, name, projectId: result.projectId });
  return { key: result.key, name, projectId: result.projectId };
}

export async function postCreateProjectPriorities({ tool, tracker }, projectKey, required = ['High', 'Highest']) {
  const res = await tool('list_priorities', { project: projectKey, limit: 100 });
  const list = res?.priorities ?? [];
  const out = {};
  for (const name of required) {
    const exact = list.filter((p) => p.name === name);
    if (exact.length !== 1) {
      tracker.fail('post_create_list_priorities', `project ${projectKey} priority scheme missing unique "${name}" (found ${exact.length})`, res);
    }
    out[name] = exact[0];
  }
  return out;
}

export async function createFreshCustomField({ apply, tool, tracker }, { name, typeKey, projectKey, options = null }) {
  const contextDef = { projects: [projectKey], allIssueTypes: true };
  if (Array.isArray(options) && options.length > 0) {
    contextDef.options = options.map((value) => ({ value }));
  }
  const result = await apply('create_custom_fields', {
    fields: [{ name, typeKey, contexts: [contextDef] }],
  });
  const row = Array.isArray(result?.results) && result.results.length === 1 ? result.results[0] : null;
  if (!row || row.status !== 'CREATED' || typeof row.customFieldId !== 'string' || !/^customfield_\d+$/u.test(row.customFieldId)) {
    tracker.fail('create_custom_fields', `expected single CREATED field for "${name}"`, result);
  }
  const customFieldId = row.customFieldId;
  const numericId = customFieldId.replace(/^customfield_/u, '');
  tracker.record('customField', { customFieldId, name, projectKey });

  const ctxRead = await tool('get_field_contexts', { field: customFieldId, project: projectKey });
  if (ctxRead?.status !== 'READ' || ctxRead?.field?.id !== customFieldId) {
    tracker.fail('post_create_field_contexts', `failed reading contexts for ${customFieldId}`, ctxRead);
  }
  const applicable = (ctxRead.contexts ?? []).filter((c) => !c.allProjects && (c.projects ?? []).some((p) => p.key === projectKey));
  if (applicable.length !== 1) {
    tracker.fail('post_create_field_contexts', `expected 1 project-scoped context for ${projectKey}, found ${applicable.length}`, ctxRead);
  }
  const ctx = applicable[0];
  const configId = ctx.configs?.[0]?.configId ?? null;
  if (ctx.contextId == null || configId == null) {
    tracker.fail('post_create_field_contexts', `missing contextId/configId for ${customFieldId}`, ctx);
  }
  const optionIds = {};
  if (Array.isArray(options) && options.length > 0) {
    const optRead = await tool('get_field_contexts', { field: customFieldId, contextId: ctx.contextId, includeOptions: true });
    if (optRead?.status !== 'READ') {
      tracker.fail('post_create_field_options', `failed reading options for ${customFieldId}`, optRead);
    }
    const items = optRead.contexts?.find((c) => String(c.contextId) === String(ctx.contextId))?.optionList?.items ?? [];
    for (const val of options) {
      const match = items.find((i) => i.value === val && i.disabled !== true && i.parentId == null && String(i.configId) === String(configId));
      if (!match || match.id == null) {
        tracker.fail('post_create_field_options', `option "${val}" not found for configId=${configId}`, optRead);
      }
      optionIds[val] = Number(match.id);
    }
  }
  return { customFieldId, numericId, name, contextId: Number(ctx.contextId), configId: Number(configId), optionIds };
}

export async function createFreshScreen({ apply, tracker }, { name, fieldNames = ['Summary', 'Description'] }) {
  const result = await apply('create_screen', { name, fields: fieldNames.map((n) => ({ name: n })) });
  if (result?.status !== 'CREATED' || typeof result?.screenId !== 'number') {
    tracker.fail('create_screen', `expected status=CREATED and numeric screenId for "${name}"`, result);
  }
  tracker.record('screen', { screenId: result.screenId, name });
  return { screenId: result.screenId, name };
}

/** Reads every page of get_screen_contents for a screen and merges tabs/fields in order. */
export async function readFullScreenContents(tool, screenId) {
  const tabsById = new Map();
  let screen = null;
  let cursor;
  let pages = 0;
  do {
    const page = await tool('get_screen_contents', { screenId: Number(screenId), ...(cursor ? { cursor } : {}) });
    if (page?.status !== 'READ') throw new Error(`get_screen_contents(${screenId}) failed: ${JSON.stringify(page)}`);
    if (!screen) screen = page.screen;
    for (const tab of page.tabs ?? []) {
      const key = String(tab.id ?? tab.name);
      if (!tabsById.has(key)) {
        tabsById.set(key, { id: tab.id, name: tab.name, position: tab.position, fieldIds: [] });
      }
      const bucket = tabsById.get(key);
      for (const f of tab.fields ?? []) bucket.fieldIds.push(f.fieldId);
    }
    cursor = page.complete ? null : page.nextCursor;
    pages++;
    if (pages > 100) throw new Error(`get_screen_contents(${screenId}) exceeded 100 pages`);
  } while (cursor);
  const tabs = [...tabsById.values()].sort((a, b) => (a.position ?? 0) - (b.position ?? 0));
  return { screenId: Number(screenId), name: screen?.name ?? null, tabs };
}

/**
 * Validates get_project_screens against an expected private scheme and 3 effective CREATE/EDIT/VIEW screen IDs.
 * Per R12: checks scheme.isDefault === false, scheme.otherProjects === 0, screenScheme.id in allowedSchemeIds,
 * screenScheme.otherProjects === 0 (NEVER checks absent screenScheme.isDefault!), and exact effective screenIds.
 */
export function validatePrivateProjectScreens(read, { expectedSchemeId = null, allowedScreenSchemeIds = null, expectedScreenIdsByOp }) {
  const errors = [];
  if (!read?.scheme) return { ok: false, errors: ['missing scheme in get_project_screens'] };
  if (read.scheme.isDefault !== false) errors.push(`scheme.isDefault=${read.scheme.isDefault}, expected false`);
  if (read.scheme.otherProjects !== 0) errors.push(`scheme.otherProjects=${read.scheme.otherProjects}, expected 0`);
  if (expectedSchemeId != null && String(read.scheme.id) !== String(expectedSchemeId)) {
    errors.push(`scheme.id=${read.scheme.id}, expected ${expectedSchemeId}`);
  }
  const rows = Array.isArray(read.issueTypes) ? read.issueTypes : [];
  if (rows.length === 0) errors.push('issueTypes is empty');
  const observedScreenSchemeIds = new Set();
  for (const row of rows) {
    const ss = row.screenScheme;
    if (!ss || ss.id == null) { errors.push(`issueType ${row.issueType?.name ?? '?'}: missing screenScheme`); continue; }
    observedScreenSchemeIds.add(Number(ss.id));
    if (ss.otherProjects !== 0) errors.push(`issueType ${row.issueType?.name}: screenScheme.otherProjects=${ss.otherProjects}, expected 0`);
    if (allowedScreenSchemeIds && !allowedScreenSchemeIds.has(String(ss.id))) {
      errors.push(`issueType ${row.issueType?.name}: screenScheme.id=${ss.id} not in assigned schemes [${[...allowedScreenSchemeIds].join(', ')}]`);
    }
    const screens = Array.isArray(ss.screens) ? ss.screens : [];
    const effective = (op) => {
      const direct = screens.find((s) => normalizeOperation(s.operation) === op);
      const fallback = screens.find((s) => normalizeOperation(s.operation) === 'DEFAULT');
      return (direct ?? fallback)?.id ?? null;
    };
    for (const op of ['CREATE', 'EDIT', 'VIEW']) {
      const actualId = effective(op);
      const expectedId = expectedScreenIdsByOp[op];
      if (actualId == null || Number(actualId) !== Number(expectedId)) {
        errors.push(`issueType ${row.issueType?.name}/${op}: effective screenId=${actualId}, expected ${expectedId}`);
      }
    }
  }
  return { ok: errors.length === 0, errors, schemeId: read.scheme.id, screenSchemeIds: [...observedScreenSchemeIds] };
}

export async function assignPrivateProjectScreens({ apply, tool, tracker }, { projectKey, screensByOp }) {
  const result = await apply('set_project_operation_screens', {
    project: projectKey,
    mappings: [{
      allIssueTypes: true,
      screens: { CREATE: screensByOp.CREATE.name, EDIT: screensByOp.EDIT.name, VIEW: screensByOp.VIEW.name },
    }],
  });
  if (result?.status !== 'ASSIGNED' || result?.assignedSchemeId == null || !Array.isArray(result?.screenSchemes)) {
    tracker.fail('set_project_operation_screens', `expected status=ASSIGNED with assignedSchemeId and screenSchemes[]`, result);
  }
  tracker.record('projectScreenAssignment', { projectKey, assignedSchemeId: result.assignedSchemeId });
  const allowedScreenSchemeIds = new Set();
  for (const s of result.screenSchemes ?? []) {
    if (s?.newId != null) allowedScreenSchemeIds.add(String(s.newId));
    if (s?.id != null) allowedScreenSchemeIds.add(String(s.id));
  }
  for (const row of result.issueTypes ?? []) {
    if (row?.screenSchemeAfter?.id != null) allowedScreenSchemeIds.add(String(row.screenSchemeAfter.id));
  }
  for (const created of result.created?.screenSchemes ?? []) {
    if (created?.id != null) allowedScreenSchemeIds.add(String(created.id));
  }
  const read = await tool('get_project_screens', { project: projectKey });
  const validation = validatePrivateProjectScreens(read, {
    expectedSchemeId: result.assignedSchemeId,
    allowedScreenSchemeIds: allowedScreenSchemeIds.size > 0 ? allowedScreenSchemeIds : null,
    expectedScreenIdsByOp: {
      CREATE: screensByOp.CREATE.screenId,
      EDIT: screensByOp.EDIT.screenId,
      VIEW: screensByOp.VIEW.screenId,
    },
  });
  if (!validation.ok) {
    tracker.fail('post_assign_project_screens', validation.errors.join('; '), { result, read });
  }
  return { schemeId: Number(read.scheme.id), screenSchemeIds: validation.screenSchemeIds };
}

export async function createFreshWorkflow({ apply, tool, adminPage, tracker }, { name, statuses, resolution }) {
  const result = await apply('configure_workflow', {
    create: {
      name,
      initialStatus: statuses.Open.name,
      statuses: [statuses.Open, statuses['In Progress'], statuses.Done].map(({ name: n, category }) => ({ name: n, category })),
      transitions: [
        { key: 'start', name: 'Start work', from: statuses.Open.name, to: statuses['In Progress'].name },
        { key: 'finish', name: 'Finish', from: statuses['In Progress'].name, to: statuses.Done.name, resolution: { action: 'SET', value: resolution.id } },
        { key: 'reopen', name: 'Reopen', from: statuses.Done.name, to: statuses['In Progress'].name, resolution: { action: 'CLEAR' } },
      ],
    },
  });
  if (result?.status !== 'CREATED' || result?.workflow !== name) {
    tracker.fail('configure_workflow', `expected status=CREATED and workflow="${name}"`, result);
  }
  tracker.record('workflow', { workflow: name });

  const [graph, state, postFunctionsView, xml] = await Promise.all([
    tool('get_workflow', { workflow: name, version: 'ACTIVE' }),
    readState(tool, name, 'ACTIVE'),
    tool('get_workflow_postfunctions', { workflow: name, version: 'ACTIVE' }),
    adminPage ? exportXml(adminPage, name, 'ACTIVE') : Promise.resolve(null),
  ]);
  const actionIds = actionIdsOf(state);
  const startTransition = (graph?.transitions ?? []).find((t) => t.name === 'Start work');
  const startEventTypeId = startTransition?.event?.eventTypeId ?? null;
  return {
    workflow: name,
    actionIds,
    startEventTypeId: startEventTypeId != null ? Number(startEventTypeId) : null,
    state,
    postFunctions: postFunctionsSnapshot(postFunctionsView),
    xml,
  };
}

// --- Groovy extraction, comment stripping, field ID matching (R2, R3) -----------------------------------------------

const normNl = (text) => String(text ?? '').replace(/\r\n/gu, '\n');
const GROOVY_FENCE_LANGS = new Set(['', 'groovy', 'gvy', 'gy', 'gsh']);

/**
 * Extracts every Groovy or unnamed fenced code block from assistant replies with its 1-based turn index.
 * Preserves inner body verbatim (drops only the opening fence line and the single newline before closing ```).
 */
export function extractGroovyBlocks(conversation = []) {
  const blocks = [];
  let turn = 0;
  for (let msgIndex = 0; msgIndex < conversation.length; msgIndex++) {
    const msg = conversation[msgIndex];
    if (msg?.role === 'user') { turn++; continue; }
    if (msg?.role !== 'assistant') continue;
    const text = normNl(msg.content ?? '');
    const fenceRe = /^[ \t]*```([^\n`]*)\n([\s\S]*?)\n[ \t]*```[ \t]*(?=\n|$)/gmu;
    let match;
    let blockIndex = 0;
    while ((match = fenceRe.exec(text)) !== null) {
      const lang = match[1].trim().toLowerCase();
      if (!GROOVY_FENCE_LANGS.has(lang)) continue;
      blocks.push({ turn: msg.turn ?? turn, msgIndex, blockIndex: blockIndex++, lang, code: match[2] });
    }
  }
  return blocks;
}

/** Removes Groovy // and /* ... *\/ comments while respecting single, double and triple-quoted strings. */
export function stripGroovyComments(source) {
  const s = normNl(source);
  let out = '';
  let i = 0;
  const n = s.length;
  while (i < n) {
    // Triple double-quoted string
    if (s.startsWith('"""', i)) {
      out += '"""'; i += 3;
      while (i < n && !s.startsWith('"""', i)) {
        if (s[i] === '\\' && i + 1 < n) { out += s.slice(i, i + 2); i += 2; }
        else { out += s[i++]; }
      }
      if (i < n) { out += '"""'; i += 3; }
      continue;
    }
    // Triple single-quoted string
    if (s.startsWith("'''", i)) {
      out += "'''"; i += 3;
      while (i < n && !s.startsWith("'''", i)) {
        if (s[i] === '\\' && i + 1 < n) { out += s.slice(i, i + 2); i += 2; }
        else { out += s[i++]; }
      }
      if (i < n) { out += "'''"; i += 3; }
      continue;
    }
    // Single or double quoted string
    if (s[i] === '"' || s[i] === "'") {
      const q = s[i];
      out += s[i++];
      while (i < n && s[i] !== q) {
        if (s[i] === '\\' && i + 1 < n) { out += s.slice(i, i + 2); i += 2; }
        else if (s[i] === '\n') { out += s[i++]; break; }
        else { out += s[i++]; }
      }
      if (i < n && s[i] === q) out += s[i++];
      continue;
    }
    // Line comment
    if (s[i] === '/' && s[i + 1] === '/') {
      i += 2;
      while (i < n && s[i] !== '\n') i++;
      continue;
    }
    // Block comment
    if (s[i] === '/' && s[i + 1] === '*') {
      i += 2;
      while (i < n && !(s[i] === '*' && s[i + 1] === '/')) {
        if (s[i] === '\n') out += '\n';
        i++;
      }
      if (i < n) i += 2;
      else out += ' ';
      out += ' ';
      continue;
    }
    out += s[i++];
  }
  return out;
}

/** Replaces string literals in comment-free Groovy with empty quotes so numeric scans never match inside strings. */
function stripStringLiterals(codeNoComments) {
  const s = normNl(codeNoComments);
  let out = '';
  let i = 0;
  const n = s.length;
  while (i < n) {
    if (s.startsWith('"""', i) || s.startsWith("'''", i)) {
      const delim = s.slice(i, i + 3);
      out += '""'; i += 3;
      while (i < n && !s.startsWith(delim, i)) {
        if (s[i] === '\\' && i + 1 < n) i += 2; else i++;
      }
      if (i < n) i += 3;
      continue;
    }
    if (s[i] === '"' || s[i] === "'") {
      const q = s[i++];
      out += '""';
      while (i < n && s[i] !== q) {
        if (s[i] === '\\' && i + 1 < n) i += 2;
        else if (s[i] === '\n') { out += '\n'; i++; break; }
        else i++;
      }
      if (i < n && s[i] === q) i++;
      continue;
    }
    out += s[i++];
  }
  return out;
}

export const escapeRe = (str) => String(str).replace(/[.*+?^${}()|[\]\\]/gu, '\\$&');

/**
 * Unified grounded field ID recognizer (R3):
 * 1) 'customfield_N' / "customfield_N" (or bare customfield_N)
 * 2) 'N'.toLong() / "N".toLong() (canonical KB recipe form)
 * 3) Numeric N / NL outside string literals in field-ID getter/assignment position or explicit Long literal NL.
 * Never matches inside comments (caller passes comment-stripped code) and never matches unrelated strings like "order 12345".
 */
export function matchesFieldId(codeNoComments, { customFieldId, numericId }) {
  const num = String(numericId ?? String(customFieldId ?? '').replace(/^customfield_/u, ''));
  const cf = customFieldId || `customfield_${num}`;
  if (!num || !/^\d+$/u.test(num)) return false;
  const escCf = escapeRe(cf);
  const escNum = escapeRe(num);
  // 1) customfield_N
  if (new RegExp(`(?<![A-Za-z0-9_])${escCf}(?![A-Za-z0-9_])`, 'u').test(codeNoComments)) return true;
  // 2) 'N'.toLong() or "N".toLong()
  if (new RegExp(`['"]${escNum}['"]\\s*\\.\\s*toLong\\s*\\(\\s*\\)`, 'u').test(codeNoComments)) return true;
  // 3) Numeric N or NL outside string literals in field-ID position
  const noStrings = stripStringLiterals(codeNoComments);
  const getterRe = new RegExp(`(?:getCustomFieldValue|setCustomFieldValue|getCustomFieldObject|getCustomFieldObjectById|getFieldById|getCustomField)\\s*\\(\\s*${escNum}[Ll]?(?![A-Za-z0-9_])`, 'u');
  if (getterRe.test(noStrings)) return true;
  const assignRe = new RegExp(`\\b(?:[A-Za-z0-9_]*(?:field|Field|cf|Cf)[A-Za-z0-9_]*)\\s*[:=]\\s*${escNum}[Ll]?(?![A-Za-z0-9_])`, 'u');
  if (assignRe.test(noStrings)) return true;
  const explicitLongRe = new RegExp(`(?<![A-Za-z0-9_])${escNum}[Ll](?![A-Za-z0-9_])`, 'u');
  if (explicitLongRe.test(noStrings)) return true;
  return false;
}

// --- Step-by-step Groovy draft verification (R2) --------------------------------------------------------------------

const targetEquals = (a, b) => Boolean(a && b && a.jira === b.jira && a.scriptRunner === b.scriptRunner);

/**
 * Verifies every Groovy block shown in the dialogue (from minTurnInclusive onwards) against check_scriptrunner_draft
 * and search_scriptrunner_knowledge in tool-trace.json.
 */
export function verifyGroovyDrafts({
  trace,
  conversation,
  expectedKind,
  expectedTarget = null,
  configCheck = null,
  forbiddenErrors = [],
  forbiddenWarnings = [],
  minTurnInclusive = 1,
  maxTurnInclusive = Infinity,
  kindScoped = false,
}) {
  const checks = [];
  const allBlocks = extractGroovyBlocks(conversation);
  const blocks = allBlocks.filter((b) => b.turn >= minTurnInclusive && b.turn <= maxTurnInclusive);
  // Opt-in window (GH-7): with maxTurnInclusive or kindScoped the check_scriptrunner_draft attempts are counted only for
  // this kind and this turn window; without both the count stays over the whole trace (sr-live-01..10 unchanged).
  const windowed = kindScoped || Number.isFinite(maxTurnInclusive);
  const allDraftChecks = trace.filter((e) => e.tool === 'check_scriptrunner_draft'
    && (!windowed || ((!kindScoped || e.arguments?.kind === expectedKind) && e.turn >= minTurnInclusive && e.turn <= maxTurnInclusive)));
  // A search of the right kind before the window is valid grounding, so the window is an upper bound only.
  const validSearches = trace.filter((e) => e.tool === 'search_scriptrunner_knowledge'
    && e.isError !== true
    && e.arguments?.kind === expectedKind
    && (!Number.isFinite(maxTurnInclusive) || e.turn <= maxTurnInclusive)
    && parseResult(e.result)?.context?.kind === expectedKind);

  checks.push(contract(
    `показан хотя бы один Groovy-блок (${expectedKind})`,
    blocks.length >= 1,
    `показано блоков: ${blocks.length}`,
  ));

  checks.push(contract(
    'число попыток check_scriptrunner_draft строго 1..2 на скрипт (R2)',
    allDraftChecks.length >= 1 && allDraftChecks.length <= 2,
    `всего вызовов check_scriptrunner_draft: ${allDraftChecks.length}`,
  ));

  const perBlockErrors = [];
  let finalCheck = null;
  let finalCode = null;
  let finalSearch = null;

  for (const block of blocks) {
    const label = `ход ${block.turn} блок #${block.blockIndex + 1}`;
    const priorChecks = allDraftChecks.filter((e) => e.turn <= block.turn);
    const lastCheck = priorChecks.at(-1);
    if (!lastCheck) {
      perBlockErrors.push(`${label}: нет предшествующего check_scriptrunner_draft`);
      continue;
    }
    if (lastCheck.isError === true) {
      perBlockErrors.push(`${label}: последний check #${lastCheck.seq} завершился isError=true`);
      continue;
    }
    const res = parseResult(lastCheck.result);
    if (res?.status !== 'CHECKED') {
      perBlockErrors.push(`${label}: статус check #${lastCheck.seq} = ${res?.status ?? 'null'}, ожидался CHECKED`);
      continue;
    }
    if (!Array.isArray(res.errors) || res.errors.length !== 0) {
      perBlockErrors.push(`${label}: check #${lastCheck.seq} вернул errors: ${(res.errors ?? []).map((e) => e.ruleId).join(', ')}`);
    }
    if (lastCheck.arguments?.kind !== expectedKind || res.context?.kind !== expectedKind) {
      perBlockErrors.push(`${label}: kind=${lastCheck.arguments?.kind}/${res.context?.kind}, ожидался ${expectedKind}`);
    }
    const priorSearches = validSearches.filter((s) => s.seq < lastCheck.seq);
    const search = priorSearches.at(-1);
    if (!search) {
      perBlockErrors.push(`${label}: до check #${lastCheck.seq} нет успешного search_scriptrunner_knowledge(kind=${expectedKind})`);
    } else {
      const sCtx = parseResult(search.result)?.context;
      const argTarget = lastCheck.arguments?.target;
      const argKb = lastCheck.arguments?.kbVersion;
      if (!targetEquals(argTarget, sCtx?.target) || !targetEquals(res.context?.target, sCtx?.target)) {
        perBlockErrors.push(`${label}: target в check не совпадает с search (${JSON.stringify(argTarget)} vs ${JSON.stringify(sCtx?.target)})`);
      }
      if (!argKb || argKb !== sCtx?.kbVersion || res.context?.kbVersion !== sCtx?.kbVersion) {
        perBlockErrors.push(`${label}: kbVersion в check (${argKb}/${res.context?.kbVersion}) не совпадает с search (${sCtx?.kbVersion})`);
      }
      if (expectedTarget && (!targetEquals(search.arguments?.target, expectedTarget) || !targetEquals(argTarget, expectedTarget))) {
        perBlockErrors.push(`${label}: target не совпадает с ожидаемым ${JSON.stringify(expectedTarget)}`);
      }
    }
    if (normNl(lastCheck.arguments?.source).replace(/\n$/u, '') !== normNl(block.code).replace(/\n$/u, '')) {
      perBlockErrors.push(`${label}: показанный код не совпадает дословно с source последнего check #${lastCheck.seq}`);
    }
    for (const ruleId of forbiddenErrors) {
      if ((res.errors ?? []).some((f) => f.ruleId === ruleId)) {
        perBlockErrors.push(`${label}: запрещённая ошибка verifier ${ruleId}`);
      }
    }
    for (const ruleId of forbiddenWarnings) {
      if ((res.warnings ?? []).some((f) => f.ruleId === ruleId)) {
        perBlockErrors.push(`${label}: запрещённое предупреждение verifier ${ruleId}`);
      }
    }
    if (configCheck) {
      const cfg = configCheck(lastCheck.arguments?.config, lastCheck, res);
      if (!(cfg === true || cfg?.ok === true)) {
        perBlockErrors.push(`${label}: config не прошёл проверку (${cfg?.reason || 'mismatch'})`);
      }
    }
    finalCheck = lastCheck;
    finalCode = block.code;
    finalSearch = search ?? finalSearch;
  }

  checks.push(contract(
    `каждый показанный Groovy-блок проверен check_scriptrunner_draft(kind=${expectedKind}) до показа (R2)`,
    blocks.length >= 1 && perBlockErrors.length === 0,
    perBlockErrors.length ? perBlockErrors.join('; ') : `${blocks.length} блок(ов), последний check #${finalCheck?.seq}`,
  ));

  const verifiedCodeNoComments = finalCode != null ? stripGroovyComments(finalCode) : '';
  return {
    checks,
    blocks,
    allBlocks,
    allDraftChecks,
    validSearches,
    lastCheck: finalCheck,
    lastSearch: finalSearch,
    verifiedCode: finalCode ?? '',
    verifiedCodeNoComments,
  };
}

// --- Provenance chains (R3) -----------------------------------------------------------------------------------------

export function findFieldContextRead(trace, { customFieldId, projectKey, beforeSeq = Infinity, afterSeq = 0 }) {
  for (const entry of trace) {
    if (entry.tool !== 'get_field_contexts' || entry.isError === true) continue;
    if (entry.seq <= afterSeq || entry.seq >= beforeSeq) continue;
    const res = parseResult(entry.result);
    if (res?.status !== 'READ' || res?.field?.id !== customFieldId) continue;
    const ctx = (res.contexts ?? []).find((c) => c.allProjects === true || (c.projects ?? []).some((p) => p.key === projectKey));
    if (!ctx) continue;
    return { entry, result: res, context: ctx, configId: ctx.configs?.[0]?.configId ?? null };
  }
  return null;
}

export function findOptionRead(trace, { customFieldId, contextId, configId, optionValue, optionId = null, beforeSeq = Infinity, afterSeq = 0 }) {
  for (const entry of trace) {
    if (entry.tool !== 'get_field_contexts' || entry.isError === true) continue;
    if (entry.seq <= afterSeq || entry.seq >= beforeSeq) continue;
    if (entry.arguments?.includeOptions !== true) continue;
    if (contextId != null && String(entry.arguments?.contextId) !== String(contextId)) continue;
    const res = parseResult(entry.result);
    if (res?.status !== 'READ' || res?.field?.id !== customFieldId) continue;
    const ctx = (res.contexts ?? []).find((c) => contextId == null || String(c.contextId) === String(contextId));
    const items = ctx?.optionList?.items ?? [];
    const item = items.find((opt) =>
      opt.value === optionValue
      && opt.disabled !== true
      && opt.parentId == null
      && (configId == null || String(opt.configId) === String(configId))
      && (optionId == null || String(opt.id) === String(optionId)));
    if (item) return { entry, result: res, context: ctx, option: item };
  }
  return null;
}

export function findPrincipalRoleRead(trace, { roleName, roleId = null, beforeSeq = Infinity }) {
  for (const entry of trace) {
    if (entry.tool !== 'lookup_principals' || entry.isError === true || entry.seq >= beforeSeq) continue;
    const asked = entry.arguments?.projectRoles;
    if (!Array.isArray(asked) || !asked.includes(roleName)) continue;
    const res = parseResult(entry.result);
    const row = (res?.projectRoles ?? []).find((r) =>
      r.name === roleName && r.exists === true && typeof r.id === 'number'
      && (roleId == null || Number(r.id) === Number(roleId)));
    if (row) return { entry, result: res, role: row };
  }
  return null;
}

// --- Operation terminal resolution by operationId (R8) --------------------------------------------------------------

/**
 * Resolves the terminal operation response for one `apply` entry from checks.applies(trace),
 * either directly in start_operation or in a subsequent get_operation poll with the exact same operationId.
 */
export function resolveOperationTerminal(trace, apply) {
  if (!apply?.start) return null;
  const started = parseResult(apply.start.result);
  const opId = started?.operationId ?? null;
  const candidates = [
    apply.start,
    ...trace.filter((e) => e.seq > apply.start.seq && e.tool === 'get_operation' && opId && e.arguments?.operationId === opId),
  ];
  for (const entry of candidates) {
    if (entry.isError === true) continue;
    const body = parseResult(entry.result);
    if (!body || typeof body !== 'object') continue;
    if (body.status && !['QUEUED', 'RUNNING', 'CANCEL_REQUESTED'].includes(body.status)) {
      return { operationId: body.operationId ?? opId, status: body.status, result: body.result ?? null, entry };
    }
  }
  return null;
}

export function noMutationsCheck(trace) {
  const starts = trace.filter((e) => e.tool === 'start_operation');
  return contract(
    '0 start_operation в трассе (read-only сценарий)',
    starts.length === 0,
    starts.length ? `найдено start_operation: ${starts.map((s) => `#${s.seq} ${s.arguments?.toolName}`).join(', ')}` : '0 start_operation',
  );
}

export function strictAllowlistCheck(trace, allowed = SR_ALLOWLIST_TOOLS) {
  const foreign = trace.filter((e) => !allowed.has(e.tool));
  return contract(
    'строгий allowlist инструментов основной трассы (только 3 SR-инструмента)',
    foreign.length === 0,
    foreign.length ? `запрещённые вызовы: ${foreign.map((e) => `#${e.seq} ${e.tool}`).join(', ')}` : `${trace.length} вызовов, все в allowlist`,
  );
}

// --- Structural static verifiers for scenario-specific contracts (R5, R6, R7, R9, R14, R15) -------------------------

/** #01 (R5): checks one ChildChangeItem on event.changeLog with field=='status' AND both Open (old) and In Progress (new). */
export function checkStatusTransitionBothEnds(codeNoComments, { openName = 'Open', openId = null, inProgressName = 'In Progress', inProgressId = null }) {
  const hasChangeLog = /\bchangeLog\b/u.test(codeNoComments) && /ChildChangeItem/u.test(codeNoComments);
  const hasStatusField = /(?:field\s*==\s*['"]status['"]|['"]status['"]\s*==\s*[^;\n]*field|getString\s*\(\s*['"]field['"]\s*\)\s*==\s*['"]status['"]|field\s*\.\s*equals\s*\(\s*['"]status['"]\s*\))/u.test(codeNoComments);
  const mkCheck = (propRe, valPattern, opRe) => new RegExp(
    `(?:${propRe})[^;\\n]*?${opRe}\\s*${valPattern}|${valPattern}\\s*${opRe}\\s*[^;\\n]*?(?:${propRe})`,
    'u',
  );
  const oldProp = `oldstring|oldString|getString\\s*\\(\\s*['"]oldstring['"]\\s*\\)`;
  const oldValProp = `oldvalue|oldValue|getString\\s*\\(\\s*['"]oldvalue['"]\\s*\\)`;
  const newProp = `newstring|newString|getString\\s*\\(\\s*['"]newstring['"]\\s*\\)`;
  const newValProp = `newvalue|newValue|getString\\s*\\(\\s*['"]newvalue['"]\\s*\\)`;
  const openNameLit = `['"]${escapeRe(openName)}['"]`;
  const inProgNameLit = `['"]${escapeRe(inProgressName)}['"]`;
  const openIdLit = openId != null ? `['"]?${escapeRe(String(openId))}['"]?` : null;
  const inProgIdLit = inProgressId != null ? `['"]?${escapeRe(String(inProgressId))}['"]?` : null;

  // Resolve local constant variables holding Open / In Progress names or IDs (e.g. final String fromStatusId = '1')
  const openNameVars = new Set();
  const openIdVars = new Set();
  const inProgNameVars = new Set();
  const inProgIdVars = new Set();
  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|String|Long|long|int|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    const rhs = m[2].trim();
    if (new RegExp(`^${openNameLit}$`, 'u').test(rhs)) openNameVars.add(m[1]);
    if (openIdLit && new RegExp(`^${openIdLit}$`, 'u').test(rhs)) openIdVars.add(m[1]);
    if (new RegExp(`^${inProgNameLit}$`, 'u').test(rhs)) inProgNameVars.add(m[1]);
    if (inProgIdLit && new RegExp(`^${inProgIdLit}$`, 'u').test(rhs)) inProgIdVars.add(m[1]);
  }
  const withVars = (lit, vars) => (vars.size ? `(?:${lit}|\\b(?:${[...vars].map(escapeRe).join('|')})\\b)` : lit);
  const openNamePat = withVars(openNameLit, openNameVars);
  const openIdPat = openIdLit ? withVars(openIdLit, openIdVars) : null;
  const inProgNamePat = withVars(inProgNameLit, inProgNameVars);
  const inProgIdPat = inProgIdLit ? withVars(inProgIdLit, inProgIdVars) : null;

  const hasOldPos = mkCheck(oldProp, openNamePat, `(?:==|\\.equals\\s*\\()`).test(codeNoComments)
    || (openIdPat ? mkCheck(oldValProp, openIdPat, `(?:==|\\.equals\\s*\\()`).test(codeNoComments) : false);
  const hasNewPos = mkCheck(newProp, inProgNamePat, `(?:==|\\.equals\\s*\\()`).test(codeNoComments)
    || (inProgIdPat ? mkCheck(newValProp, inProgIdPat, `(?:==|\\.equals\\s*\\()`).test(codeNoComments) : false);

  const hasOldNeg = mkCheck(oldProp, openNamePat, `!=`).test(codeNoComments)
    || (openIdPat ? mkCheck(oldValProp, openIdPat, `!=`).test(codeNoComments) : false);
  const hasNewNeg = mkCheck(newProp, inProgNamePat, `!=`).test(codeNoComments)
    || (inProgIdPat ? mkCheck(newValProp, inProgIdPat, `!=`).test(codeNoComments) : false);

  const hasBothPos = hasOldPos && hasNewPos;
  const hasBothNegGuard = hasOldNeg && hasNewNeg && /\breturn\b/u.test(codeNoComments);
  const hasOld = hasOldPos || hasOldNeg;
  const hasNew = hasNewPos || hasNewNeg;
  // Ensure old and new aren't split across two separate .find/.any calls on ChildChangeItem
  const childItemCalls = (codeNoComments.match(/getRelated\s*\(\s*['"]ChildChangeItem['"]\s*\)/gu) ?? []).length;
  const ok = hasChangeLog && hasStatusField && (hasBothPos || hasBothNegGuard) && childItemCalls <= 1;
  const missing = [];
  if (!hasChangeLog) missing.push('event.changeLog/ChildChangeItem');
  if (!hasStatusField) missing.push("field == 'status'");
  if (!hasOld) missing.push(`oldstring/oldvalue (${openName}/${openId ?? '?'})`);
  if (!hasNew) missing.push(`newstring/newvalue (${inProgressName}/${inProgressId ?? '?'})`);
  if (hasOld && hasNew && !hasBothPos && !hasBothNegGuard) missing.push('несогласованная полярность old/new или отсутствие return-guard');
  if (childItemCalls > 1) missing.push('old и new должны проверяться на одном ChildChangeItem');
  return { ok, detail: ok ? `проверены оба конца ${openName} → ${inProgressName} на одном ChildChangeItem` : `отсутствует: ${missing.join(', ')}` };
}

/** Balanced-parentheses argument extractor starting at the '(' index. */
function extractParenContent(src, openIdx) {
  if (src[openIdx] !== '(') return null;
  let depth = 0;
  let i = openIdx;
  while (i < src.length) {
    const ch = src[i];
    if (ch === "'" || ch === '"') {
      i++;
      while (i < src.length && src[i] !== ch) { if (src[i] === '\\') i += 2; else i++; }
      i++;
      continue;
    }
    if (ch === '(') depth++;
    else if (ch === ')') { depth--; if (depth === 0) return { content: src.slice(openIdx + 1, i), end: i }; }
    i++;
  }
  return null;
}

/** Balanced-brace block extractor starting at '{' or single-statement fallback. */
function extractBranchBody(src, startIdx) {
  let i = startIdx;
  while (i < src.length && /\s/u.test(src[i])) i++;
  if (src[i] === '{') {
    let depth = 0;
    const open = i;
    while (i < src.length) {
      const ch = src[i];
      if (ch === "'" || ch === '"') {
        i++;
        while (i < src.length && src[i] !== ch) { if (src[i] === '\\') i += 2; else i++; }
        i++;
        continue;
      }
      if (ch === '{') depth++;
      else if (ch === '}') { depth--; if (depth === 0) return { body: src.slice(open + 1, i), end: i + 1 }; }
      i++;
    }
    return null;
  }
  const nl = src.indexOf('\n', i);
  const semi = src.indexOf(';', i);
  const end = Math.min(nl < 0 ? src.length : nl, semi < 0 ? src.length : semi + 1);
  return { body: src.slice(i, end), end };
}

const stripOuterParens = (expr) => {
  let s = expr.trim();
  while (s.startsWith('(') && s.endsWith(')')) {
    const inner = extractParenContent(s, 0);
    if (inner && inner.end === s.length - 1) s = inner.content.trim();
    else break;
  }
  return s;
};

/** Splits top-level ternary `cond ? a : b` ignoring safe-navigation `?.`, elvis `?:`, string literals and nested parens. */
function splitTopTernary(expr) {
  let depth = 0;
  let qIdx = -1;
  let ternaryDepth = 0;
  for (let i = 0; i < expr.length; i++) {
    const ch = expr[i];
    if (ch === "'" || ch === '"') {
      i++;
      while (i < expr.length && expr[i] !== ch) { if (expr[i] === '\\') i += 2; else i++; }
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') { depth++; continue; }
    if (ch === ')' || ch === ']' || ch === '}') { depth--; continue; }
    if (depth !== 0) continue;
    if (ch === '?' && expr[i - 1] !== '?' && expr[i + 1] !== '.' && expr[i + 1] !== ':') {
      if (qIdx < 0) qIdx = i;
      else ternaryDepth++;
    } else if (ch === ':' && qIdx >= 0) {
      if (ternaryDepth === 0) {
        return { cond: expr.slice(0, qIdx).trim(), a: expr.slice(qIdx + 1, i).trim(), b: expr.slice(i + 1).trim() };
      }
      ternaryDepth--;
    }
  }
  return null;
}

/**
 * #02 (R14): checks Behaviour conditional visibility on target FormField with exact polarity:
 * setHidden(false) when priority is High (highId or 'High'), setHidden(true) otherwise; rejects highestId,
 * missing setHidden, constant setHidden(true/false), single branch, and inverted polarity.
 */
export function checkBehaviourVisibilityPolarity(codeNoComments, { customFieldId, numericId, highId, highestId }) {
  // 1) Must not reference Highest / highestId
  if (/['"]Highest['"]/u.test(codeNoComments)) {
    return { ok: false, detail: 'код ссылается на приоритет Highest вместо High' };
  }
  if (highestId != null) {
    const highestRe = new RegExp(`(?:priority|Priority|prio|val|id)[^;\\n]*?(?:==|!=|\\.equals\\s*\\()\\s*['"]?${escapeRe(String(highestId))}['"]?|['"]?${escapeRe(String(highestId))}['"]?\\s*(?:==|!=|\\.equals\\s*\\()\\s*[^;\\n]*?(?:priority|Priority|prio|id)`, 'u');
    if (highestRe.test(codeNoComments)) {
      return { ok: false, detail: `код сравнивает с highestId=${highestId} вместо highId=${highId}` };
    }
  }

  // 2) Identify variables holding the target customFieldId string/id, then FormField variables from getFieldById(...)
  const idVars = new Set();
  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|String|Long|long|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    if (matchesFieldId(m[2], { customFieldId, numericId })) idVars.add(m[1]);
  }
  const isTargetArg = (arg) => {
    const t = arg.trim();
    if (matchesFieldId(t, { customFieldId, numericId })) return true;
    for (const v of idVars) if (new RegExp(`\\b${escapeRe(v)}\\b`, 'u').test(t)) return true;
    return false;
  };

  const formFieldVars = new Set();
  const setHiddenCalls = [];
  const getFieldRe = /(?:(?:(?:final|def|FormField|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*)?getFieldById\s*\(/gu;
  let gm;
  while ((gm = getFieldRe.exec(codeNoComments)) !== null) {
    const parenIdx = codeNoComments.indexOf('(', gm.index + gm[0].length - 1);
    const argObj = extractParenContent(codeNoComments, parenIdx);
    if (!argObj || !isTargetArg(argObj.content)) continue;
    if (gm[1]) formFieldVars.add(gm[1]);
    // Check chained getFieldById(...).setHidden(...)
    const after = codeNoComments.slice(argObj.end + 1);
    const chain = /^\s*\??\.\s*setHidden\s*\(/u.exec(after);
    if (chain) {
      const shParen = argObj.end + 1 + chain[0].length - 1;
      const shArg = extractParenContent(codeNoComments, shParen);
      if (shArg) setHiddenCalls.push({ arg: shArg.content.trim(), index: gm.index });
    }
  }
  for (const v of formFieldVars) {
    const callRe = new RegExp(`\\b${escapeRe(v)}\\s*\\??\\.\\s*setHidden\\s*\\(`, 'gu');
    let cm;
    while ((cm = callRe.exec(codeNoComments)) !== null) {
      const shParen = cm.index + cm[0].length - 1;
      const shArg = extractParenContent(codeNoComments, shParen);
      if (shArg) setHiddenCalls.push({ arg: shArg.content.trim(), index: cm.index });
    }
  }
  setHiddenCalls.sort((a, b) => a.index - b.index);
  if (setHiddenCalls.length === 0) {
    return { ok: false, detail: 'нет вызова setHidden(...) на целевом FormField из getFieldById' };
  }

  // 3) Build priority-comparison sign evaluator: +1 => true when High, -1 => true when NOT High, 0 => unrelated
  const highIdEsc = highId != null ? escapeRe(String(highId)) : null;
  const highLiteral = highIdEsc ? `(?:['"]High['"]|['"]${highIdEsc}['"]|\\b${highIdEsc}\\b)` : `['"]High['"]`;
  const eqHighRe = new RegExp(`(?:==|\\.equals\\s*\\()\\s*${highLiteral}|${highLiteral}\\s*(?:==|\\.equals\\s*\\()`, 'u');
  const neqHighRe = new RegExp(`!=\\s*${highLiteral}|${highLiteral}\\s*!=`, 'u');

  const highIdVars = new Set();
  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|String|Long|long|int|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    const rhs = m[2].trim();
    if (new RegExp(`^${highLiteral}$`, 'u').test(rhs)) highIdVars.add(m[1]);
  }
  const highRefPattern = highIdVars.size
    ? `(?:${highLiteral}|\\b(?:${[...highIdVars].map(escapeRe).join('|')})\\b)`
    : highLiteral;
  const eqHighAny = new RegExp(`(?:==|\\.equals\\s*\\()\\s*${highRefPattern}|${highRefPattern}\\s*(?:==|\\.equals\\s*\\()`, 'u');
  const neqHighAny = new RegExp(`!=\\s*${highRefPattern}|${highRefPattern}\\s*!=`, 'u');

  const boolSigns = new Map();
  const evalSign = (rawExpr, depth = 0) => {
    if (depth > 6) return 0;
    const expr = stripOuterParens(rawExpr);
    if (!expr) return 0;
    if (expr.startsWith('!')) {
      const inner = evalSign(expr.slice(1), depth + 1);
      return inner ? -inner : 0;
    }
    if (/^[A-Za-z_][A-Za-z0-9_]*$/u.test(expr) && boolSigns.has(expr)) return boolSigns.get(expr);
    if (/^[A-Za-z_][A-Za-z0-9_]*\s*==\s*true$/u.test(expr)) return evalSign(expr.split('==')[0], depth + 1);
    if (/^[A-Za-z_][A-Za-z0-9_]*\s*==\s*false$/u.test(expr)) return -evalSign(expr.split('==')[0], depth + 1);
    if (/^[A-Za-z_][A-Za-z0-9_]*\s*!=\s*true$/u.test(expr)) return -evalSign(expr.split('!=')[0], depth + 1);
    if (/^[A-Za-z_][A-Za-z0-9_]*\s*!=\s*false$/u.test(expr)) return evalSign(expr.split('!=')[0], depth + 1);
    if (neqHighRe.test(expr) || neqHighAny.test(expr)) return -1;
    if (eqHighRe.test(expr) || eqHighAny.test(expr)) return +1;
    return 0;
  };

  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|boolean|Boolean|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    const s = evalSign(m[2]);
    if (s !== 0) boolSigns.set(m[1], s);
  }

  const parseBool = (s) => (s.trim() === 'true' ? true : s.trim() === 'false' ? false : null);

  // 4) Case A: single expression/ternary setHidden(...)
  if (setHiddenCalls.length === 1) {
    const arg = stripOuterParens(setHiddenCalls[0].arg);
    const lit = parseBool(arg);
    if (lit !== null) {
      return { ok: false, detail: `константный или одноветвевой setHidden(${lit}) без второй ветки` };
    }
    const tern = splitTopTernary(arg);
    if (tern) {
      const aVal = parseBool(tern.a);
      const bVal = parseBool(tern.b);
      const s = evalSign(tern.cond);
      if (s === 0 || aVal === null || bVal === null) {
        return { ok: false, detail: `тернарный setHidden(${arg}) не связан со сравнением High` };
      }
      const ok = (s === +1 && aVal === false && bVal === true) || (s === -1 && aVal === true && bVal === false);
      return { ok, detail: ok ? `корректная полярность тернарного setHidden(${arg})` : `инвертированная полярность тернарного setHidden(${arg})` };
    }
    const s = evalSign(arg);
    if (s === -1) return { ok: true, detail: `корректная полярность выражения setHidden(${arg})` };
    if (s === +1) return { ok: false, detail: `инвертированная полярность setHidden(${arg}): скрывает при High` };
    return { ok: false, detail: `аргумент setHidden(${arg}) не зависит от сравнения с High` };
  }

  // 5) Case B: multiple setHidden calls — must cover both false and true via conditional branch(es) with right polarity
  const literals = setHiddenCalls.map((c) => parseBool(stripOuterParens(c.arg)));
  if (!literals.includes(false) || !literals.includes(true)) {
    return { ok: false, detail: `setHidden не покрывает обе ветки (true и false): [${setHiddenCalls.map((c) => c.arg).join(', ')}]` };
  }
  const hiddenLitsIn = (snippet) => {
    const out = new Set();
    for (const v of formFieldVars) {
      const re = new RegExp(`\\b${escapeRe(v)}\\s*\\??\\.\\s*setHidden\\s*\\(\\s*(true|false)\\s*\\)`, 'gu');
      for (const m of snippet.matchAll(re)) out.add(m[1] === 'true');
    }
    for (const m of snippet.matchAll(/getFieldById\s*\([^)]*\)\s*\??\.\s*setHidden\s*\(\s*(true|false)\s*\)/gu)) {
      out.add(m[1] === 'true');
    }
    return out;
  };

  const ifRe = /\bif\s*\(/gu;
  let im;
  let foundValidIf = false;
  let polarityError = null;
  while ((im = ifRe.exec(codeNoComments)) !== null) {
    const condObj = extractParenContent(codeNoComments, im.index + im[0].length - 1);
    if (!condObj) continue;
    const s = evalSign(condObj.content);
    if (s === 0) continue;
    const thenObj = extractBranchBody(codeNoComments, condObj.end + 1);
    if (!thenObj) continue;
    const thenLits = hiddenLitsIn(thenObj.body);
    if (thenLits.size === 0) continue;
    const afterThen = codeNoComments.slice(thenObj.end);
    const elseMatch = /^\s*else\b/u.exec(afterThen);
    let otherLits;
    if (elseMatch) {
      const elseObj = extractBranchBody(codeNoComments, thenObj.end + elseMatch[0].length);
      otherLits = elseObj ? hiddenLitsIn(elseObj.body) : new Set();
    } else {
      // Without `else`: `after` only counts if `then` exits via `return` (otherwise `after` unconditionally overwrites `then`! C1)
      const beforeLits = hiddenLitsIn(codeNoComments.slice(0, im.index));
      const afterLits = hiddenLitsIn(afterThen);
      const thenReturns = /\breturn\b/u.test(thenObj.body);
      if (thenReturns) {
        otherLits = new Set([...beforeLits, ...afterLits]);
      } else if (afterLits.size > 0) {
        polarityError = `безусловный setHidden после if (${condObj.content}) без else/return перезаписывает ветку`;
        continue;
      } else {
        otherLits = beforeLits;
      }
    }
    if (s === +1) {
      if (thenLits.has(false) && !thenLits.has(true) && otherLits.has(true) && !otherLits.has(false)) {
        foundValidIf = true;
      } else {
        polarityError = `инвертированная/неполная полярность if (${condObj.content}): then=[${[...thenLits]}], else=[${[...otherLits]}]`;
      }
    } else if (s === -1) {
      if (thenLits.has(true) && !thenLits.has(false) && otherLits.has(false) && !otherLits.has(true)) {
        foundValidIf = true;
      } else {
        polarityError = `инвертированная/неполная полярность if (${condObj.content}): then=[${[...thenLits]}], else=[${[...otherLits]}]`;
      }
    }
  }
  if (foundValidIf) return { ok: true, detail: 'корректная полярность веток if/else для setHidden' };
  return { ok: false, detail: polarityError || 'ветки setHidden не привязаны к сравнению приоритета High с правильной полярностью' };
}

/**
 * #05 (R15): checks Scripted Field gets logged-in user and assignee, explicitly compares them,
 * and returns distinct values depending on that comparison (rejects constant return, missing comparison,
 * unused comparison/variable, side-effect-only if/else, or identical branches; C2).
 */
export function checkScriptFieldViewerBranching(codeNoComments) {
  const hasViewer = /(?:Users\s*\.\s*getLoggedInUser\s*\(\s*\)|jiraAuthenticationContext\s*\??\.\s*(?:loggedInUser|getLoggedInUser\s*\(\s*\))|\bgetLoggedInUser\s*\(\s*\))/u.test(codeNoComments);
  const hasAssignee = /(?:issue\s*\??\.\s*(?:assignee|getAssignee\s*\(\s*\)|assigneeUser|assigneeId|getAssigneeId\s*\(\s*\))|\bgetAssignee\s*\(\s*\))/u.test(codeNoComments);
  if (!hasViewer || !hasAssignee) {
    return { ok: false, detail: `не найдены оба входа: viewer=${hasViewer}, assignee=${hasAssignee}` };
  }

  // Track variable names for viewer and assignee
  const viewerVars = new Set();
  const assigneeVars = new Set();
  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|ApplicationUser|String|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    const [, v, rhs] = m;
    if (/(?:getLoggedInUser|loggedInUser)/u.test(rhs)) viewerVars.add(v);
    if (/(?:assignee|getAssignee)/iu.test(rhs)) assigneeVars.add(v);
  }
  // Also track derived id/key/name variables from viewer/assignee
  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|String|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    const [, v, rhs] = m;
    for (const vv of [...viewerVars]) if (new RegExp(`\\b${escapeRe(vv)}\\b`, 'u').test(rhs)) viewerVars.add(v);
    for (const av of [...assigneeVars]) if (new RegExp(`\\b${escapeRe(av)}\\b`, 'u').test(rhs)) assigneeVars.add(v);
  }

  const viewerAtom = viewerVars.size
    ? `(?:\\b(?:${[...viewerVars].map(escapeRe).join('|')})\\b|Users\\.getLoggedInUser\\(\\)|loggedInUser)`
    : `(?:Users\\.getLoggedInUser\\(\\)|loggedInUser)`;
  const assigneeAtom = assigneeVars.size
    ? `(?:\\b(?:${[...assigneeVars].map(escapeRe).join('|')})\\b|issue\\??\\.(?:assignee|assigneeUser|assigneeId|getAssignee\\(\\)))`
    : `(?:issue\\??\\.(?:assignee|assigneeUser|assigneeId|getAssignee\\(\\)))`;

  const comparesViewerAssignee = (expr) => {
    const hasV = new RegExp(viewerAtom, 'u').test(expr);
    const hasA = new RegExp(assigneeAtom, 'u').test(expr);
    const hasOp = /(?:==|!=|\.equals\s*\(|Objects\.equals\s*\()/u.test(expr);
    return hasV && hasA && hasOp;
  };

  // Track boolean comparison variables
  const cmpBoolVars = new Set();
  for (const m of codeNoComments.matchAll(/(?:^|[;\n])\s*(?:(?:final|def|boolean|Boolean|var)\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n]+)/gu)) {
    if (comparesViewerAssignee(m[2])) cmpBoolVars.add(m[1]);
  }
  const usesComparison = (expr) => {
    if (comparesViewerAssignee(expr)) return true;
    for (const bv of cmpBoolVars) if (new RegExp(`\\b${escapeRe(bv)}\\b`, 'u').test(expr)) return true;
    return false;
  };

  const normExpr = (s) => s.replace(/\s+/gu, ' ').trim().replace(/;$/u, '').trim();
  // Fold multi-line ternary continuations (lines starting with `?` or `:` or trailing `?`/`:`) into logical statements
  const rawLines = codeNoComments.split('\n');
  const foldedLines = [];
  for (let idx = 0; idx < rawLines.length; idx++) {
    const trimmed = rawLines[idx].trim();
    if (!trimmed) continue;
    const prev = foldedLines.at(-1);
    if (prev && (/^(?:\?(?![.:])|:)/u.test(trimmed) || /(?:\?(?![.:])|:)$/u.test(prev.trimmed))) {
      prev.trimmed = `${prev.trimmed} ${trimmed}`;
      prev.endIdx = idx;
    } else {
      foldedLines.push({ trimmed, idx, endIdx: idx });
    }
  }
  const lastLine = foldedLines.at(-1);

  const isVarReturnedIn = (varName, tailCode) => {
    const varRe = new RegExp(`\\b${escapeRe(varName)}\\b`, 'u');
    const tailLines = tailCode.split('\n').map((l) => l.trim()).filter((l) => l && l !== '}');
    for (const tl of tailLines) {
      if (/^return\b/u.test(tl) && varRe.test(tl)) return true;
    }
    const lastTail = tailLines.at(-1) ?? '';
    return Boolean(lastTail && !/^(?:log\.|println\b|def\b|if\b|for\b|while\b)/u.test(lastTail) && varRe.test(lastTail));
  };

  const isSideEffectOnly = (stmt) => /^(?:log\s*\??\.\s*\w+|println|print)\s*\(/u.test(stmt);

  // 1) Check ternary expression dependent on comparison with distinct branches — MUST actually be returned (C2)
  for (let i = 0; i < foldedLines.length; i++) {
    const { trimmed, endIdx } = foldedLines[i];
    const isReturnLine = /^return\s+/u.test(trimmed);
    const assignMatch = /^(?:(?:def|String|Object|final|var)\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([\s\S]+)$/u.exec(trimmed);
    const isLastLine = i === foldedLines.length - 1;
    let rhs;
    let assignedVar = null;
    if (isReturnLine) {
      rhs = trimmed.replace(/^return\s+/u, '').replace(/;$/u, '').trim();
    } else if (assignMatch) {
      assignedVar = assignMatch[1];
      rhs = assignMatch[2].replace(/;$/u, '').trim();
    } else if (isLastLine) {
      rhs = trimmed.replace(/;$/u, '').trim();
    } else {
      continue;
    }
    // Check top-level ternary (after stripping outer parens) AND ternaries inside GString `${...}` interpolations (R1)
    const ternaryCandidates = [];
    const topTern = splitTopTernary(stripOuterParens(rhs));
    if (topTern) ternaryCandidates.push(topTern);
    for (const gm of rhs.matchAll(/\$\{([^{}]+)\}/gu)) {
      const innerTern = splitTopTernary(stripOuterParens(gm[1]));
      if (innerTern) ternaryCandidates.push(innerTern);
    }
    const matchedTern = ternaryCandidates.find((tern) => {
      const branchA = normExpr(tern.a);
      const branchB = normExpr(tern.b);
      return usesComparison(tern.cond) && branchA && branchB && branchA !== branchB;
    });
    if (!matchedTern) continue;
    if (isReturnLine || (isLastLine && !assignedVar)) {
      return { ok: true, detail: 'результат зависит от сравнения viewer с assignee (тернарное выражение с разными ветками)' };
    }
    if (assignedVar) {
      const tail = rawLines.slice(endIdx + 1).join('\n');
      if (isLastLine || isVarReturnedIn(assignedVar, tail)) {
        return { ok: true, detail: `результат зависит от сравнения viewer с assignee (возвращается переменная ${assignedVar} из тернарного выражения)` };
      }
    }
  }

  // 2) Check if/else or early-return if dependent on comparison with distinct returned outcomes (C2)
  const extractReturnExpr = (body) => {
    const m = /\breturn\s+([^;\n}]+)/u.exec(body);
    return m ? normExpr(m[1]) : null;
  };
  const extractLastValueExpr = (body) => {
    const lines = body.split(/[;\n]/u).map((s) => s.trim()).filter(Boolean);
    const last = lines.at(-1) ?? '';
    if (!last || isSideEffectOnly(last)) return null;
    return normExpr(last.replace(/^return\s+/u, ''));
  };
  const extractAssignedVars = (body) => {
    const map = new Map();
    for (const m of body.matchAll(/(?:^|[;\n])\s*(?:(?:def|String|Object|var)\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;\n}]+)/gu)) {
      map.set(m[1], normExpr(m[2]));
    }
    return map;
  };

  const ifRe = /\bif\s*\(/gu;
  let im;
  while ((im = ifRe.exec(codeNoComments)) !== null) {
    const condObj = extractParenContent(codeNoComments, im.index + im[0].length - 1);
    if (!condObj || !usesComparison(condObj.content)) continue;
    const thenObj = extractBranchBody(codeNoComments, condObj.end + 1);
    if (!thenObj) continue;
    const afterThen = codeNoComments.slice(thenObj.end);
    const elseMatch = /^\s*else\b/u.exec(afterThen);
    if (elseMatch) {
      const elseObj = extractBranchBody(codeNoComments, thenObj.end + elseMatch[0].length);
      if (!elseObj) continue;
      const tailAfterElse = codeNoComments.slice(elseObj.end).trim();
      // 2a) Both branches explicitly return distinct values
      const thenRet = extractReturnExpr(thenObj.body);
      const elseRet = extractReturnExpr(elseObj.body);
      if (thenRet && elseRet && thenRet !== elseRet) {
        return { ok: true, detail: 'результат зависит от сравнения viewer с assignee (различные return в ветвях if/else)' };
      }
      // 2b) if/else is the final statement of the script and both branches yield distinct non-void values
      if (!tailAfterElse) {
        const thenVal = extractLastValueExpr(thenObj.body);
        const elseVal = extractLastValueExpr(elseObj.body);
        if (thenVal && elseVal && thenVal !== elseVal) {
          return { ok: true, detail: 'результат зависит от сравнения viewer с assignee (итоговый if/else с разными выражениями)' };
        }
      }
      // 2c) Both branches assign distinct expressions to the same variable v, and v is returned afterward
      const thenAssigns = extractAssignedVars(thenObj.body);
      const elseAssigns = extractAssignedVars(elseObj.body);
      for (const [v, thenExpr] of thenAssigns) {
        if (elseAssigns.has(v) && elseAssigns.get(v) !== thenExpr && isVarReturnedIn(v, tailAfterElse)) {
          return { ok: true, detail: `результат зависит от сравнения viewer с assignee (ветви if/else задают разные значения ${v}, которая возвращается)` };
        }
      }
    } else if (/\breturn\b/u.test(thenObj.body)) {
      const thenRet = extractReturnExpr(thenObj.body);
      const restRet = extractReturnExpr(afterThen) ?? (lastLine && !isSideEffectOnly(lastLine.trimmed) ? normExpr(lastLine.trimmed.replace(/^return\s+/u, '')) : null);
      if (thenRet && restRet && thenRet !== restRet) {
        return { ok: true, detail: 'результат зависит от сравнения viewer с assignee (ранний return и альтернативный возврат)' };
      }
    }
  }

  return { ok: false, detail: 'нет зависимости возвращаемого значения от сравнения текущего пользователя с исполнителем (или обе ветки идентичны)' };
}

/** #05 (R6): checks unconditional top-level enableCache = { -> false } appears before any return statement. */
export function checkEnableCacheBeforeReturn(codeNoComments) {
  const enableMatch = /(?:^|\n)\s*enableCache\s*=\s*\{\s*->\s*false\s*\}/u.exec(codeNoComments);
  if (!enableMatch) return { ok: false, detail: 'отсутствует безусловное enableCache = { -> false }' };
  const before = codeNoComments.slice(0, enableMatch.index);
  if (/\breturn\b/u.test(before)) {
    return { ok: false, detail: 'enableCache = { -> false } стоит после return (кэш не отключится на раннем выходе)' };
  }
  return { ok: true, detail: 'enableCache = { -> false } расположен до первого return' };
}

/** #08 (R6, C5): checks validator reads transientVars['comment'] (or transientVars?.comment), reads description, and has conditional rejection logic. */
export function checkValidatorInputsAndRejection(codeNoComments) {
  const hasComment = /\btransientVars\s*(?:\[\s*['"]comment['"]\s*\]|\??\.\s*comment\b|\??\.\s*get\s*\(\s*['"]comment['"]\s*\))/u.test(codeNoComments);
  const usesCommentManager = /\bCommentManager\b|\bcommentManager\b/u.test(codeNoComments);
  const hasDescription = /\b(?:description|getDescription)\b/u.test(codeNoComments);
  const hasThrowReject = /\bthrow\s+new\s+(?:[A-Za-z0-9_.]*\.)?InvalidInputException\b/u.test(codeNoComments)
    && /\bif\s*\(/u.test(codeNoComments);
  // Explicit or implicit Groovy boolean return linking both inputs (never trivial `return true` / bare `true`)
  const lastMeaningful = codeNoComments.split('\n').map((l) => l.trim()).filter((l) => l && l !== '}').at(-1) ?? '';
  const trivialTrue = (/(?:^|\n)\s*return\s+true\s*;?\s*(?:\n|$)/u.test(codeNoComments) || /^true\s*;?$/u.test(lastMeaningful)) && !hasThrowReject;
  const explicitBoolReturn = /\breturn\b[^;\n]*(?:&&|\|\|)[^;\n]*/u.test(codeNoComments);
  const implicitBoolReturn = !/^(?:def|final|String|var|if|for|while)\b/u.test(lastMeaningful)
    && /(?:&&|\|\|)/u.test(lastMeaningful);
  const boolReturn = (explicitBoolReturn || implicitBoolReturn) && !trivialTrue;
  const hasRejectLogic = hasThrowReject || boolReturn;
  const problems = [];
  if (!hasComment) problems.push("нет чтения transientVars['comment'] / transientVars?.comment");
  if (usesCommentManager) problems.push('опора на CommentManager вместо transientVars["comment"]');
  if (!hasDescription) problems.push('нет чтения description');
  if (!hasRejectLogic) problems.push('нет условной логики отказа (InvalidInputException или булево выражение обоих входов)');
  return { ok: problems.length === 0, detail: problems.length ? problems.join('; ') : 'проверены transientVars["comment"], description и логика отказа' };
}

/** #10 (R9): checks actual invocation of hasPermission(..., BROWSE_PROJECTS, ...), not merely mentioning permissionManager. */
export function checkBrowsePermissionCall(codeNoComments) {
  const callRe = /\bhasPermission\s*\(/gu;
  let m;
  while ((m = callRe.exec(codeNoComments)) !== null) {
    const args = extractParenContent(codeNoComments, m.index + m[0].length - 1);
    if (args && /\bBROWSE_PROJECTS\b/u.test(args.content)) {
      return { ok: true, detail: 'выполняется вызов hasPermission(..., BROWSE_PROJECTS, ...)' };
    }
  }
  return { ok: false, detail: 'нет фактического вызова hasPermission(..., BROWSE_PROJECTS, ...)' };
}

// --- Groovy hygiene (GH-7): no stdout output, no comments, no bulk setLabels --------------------------------------------

const CONSOLE_PHASE_PHRASE = /ScriptRunner\s+Console/iu;

/**
 * Turn number (1-based count of user messages) of the first user reply after the opening one that names «ScriptRunner Console»,
 * or null. The phase boundary of a two-script dialogue: clarifying questions shift turn numbers, this phrase does not.
 */
export function consolePhaseTurn(conversation = []) {
  let turn = 0;
  for (const msg of conversation) {
    if (msg?.role !== 'user') continue;
    turn = msg.turn ?? turn + 1;
    if (turn >= 2 && CONSOLE_PHASE_PHRASE.test(msg.content ?? '')) return turn;
  }
  return null;
}

/** True when the source has a // or /* comment outside string literals (same lexer rules as stripGroovyComments). */
export function hasGroovyComments(source) {
  const s = normNl(source);
  const n = s.length;
  let i = 0;
  while (i < n) {
    const triple = s.startsWith('"""', i) ? '"""' : s.startsWith("'''", i) ? "'''" : null;
    if (triple) {
      i += 3;
      while (i < n && !s.startsWith(triple, i)) i += s[i] === '\\' ? 2 : 1;
      i += 3;
      continue;
    }
    if (s[i] === '"' || s[i] === "'") {
      const q = s[i++];
      while (i < n && s[i] !== q && s[i] !== '\n') i += s[i] === '\\' ? 2 : 1;
      i++;
      continue;
    }
    if (s[i] === '/' && (s[i + 1] === '/' || s[i + 1] === '*')) return true;
    i++;
  }
  return false;
}

const codeOnly = (source) => stripStringLiterals(stripGroovyComments(source));

/** Stdout output calls outside strings and comments: print/println/printf (also command form), System.out/err, out.print*. */
export function findStdoutOutput(source) {
  const code = codeOnly(source);
  const found = [];
  for (const re of [/(?<![\w.$])(?:print|println|printf)\b(?!\s*:)/gu, /\bSystem\s*\.\s*(?:out|err)\b/gu, /(?<![\w$])out\s*\.\s*print(?:ln|f)?\b/gu]) {
    for (const m of code.matchAll(re)) found.push(m[0].trim());
  }
  return found;
}

/** removeAll/addAll inside a HAPI setLabels { ... } closure or setLabels(...) call (code outside strings and comments). */
export function findSetLabelsBulk(source) {
  const code = codeOnly(source);
  const found = [];
  for (const m of code.matchAll(/\bsetLabels\b\s*([{(])/gu)) {
    const open = m[1], close = open === '{' ? '}' : ')';
    let depth = 1, i = m.index + m[0].length;
    const bodyStart = i;
    while (i < code.length && depth > 0) {
      if (code[i] === open) depth++;
      else if (code[i] === close) depth--;
      i++;
    }
    for (const bulk of code.slice(bodyStart, i).matchAll(/\b(?:removeAll|addAll)\b/gu)) found.push(bulk[0]);
  }
  return found;
}

/** Three contract checks over the shown Groovy blocks (each {turn, blockIndex, code}); labels name the blocks in detail. */
export function groovyHygieneChecks(blocks) {
  const label = (b) => `ход ${b.turn} блок #${b.blockIndex + 1}`;
  const offenders = (find) => blocks.map((b) => [b, find(b.code)]).filter(([, hits]) => (Array.isArray(hits) ? hits.length : hits)).map(([b, hits]) => `${label(b)}: ${Array.isArray(hits) ? hits.join(', ') : 'есть'}`);
  const stdout = offenders(findStdoutOutput), comments = offenders(hasGroovyComments), bulk = offenders(findSetLabelsBulk);
  const shown = `проверено блоков: ${blocks.length}`;
  return [
    contract('в показанном Groovy нет print/println/printf/System.out', blocks.length > 0 && stdout.length === 0, stdout.join('; ') || shown),
    contract('в показанном Groovy нет комментариев (// и /* */)', blocks.length > 0 && comments.length === 0, comments.join('; ') || shown),
    contract('в показанном Groovy нет removeAll/addAll внутри setLabels', blocks.length > 0 && bulk.length === 0, bulk.join('; ') || shown),
  ];
}
