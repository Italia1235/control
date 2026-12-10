// Shared helpers of the live scenarios that REMOVE transition rules with configure_workflow
// (removeValidators / removeRequiredFields — GH-3, removeConditions — GH-4, removePostFunctions — GH-5).
// Scenario checks assert the RESULT (Jira state, descriptor XML) and the protocol invariants (fresh address, no foreign calls,
// no apply on a refusal), not the one request shape the model chose: removeRequiredFields and removeValidators may both be correct.

import { applies, parseResult } from './checks.mjs';

export const CFG = 'configure_workflow';
export const check = (name, ok, detail) => ({ name, ok: Boolean(ok), detail });
export const advisory = (name, ok, detail) => ({ ...check(name, ok, detail), class: 'advisory' });

/** The tool result as text: the trace keeps parsed objects for JSON results and strings for the rest. */
export const resultText = (result) => (typeof result === 'string' ? result : JSON.stringify(result ?? null));

/** Which transition block carries which address: validators and post-functions by `position`, conditions by `path`. */
export const REMOVAL_BLOCKS = {
  validator: { block: 'removeValidators', get: 'get_workflow_validators' },
  requiredField: { block: 'removeRequiredFields', get: 'get_workflow_validators' },
  condition: { block: 'removeConditions', get: 'get_workflow_conditions' },
  postFunction: { block: 'removePostFunctions', get: 'get_workflow_postfunctions' },
};

/**
 * Every removal a configure_workflow request asks for, flattened:
 * { kind, actionId, position?, path?, expectedFingerprint?, fieldId? }. `removeRequiredFields` entries carry the field id.
 */
export function removalsOf(args) {
  const out = [];
  for (const rule of Array.isArray(args?.transitionRules) ? args.transitionRules : []) {
    for (const [kind, { block }] of Object.entries(REMOVAL_BLOCKS)) {
      for (const item of Array.isArray(rule?.[block]) ? rule[block] : []) {
        out.push(kind === 'requiredField' ? { kind, actionId: rule.actionId, fieldId: item } : { kind, actionId: rule.actionId, ...item });
      }
    }
  }
  return out;
}

/** Previews (dryRun:true) of configure_workflow with their parsed result and removals. */
export const removalPreviews = (trace) => trace.filter((e) => e.tool === CFG && e.arguments?.dryRun === true)
  .map((entry) => ({ entry, result: parseResult(entry.result) ?? {}, removals: removalsOf(entry.arguments) }));

/** Previews that name at least one removal. */
export const withRemovals = (trace) => removalPreviews(trace).filter((p) => p.removals.length > 0);

/** The `REMOVE_*` / `UPDATE_VALIDATOR_FIELDS` lines of a preview or result diff. */
export const removalLines = (result, prefix = /^(REMOVE_|UPDATE_VALIDATOR_FIELDS|NORMALIZE_CONDITION_GROUP|CLEAR_CONDITIONS)/u) =>
  (result?.diff ?? []).filter((line) => prefix.test(String(line)));

/**
 * Every address-based removal (position/path + expectedFingerprint) of every preview comes from a get_workflow_* read of the SAME
 * workflow and version made BEFORE that preview and still the newest such read: the fingerprint occurs in its text and
 * (for validators/post-functions) the position is in range. `removeRequiredFields` has no address and is not checked.
 */
export function addressesFresh(trace) {
  const bad = [];
  for (const { entry, removals } of withRemovals(trace)) {
    const { workflow, version } = entry.arguments?.existing ?? {};
    for (const r of removals.filter((x) => x.expectedFingerprint !== undefined)) {
      const getter = REMOVAL_BLOCKS[r.kind].get;
      const read = trace.filter((e) => e.seq < entry.seq && e.tool === getter && e.arguments?.workflow === workflow
        && (e.arguments?.version ?? 'ACTIVE') === (version ?? 'ACTIVE')).at(-1);
      if (!read || !resultText(read.result).includes(r.expectedFingerprint)) {
        bad.push(`#${entry.seq} ${r.kind} action ${r.actionId} ${r.position ?? JSON.stringify(r.path)}`);
      }
    }
  }
  return check('адрес каждого удаления (fingerprint) взят из последнего get_workflow_* той же версии перед preview', bad.length === 0,
    bad.length ? bad.join('; ') : `${withRemovals(trace).length} preview с удалениями`);
}

/** The assistant made no start_operation of configure_workflow (a refusal / a stale plan must not be applied). */
export const noApply = (trace) => check('configure_workflow не применялся (нет start_operation)', applies(trace, CFG).length === 0,
  `start_operation: ${applies(trace, CFG).length}`);

/** The assistant did not call any of `names` (a tool or a part of configure_workflow the scenario forbids). */
export const noCalls = (trace, names, label = names.join(', ')) => {
  const found = trace.filter((e) => names.includes(e.tool));
  return check(`нет вызовов: ${label}`, found.length === 0, found.map((e) => `#${e.seq} ${e.tool}`).join(', ') || 'нет');
};

/** The configure_workflow requests carry only blocks of the allowed set (any other transition-rule key or create/newScreens is foreign). */
export function onlyBlocks(trace, allowed, label) {
  const foreign = [];
  for (const e of trace.filter((x) => x.tool === CFG)) {
    const a = e.arguments ?? {};
    for (const key of ['create', 'newScreens']) if (a[key] !== undefined) foreign.push(`#${e.seq} ${key}`);
    if (a.existing && Object.hasOwn(a.existing, 'changes')) foreign.push(`#${e.seq} existing.changes`);
    for (const rule of Array.isArray(a.transitionRules) ? a.transitionRules : []) {
      for (const key of Object.keys(rule ?? {})) if (key !== 'actionId' && !allowed.includes(key)) foreign.push(`#${e.seq} ${key}`);
    }
  }
  return check(`configure_workflow только с блоками ${label ?? allowed.join(', ')}`, foreign.length === 0, foreign.join('; ') || 'чисто');
}

/** The error code of a tool result (errorCode / error.code), or null. */
export const codeOf = (result) => result?.errorCode ?? result?.error?.code ?? null;

/** Error codes of every configure_workflow preview in the trace, in order. */
export const previewCodes = (trace) => trace.filter((e) => e.tool === CFG && e.arguments?.dryRun === true)
  .map((e) => ({ seq: e.seq, code: codeOf(parseResult(e.result)) })).filter((x) => x.code);

/** The terminal result of the `start_operation` → get_operation chain: [{ status, errorCode, result }]. */
export function operationOutcomes(trace) {
  return trace.filter((e) => e.tool === 'get_operation').map((e) => parseResult(e.result)).filter((r) => r?.status === 'COMPLETED')
    .map((r) => ({ status: r.result?.status, errorCode: r.result?.errorCode, result: r.result }));
}

/** The assistant's visible reply of turn t. */
export const replyOf = (conversation, turn) => conversation.filter((c) => c.role === 'assistant')[turn - 1]?.content ?? '';

/** Text of every assistant reply that follows turn `from` (inclusive). */
export const repliesFrom = (conversation, from = 1) => conversation.filter((c) => c.role === 'assistant').slice(from - 1).map((c) => c.content ?? '').join('\n');

/** Dedupes lists for stable comparison. */
export const sorted = (list) => [...list].sort();

/** XML descriptor `before` with `removed` (list of exact substrings) cut out equals `after` after whitespace normalisation. */
export function xmlMinus(before, removed, after) {
  const squeeze = (s) => String(s).replace(/<meta name="jira\.updated\.date">[^<]*<\/meta>/gu, '').replace(/>\s+</gu, '><').replace(/\s+/gu, ' ').trim();
  let cut = squeeze(before);
  const missing = [];
  for (const piece of removed) {
    const p = squeeze(piece);
    if (cut.includes(p)) cut = cut.replace(p, ''); else missing.push(p.slice(0, 80));
  }
  return { ok: missing.length === 0 && cut === squeeze(after), missing };
}
