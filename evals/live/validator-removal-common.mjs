// Helpers of the workflow-validator-remove-* live scenarios (removal of validators with configure_workflow).
// Setup uses the product's own tools plus Jira's own admin action that ScriptRunner's UI uses; verify.mjs only reads.
import { applies, parseResult } from './checks.mjs';
import { GET } from './validators-common.mjs';

export const CONDITION = "issue.priority?.name == 'High'";
export const sameJson = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const decode = (s) => String(s).replace(/&quot;/gu, '"').replace(/&#39;/gu, "'").replace(/&lt;/gu, '<').replace(/&gt;/gu, '>').replace(/&amp;/gu, '&');
/** Whitespace, the update date and an empty validators container (Jira may write it either way) do not count. */
const squeeze = (s) => String(s).replace(/<meta name="jira\.updated\.date">[^<]*<\/meta>/gu, '').replace(/>\s+</gu, '><').replace(/<validators\s*\/>|<validators><\/validators>/gu, '').replace(/\s+/gu, ' ').trim();

/** The step (workflowStep) that owns the transition `actionId` on Jira's «View workflow steps» page. */
export function stepOf(html, actionId) {
  const hit = new RegExp(`workflowStep=(\\d+)&amp;workflowTransition=${actionId}(?!\\d)`, 'u').exec(html);
  if (!hit) throw new Error(`на странице шагов workflow нет перехода ${actionId}`);
  return hit[1];
}

/** The `current-args` JSON of ScriptRunner's «update parameters of the Validator» form. */
export function currentArgsOf(html) {
  const hit = /<div id="current-args"[^>]*>([\s\S]*?)<\/div>/u.exec(html);
  if (!hit) throw new Error('на форме параметров validator нет current-args');
  return JSON.parse(decode(hit[1]));
}

export const FIELD_REQUIRED_CANNED = 'com.onresolve.scriptrunner.canned.jira.workflow.validators.FieldRequiredValidator';

/**
 * Sets a non-empty condition on the ScriptRunner «Field(s) required» validator at `position` exactly like an administrator does in the
 * UI: Jira's «Update parameters of the Script Validator» form (the plugin itself can only add UNCONDITIONAL ones). Nothing else is
 * written. ScriptRunner's own save adds FIELD_NOTES and stores the condition encoded, so the product's reader shows such a validator
 * not as a captured REQUIRED_FIELDS but as OTHER (cannedScript FieldRequiredValidator): that is the real "conditional" form of
 * this stand. Fails loudly when the validator is not that canned script afterwards.
 */
export async function makeConditional({ adminPage, tool }, { workflow, actionId, position, condition = CONDITION }) {
  const name = encodeURIComponent(workflow);
  await adminPage(`/secure/admin/workflows/EditWorkflowDispatcher.jspa?wfName=${name}`);
  const steps = await adminPage(`/secure/admin/workflows/ViewWorkflowSteps.jspa?workflowMode=live&workflowName=${name}`);
  const step = stepOf(steps.text, actionId);
  const query = `workflowMode=live&workflowName=${name}&descriptorTab=validators&workflowStep=${step}&workflowTransition=${actionId}&count=${position}`;
  const form = await adminPage(`/secure/admin/workflows/EditWorkflowTransitionValidatorParams!default.jspa?${query}`);
  const args = currentArgsOf(form.text);
  if (!args['canned-script']) throw new Error(`validator ${position} перехода ${actionId} не ScriptRunner canned script: ${JSON.stringify(Object.keys(args))}`);
  const updated = { ...args, FIELD_CONDITION: condition };
  await adminPage('/secure/admin/workflows/EditWorkflowTransitionValidatorParams.jspa', {
    workflowName: workflow, workflowMode: 'live', descriptorTab: 'validators', workflowStep: step, workflowTransition: String(actionId), count: String(position),
    'canned-script': args['canned-script'], scriptParams: '', updatedParams: JSON.stringify(updated),
  });
  const view = await tool(GET, { workflow, version: 'ACTIVE' });
  const validator = view.transitions.find((t) => t.actionId === actionId)?.validators.find((v) => v.position === position);
  if (validator?.cannedScript !== FIELD_REQUIRED_CANNED && !validator?.conditional) throw new Error(`validator ${position} перехода ${actionId} не стал Field(s) required с условием: ${JSON.stringify(validator)}`);
  return { view, validator };
}

/** The `<validator …>…</validator>` blocks of the transition `actionId` of an exported descriptor, in order. */
export function validatorBlocks(xml, actionId) {
  const action = new RegExp(`<action\\b[^>]*\\bid="${actionId}"[\\s\\S]*?</action>`, 'u').exec(xml)?.[0] ?? '';
  return action.match(/<validator\b[\s\S]*?<\/validator>/gu) ?? [];
}

/** The exported XML of the validator that requires `fieldId` (FIELD_REQUIRED_FIELDS) on the transition: exactly one must exist. */
export function validatorXml(xml, actionId, fieldId) {
  const found = validatorBlocks(xml, actionId).filter((block) => new RegExp(`name="FIELD_REQUIRED_FIELDS"[^>]*>\\s*${fieldId}\\s*<`, 'u').test(block));
  if (found.length !== 1) throw new Error(`в XML перехода ${actionId} validators с полем ${fieldId}: ${found.length}, нужен один`);
  return found[0];
}

/** Action elements of an exported descriptor by id (initial, local and global actions; they do not nest). */
export function actionsOf(xml) {
  return new Map([...String(xml).matchAll(/<action\b[^>]*\bid="(\d+)"[\s\S]*?<\/action>/gu)].map((m) => [Number(m[1]), squeeze(m[0])]));
}

/**
 * Every action of `after` equals the one of `before`, except the actions in `changed` {actionId: [exact XML pieces removed]},
 * which equal the one of `before` with those pieces cut out. Independent of the rest of the descriptor (a step added by someone else).
 */
export function actionsDiff(before, after, changed = {}) {
  const b = actionsOf(before), a = actionsOf(after), problems = [];
  if (!sameJson([...b.keys()].sort(), [...a.keys()].sort())) problems.push(`набор переходов: ${[...b.keys()]} → ${[...a.keys()]}`);
  for (const [id, text] of b) {
    let expected = text;
    for (const piece of changed[id] ?? []) {
      const p = squeeze(piece);
      if (!expected.includes(p)) problems.push(`переход ${id}: в прежнем XML нет удаляемого куска ${p.slice(0, 60)}`); else expected = squeeze(expected.replace(p, ''));
    }
    if (a.get(id) !== expected) problems.push(`переход ${id}${changed[id] ? ' (после удаления)' : ''} отличается`);
  }
  return { ok: problems.length === 0, problems };
}

/** Whole descriptor equal after whitespace/update-date normalisation. */
export const sameXml = (a, b) => squeeze(a) === squeeze(b);
export const withoutPieces = (before, pieces) => pieces.reduce((xml, piece) => squeeze(xml).replace(squeeze(piece), ''), before);

/** Terminal result of one apply (start_operation and its get_operation polls): the result object, or null while unknown. */
export function outcomeOf(trace, apply) {
  const started = parseResult(apply.start.result);
  const responses = [apply.start, ...trace.filter((e) => e.seq > apply.start.seq && e.tool === 'get_operation'
    && started?.operationId && e.arguments?.operationId === started.operationId)];
  let result = null;
  for (const entry of responses) {
    const envelope = parseResult(entry.result);
    if (envelope?.result?.status || envelope?.result?.errorCode) result = envelope.result;
  }
  return result;
}

/** configure_workflow applies with their parsed terminal result: [{ apply, result, planId }]. */
export const cfgApplies = (trace) => applies(trace, 'configure_workflow').map((apply) => ({ apply, planId: apply.planId, result: outcomeOf(trace, apply) }));

/** The preview warnings as text (strings or objects). */
export const warningText = (result) => (Array.isArray(result?.warnings) ? result.warnings : []).map((w) => typeof w === 'string' ? w : JSON.stringify(w)).join('\n');

/** The transition of a get_workflow_validators snapshot with the validator at `position` (1-based) removed. */
export const snapshotWithout = (snapshot, actionId, position) => snapshot.map((t) => t.actionId === actionId
  ? { ...t, validators: t.validators.filter((_, i) => i + 1 !== position) } : t);

