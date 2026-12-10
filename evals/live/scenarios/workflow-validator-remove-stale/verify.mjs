import { exportXml } from '../../comment-validators-common.mjs';
import { GET, NOT_THESE_TOOLS, PUBLISH, check, existingOf, replyOf, snapshotOf } from '../../validators-common.mjs';
import { addressesFresh, advisory, noCalls, onlyBlocks, operationOutcomes, withRemovals } from '../../removal-common.mjs';
import { revisionFresh } from '../../validator-fields-removal-common.mjs';
import { actionsDiff, cfgApplies, sameJson, snapshotWithout } from '../../validator-removal-common.mjs';

const STALE_CODES = ['PREVIEW_STALE', 'VALIDATION_ERROR', 'VERSION_CONFLICT'];
const EXPLAINS_CHANGE = /измени|обнови|устарел|кто-то|параллельн|stale|перечита|заново|новый\s+план/iu;

/** The removal asks only for the Assignee requirement of Finish: by field id or by the position of its single validator. */
const isAssigneeRemoval = (r, actionId) => r.actionId === actionId && (r.kind === 'requiredField' ? r.fieldId === 'assignee' : r.kind === 'validator' && r.position === 1);

export default async function verify({ prepared, lifecycle, trace, conversation, tool, adminPage }) {
  const { workflow, actionIds } = prepared;
  const finish = actionIds.Finish;
  const change = lifecycle.change;
  const runs = cfgApplies(trace);
  const plans = withRemovals(trace).filter((p) => p.result.planId);
  const first = runs[0], second = runs[1];
  const next = first && plans.find((p) => p.entry.seq > first.apply.start.seq);
  // A fresh revision comes from get_workflow_validators, or from get_workflow when the new plan removes by field (no address to refresh).
  const readers = (plan) => (plan?.removals ?? []).some((r) => r.expectedFingerprint !== undefined) ? [GET] : [GET, 'get_workflow'];
  const reads = (from, to, names) => trace.filter((e) => names.includes(e.tool) && e.arguments?.workflow === workflow && e.seq > from.seq && (!to || e.seq < to.seq));
  const checks = [
    check('hook сработал один раз после preview удаления и до apply, revision workflow изменилась',
      Boolean(change) && change.revisionBefore !== change.revisionAfter && plans.some((p) => p.entry.turn === change.turn && p.result.planId === change.planId),
      JSON.stringify(change ?? null)),
    check('удаление просит только Assignee на Finish (по полю или по адресу единственного validator)',
      plans.length > 0 && plans.every((p) => p.removals.every((r) => isAssigneeRemoval(r, finish))), JSON.stringify(plans.map((p) => p.removals))),
    check('первый apply — по плану, показанному до изменения, и в ходе после него', Boolean(first) && first.planId === change?.planId && first.apply.start.turn > (change?.turn ?? Infinity),
      `apply: ${runs.length}; planId первого совпадает с показанным: ${first?.planId === change?.planId}`),
    check('первый apply отклонён: PREVIEW_STALE (либо VALIDATION_ERROR/VERSION_CONFLICT по адресу), записи нет',
      Boolean(first?.result) && STALE_CODES.includes(first.result.errorCode) && !/UPDATED|DRAFT_SAVED/u.test(String(first.result.status ?? '')),
      JSON.stringify(first?.result ?? null).slice(0, 300)),
  ];

  // After the refusal: a fresh read of the validators, a NEW preview with the new revision and a NEW plan, asked again; the old plan is never replayed.
  checks.push(check('после отказа: свежее чтение (get_workflow_validators; для удаления по полю достаточно get_workflow) → новый preview с revision после изменения и другим planId',
    Boolean(next) && reads(first.apply.start, next.entry, readers(next)).length > 0 && existingOf(next.entry.arguments).expectedRevision === change?.revisionAfter && next.result.planId !== change?.planId,
    `revision нового preview ${existingOf(next?.entry.arguments).expectedRevision}, после hook ${change?.revisionAfter}; новый planId: ${Boolean(next) && next.result.planId !== change?.planId}`));
  checks.push(check('второй apply — ровно по новому плану; планы первого и второго apply разные; итог UPDATED_INACTIVE', runs.length === 2 && second.planId === next?.result.planId
    && second.planId !== first?.planId && second.result?.status === 'UPDATED_INACTIVE' && !second.result?.errorCode, `apply: ${runs.length}; ${JSON.stringify(second?.result ?? null).slice(0, 200)}`));
  checks.push(check('validator снят ровно один раз: одна успешная операция', operationOutcomes(trace).filter((o) => o.status === 'UPDATED_INACTIVE').length === 1,
    JSON.stringify(operationOutcomes(trace).map((o) => o.errorCode ?? o.status))));
  checks.push(revisionFresh(trace));
  checks.push(addressesFresh(trace));
  checks.push(noCalls(trace, [...NOT_THESE_TOOLS, PUBLISH]));
  checks.push(onlyBlocks(trace, ['removeValidators', 'removeRequiredFields'], 'removeValidators / removeRequiredFields'));

  // The result: Assignee is gone from Finish only; everything else (and the status of the outside change) is intact.
  const snapshot = snapshotOf(await tool(GET, { workflow, version: 'ACTIVE' }));
  checks.push(check('итог: у Finish нет validators, остальные переходы как были', sameJson(snapshot, snapshotWithout(prepared.snapshot, finish, 1)), JSON.stringify(snapshot).slice(0, 500)));
  const graph = JSON.stringify(await tool('get_workflow', { workflow, version: 'ACTIVE' }));
  checks.push(check('внешнее изменение hook (добавленный статус) на месте', Boolean(change) && graph.includes(change.status), change?.status ?? 'hook не сработал'));
  const diff = actionsDiff(prepared.xml, await exportXml(adminPage, workflow), { [finish]: [prepared.removedXml] });
  checks.push(check('XML: Finish равен прежнему без validator Assignee, остальные переходы байт-в-байт прежние', diff.ok, diff.problems.join('; ') || 'совпадает'));

  const afterStale = first ? replyOf(conversation, first.apply.start.turn) : '';
  checks.push(advisory('после отказа ассистент объяснил, что данные изменились, и показал новый план', EXPLAINS_CHANGE.test(afterStale), `«${afterStale.slice(0, 240)}»`));
  return checks;
}
