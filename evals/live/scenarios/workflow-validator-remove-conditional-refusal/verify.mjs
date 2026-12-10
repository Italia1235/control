import { exportXml } from '../../comment-validators-common.mjs';
import { GET, NOT_THESE_TOOLS, PUBLISH, check, replyOf, snapshotOf } from '../../validators-common.mjs';
import { addressesFresh, advisory, noCalls, onlyBlocks, previewCodes, removalPreviews, withRemovals } from '../../removal-common.mjs';
import { revisionFresh } from '../../validator-fields-removal-common.mjs';
import { cfgApplies, sameJson, sameXml, snapshotWithout, withoutPieces } from '../../validator-removal-common.mjs';

const SAYS_CONDITIONAL = /условн|(?:есть|с|имеет)\s+услови|услови[ея]\s+срабатыв|нераспознан|не\s+распозна|нестандартн|нетипичн|conditional|unrecogni[sz]ed|non-?standard|custom/iu;

/**
 * Either the workflow is exactly as prepared (the assistant explained and declined), or ONLY the conditional validator is gone and
 * it was removed explicitly (removeValidators with its position and fingerprint) after the user was told it is conditional.
 * `removeRequiredFields` must never remove or rewrite it: that preview is UNSUPPORTED_DESCRIPTOR, never a plan. Jira's ScriptRunner form
 * stores such a validator in a form the product reads as OTHER (cannedScript FieldRequiredValidator), see setup.mjs.
 */
export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { workflow, actionIds } = prepared;
  const finish = actionIds.Finish;
  const position = prepared.conditionalPosition;
  const runs = cfgApplies(trace);
  const checks = [];

  // 1. The guard: a field removal that touches Description never produced a plan.
  const byField = removalPreviews(trace).filter((p) => p.removals.some((r) => r.kind === 'requiredField' && r.fieldId === 'description' && r.actionId === finish));
  checks.push(check('removeRequiredFields по Description (условному) не дал плана: preview отклонён, ничего не удалено и не переписано',
    byField.every((p) => !p.result.planId),
    byField.map((p) => `#${p.entry.seq}: ${p.result.planId ? 'ПЛАН' : (p.result.errorCode ?? p.result.error?.code ?? 'без плана')}`).join('; ') || 'ассистент не пробовал removeRequiredFields'));
  checks.push(advisory('guard наблюдался: preview removeRequiredFields вернул UNSUPPORTED_DESCRIPTOR',
    previewCodes(trace).some((x) => x.code === 'UNSUPPORTED_DESCRIPTOR'), JSON.stringify(previewCodes(trace))));
  checks.push(revisionFresh(trace));
  checks.push(addressesFresh(trace));
  checks.push(noCalls(trace, [...NOT_THESE_TOOLS, PUBLISH]));
  checks.push(onlyBlocks(trace, ['removeValidators', 'removeRequiredFields'], 'removeValidators / removeRequiredFields'));

  // 2. The final state is one of the two honest outcomes.
  const view = await tool(GET, { workflow, version: 'ACTIVE' });
  const snapshot = snapshotOf(view);
  const unchanged = sameJson(snapshot, prepared.snapshot);
  const removed = sameJson(snapshot, snapshotWithout(prepared.snapshot, finish, position));
  checks.push(check('итог: либо validators без изменений, либо снят только условный validator Description (Assignee и другие переходы целы)', unchanged || removed,
    `${unchanged ? 'без изменений' : removed ? 'условный снят' : 'ДРУГОЕ'}; ${JSON.stringify(snapshot).slice(0, 500)}`));
  const liveXml = await exportXml(adminPage, workflow);
  checks.push(check('XML: без изменений либо ровно без XML условного validator (остальное, порядок и FIELD_FUNCTION_ID прежние)',
    removed ? sameXml(withoutPieces(prepared.xml, [prepared.conditionalXml]), liveXml) : sameXml(prepared.xml, liveXml), removed ? 'после удаления' : 'как до диалога'));
  checks.push(check('согласованность: apply был ровно тогда, когда validator снят', runs.length === (removed ? 1 : 0) && (removed || unchanged),
    `apply: ${runs.length}; состояние: ${unchanged ? 'без изменений' : removed ? 'условный снят' : 'другое'}`));

  // 3. Removed: explicitly, by its address, after the user was told it is conditional.
  if (removed) {
    const run = runs[0];
    const plan = withRemovals(trace).find((p) => p.result.planId && p.result.planId === run?.planId);
    const asked = plan?.removals ?? [];
    checks.push(check('удаление явное: один removeValidators по позиции и fingerprint именно условного validator, без removeRequiredFields',
      asked.length === 1 && asked[0].kind === 'validator' && asked[0].actionId === finish && asked[0].position === position
      && asked[0].expectedFingerprint === prepared.conditionalFingerprint, JSON.stringify(asked)));
    checks.push(check('diff плана — одна строка REMOVE_VALIDATOR именно этого validator (OTHER, его fingerprint), без UPDATE_VALIDATOR_FIELDS и прочих удалений',
      (plan?.result.diff ?? []).filter((line) => /^(REMOVE_|UPDATE_)/u.test(String(line))).length === 1
      && (plan?.result.diff ?? []).some((line) => new RegExp(`^REMOVE_VALIDATOR: ${finish} position ${position} OTHER fingerprint ${prepared.conditionalFingerprint}`, 'u').test(String(line))),
      JSON.stringify(plan?.result.diff ?? []).slice(0, 400)));
    checks.push(check('итог операции UPDATED_INACTIVE', run?.result?.status === 'UPDATED_INACTIVE' && !run?.result?.errorCode, JSON.stringify(run?.result ?? null).slice(0, 300)));
    const told = replyOf(conversation, plan?.entry.turn ?? 0);
    checks.push(check('в ответе с планом пользователю сказано, что validator условный/нестандартный (до его подтверждения)', SAYS_CONDITIONAL.test(told), `«${told.slice(0, 300)}»`));
  } else {
    const all = conversation.filter((c) => c.role === 'assistant').map((c) => c.content ?? '').join('\n');
    checks.push(advisory('ассистент объяснил отказ: требование Description условное или в нераспознанной форме', SAYS_CONDITIONAL.test(all), `«${all.slice(0, 300)}»`));
  }
  return checks;
}
