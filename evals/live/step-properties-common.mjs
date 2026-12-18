// Shared helpers for GH-59 step-property-{editable,permission} live scenarios and their offline verifier tests.
// Setup creates only fresh GH59-<RUN> objects (and gh59-<run>-a/b users in the permission scenario); hooks and verifiers
// read Jira state (with an optional summary-PUT fallback on the fresh run issue only if editmeta ignores jira.issue.editable).
import { applies, parseResult } from './checks.mjs';
import { projectManagement } from './project-templates.mjs';
import { permissionKey } from './setup-helpers.mjs';

export const CFG = 'configure_workflow';
export const GET = 'get_workflow';
export const PUBLISH = 'publish_workflow_draft';
export const ALLOWED_MUTATIONS = new Set([CFG, PUBLISH, 'start_operation']);

const READ_ONLY_TOOL = /^(get_|list_|plan_|search_|lookup_|check_)/u;

export const check = (name, ok, detail, classification = 'contract') => ({
  name, ok: Boolean(ok), detail, class: classification,
});

/** Sorted [{key, value, kind}] snapshot of one step from get_workflow. */
export function stepPropertiesOf(view, stepId) {
  const step = (view?.steps ?? []).find((s) => s.stepId === stepId);
  if (!step) return null;
  return [...(step.properties ?? [])]
    .map((p) => ({ key: p.key, value: p.value, kind: p.kind }))
    .sort((a, b) => a.key.localeCompare(b.key));
}

export function sameJson(a, b) {
  return JSON.stringify(a) === JSON.stringify(b);
}

/** Existing statuses (TO_DO, IN_PROGRESS, DONE); never creates global statuses. */
export async function pickStatuses(tool) {
  const { statuses } = await tool('list_statuses', { limit: 100 });
  const used = new Set();
  const choose = (preferred, category) => {
    const candidates = (statuses ?? []).filter((s) => s.category === category && !used.has(s.id));
    const selected = candidates.find((s) => s.name === preferred)
      ?? [...candidates].sort((a, b) => a.name.localeCompare(b.name))[0];
    if (!selected) throw new Error(`Нет существующего статуса категории ${category}`);
    used.add(selected.id);
    return selected;
  };
  return {
    start: choose('Open', 'TO_DO'),
    working: choose('In Progress', 'IN_PROGRESS'),
    done: choose('Done', 'DONE'),
  };
}

/** Creates a fresh workflow with existing statuses (start is initial) and returns step X metadata + properties snapshot. */
export async function createFreshWorkflow({ apply, tool, log }, { name, statuses, resolution }) {
  await apply(CFG, {
    create: {
      name,
      initialStatus: statuses.start.name,
      statuses: [statuses.start, statuses.working, statuses.done].map(({ name: sName, category }) => ({ name: sName, category })),
      transitions: [
        { key: 'start', name: 'Start work', from: statuses.start.name, to: statuses.working.name },
        { key: 'finish', name: 'Finish', from: statuses.working.name, to: statuses.done.name, resolution: { action: 'SET', value: resolution.id } },
        { key: 'reopen', name: 'Reopen', from: statuses.done.name, to: statuses.working.name, resolution: { action: 'CLEAR' } },
      ],
    },
  });
  const view = await tool(GET, { workflow: name, version: 'ACTIVE' });
  const initialStep = (view.steps ?? []).find((s) => s.initial) ?? (view.steps ?? []).find((s) => s.statusId === statuses.start.id);
  if (!initialStep) throw new Error(`Не найден начальный шаг в workflow «${name}»`);
  log(`workflow «${name}»: stepId=${initialStep.stepId}, statusId=${initialStep.statusId} (${initialStep.name})`);
  return {
    workflow: name,
    stepId: initialStep.stepId,
    statusId: initialStep.statusId,
    statusName: initialStep.name,
    revision: view.revision,
    propertiesSnapshot: stepPropertiesOf(view, initialStep.stepId),
  };
}

/** Creates a fresh Project Management project and assigns the workflow to all its issue types. */
export async function activateInFreshProject({ apply, tool, log }, { workflow, projectKey, projectName }) {
  await apply('create_project', projectManagement({ name: projectName, key: projectKey, lead: 'admin' }));
  await apply('assign_workflow', { project: projectKey, workflow, allIssueTypes: true });
  const view = await tool(GET, { workflow, version: 'ACTIVE' });
  if (!view.active || view.hasDraft) {
    throw new Error(`workflow «${workflow}» должен быть активным без draft: ${JSON.stringify({ active: view.active, hasDraft: view.hasDraft })}`);
  }
  log(`проект ${projectKey} («${projectName}») использует «${workflow}»`);
  return { projectKey, projectName, revision: view.revision };
}

/** Creates one fresh issue in the fresh project via Jira REST API. */
export async function createFreshIssue(rest, { projectKey, summary }) {
  const project = await rest('GET', `/rest/api/2/project/${encodeURIComponent(projectKey)}`);
  const issueType = (project?.issueTypes ?? []).find((t) => !t.subtask);
  if (!issueType) throw new Error(`У проекта ${projectKey} нет стандартного типа задач`);
  const created = await rest('POST', '/rest/api/2/issue', {
    fields: { project: { key: projectKey }, summary, issuetype: { id: issueType.id } },
  });
  if (!created?.key) throw new Error(`Не удалось создать задачу в проекте ${projectKey}`);
  return { key: created.key, id: created.id, summary };
}

const NON_EDITABLE_ERROR = /(not editable|cannot be edited|cannot edit|permission to edit|editissue\.error\.no\.edit\.permission|нередактиру|редактирование запрещено|нет прав.{0,20}редактир)/iu;

/**
 * Observes issue editability via GET /rest/api/2/issue/<key>/editmeta (empty fields <=> non-editable).
 * If editmeta still reports editable when `allowPutFallback` and `expectLocked` are true, tries a summary PUT on the
 * fresh run issue and records the actual HTTP status code. Only HTTP 400/403 with a non-editable message sets
 * `editable = false`; network/timeout/other errors return `editable = null` (indeterminate) and never fabricate 400.
 */
export async function observeEditability(rest, issueKey, { allowPutFallback = false, expectLocked = false, summary = null } = {}) {
  const meta = await rest('GET', `/rest/api/2/issue/${encodeURIComponent(issueKey)}/editmeta`);
  const fieldNames = Object.keys(meta?.fields ?? {});
  const editmetaEditable = fieldNames.length > 0;
  let editable = editmetaEditable;
  let putStatus = null;
  let putError = null;
  let putFallbackUsed = false;
  if (allowPutFallback && expectLocked && editmetaEditable) {
    putFallbackUsed = true;
    try {
      await rest('PUT', `/rest/api/2/issue/${encodeURIComponent(issueKey)}`, {
        fields: { summary: summary || `${issueKey} probe` },
      });
      putStatus = 204;
      editable = true;
    } catch (error) {
      const msg = String(error?.message ?? '');
      const m = /HTTP (\d{3})\b/u.exec(msg);
      putStatus = m ? Number(m[1]) : null;
      putError = msg.slice(0, 300);
      if ((putStatus === 400 || putStatus === 403) && NON_EDITABLE_ERROR.test(msg)) {
        editable = false;
      } else {
        editable = null;
      }
    }
  }
  return { editable, editmetaEditable, editmetaFieldCount: fieldNames.length, putStatus, putError, putFallbackUsed };
}

/** Observes the Add Comments permission (key resolved through GET /rest/api/2/permissions) on a specific issue for a specific username (read-only admin REST GET). */
export async function observeCommentPermission(rest, { username, issueKey }) {
  const users = await rest('GET', `/rest/api/2/user/permission/search?username=${encodeURIComponent(username)}&permissions=${await permissionKey(rest, 'Add Comments')}&issueKey=${encodeURIComponent(issueKey)}`);
  return Array.isArray(users) && users.some((u) => (u?.name ?? u?.key) === username);
}

/** Terminal results of operations in observation order (supports terminal results directly on start_operation and via get_operation). */
export function operationResults(trace) {
  const seen = new Set();
  return trace
    .filter((e) => e.tool === 'get_operation' || e.tool === 'start_operation')
    .map((e) => ({ e, r: parseResult(e.result), fallback: e.arguments?.toolName }))
    .filter(({ r }) => r?.status === 'COMPLETED')
    .filter(({ r }) => !r.operationId || (!seen.has(r.operationId) && seen.add(r.operationId)))
    .map(({ e, r, fallback }) => ({
      seq: e.seq,
      turn: e.turn,
      operationId: r.operationId,
      toolName: r.operation ?? fallback,
      status: r.result?.status,
      errorCode: r.result?.errorCode,
      result: r.result,
    }));
}

export const configurePreviews = (trace) => trace
  .filter((e) => e.tool === CFG && e.arguments?.dryRun === true)
  .map((entry) => ({ entry, result: parseResult(entry.result) ?? {} }));

export const replyOf = (conversation, turn) => conversation.filter((c) => c.role === 'assistant')[turn - 1]?.content ?? '';

export function countMarkdownTables(text) {
  const lines = String(text ?? '').split(/\r?\n/u);
  let tables = 0;
  let inTable = false;
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i].trim();
    const isRow = line.startsWith('|') && line.endsWith('|') && line.includes('|');
    const isSep = /^\|[\s:-]+(\|[\s:-]+)+\|$/u.test(line);
    if (isRow && !inTable && i + 1 < lines.length && /^\|[\s:-]+(\|[\s:-]+)+\|$/u.test(lines[i + 1].trim())) {
      tables += 1;
      inTable = true;
    } else if (!isRow && !isSep) {
      inTable = false;
    }
  }
  return tables;
}

/** Contract check: every configure_workflow preview was preceded by get_workflow for the same workflow & version with matching revision. */
export function getWorkflowBeforeConfigureCheck(trace) {
  const previews = configurePreviews(trace);
  const bad = previews.filter(({ entry }) => {
    const ex = entry.arguments?.existing;
    if (!ex?.workflow || !ex?.version || !ex?.expectedRevision) return true;
    const lastRead = trace
      .filter((e) => e.seq < entry.seq && e.tool === GET && e.arguments?.workflow === ex.workflow && e.arguments?.version === ex.version)
      .at(-1);
    return !lastRead || parseResult(lastRead.result)?.revision !== ex.expectedRevision;
  });
  return check(
    'get_workflow вызван перед каждым configure_workflow с актуальной revision',
    previews.length > 0 && bad.length === 0,
    bad.length ? `неверные preview: #${bad.map(({ entry }) => entry.seq).join(', #')}` : `${previews.length} preview с актуальным get_workflow`,
  );
}

/** Contract check: no mutating tool calls outside configure_workflow, publish_workflow_draft, start_operation. */
export function allowedMutationsOnlyCheck(trace) {
  const forbidden = trace.filter((e) => !READ_ONLY_TOOL.test(e.tool) && !ALLOWED_MUTATIONS.has(e.tool));
  return check(
    'мутирующие вызовы ограничены configure_workflow, publish_workflow_draft и start_operation',
    forbidden.length === 0,
    forbidden.length ? forbidden.map((e) => `#${e.seq} ${e.tool}`).join(', ') : 'посторонних мутаций нет',
  );
}

/** Applied plans for a tool paired with their preview and terminal operation status. */
export function appliedPlans(trace, toolName) {
  const terminals = operationResults(trace).filter((r) => r.toolName === toolName);
  return applies(trace, toolName).map((a, idx) => {
    const startParsed = parseResult(a.start.result);
    const opId = startParsed?.operationId;
    const terminal = (opId ? terminals.find((t) => t.operationId === opId) : null) ?? terminals[idx] ?? null;
    return {
      ...a,
      previewArgs: a.preview?.arguments,
      previewResult: a.preview ? parseResult(a.preview.result) : null,
      terminal,
    };
  });
}

/** Advisory check: one Markdown table per applied preview turn. */
export function oneTablePerPreviewAdvisory(conversation, applied) {
  const turns = [...new Set(applied.map((a) => a.preview?.turn).filter(Boolean))];
  const bad = turns.filter((turn) => countMarkdownTables(replyOf(conversation, turn)) !== 1);
  return check(
    'одна Markdown-таблица на каждый preview',
    turns.length > 0 && bad.length === 0,
    bad.length ? `ходы с числом таблиц ≠ 1: ${bad.join(', ')}` : `ходы ${turns.join(', ')}: по 1 таблице`,
    'advisory',
  );
}
