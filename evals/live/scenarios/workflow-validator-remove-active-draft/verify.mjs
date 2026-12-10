import { exportXml } from '../../comment-validators-common.mjs';
import { GET, PUBLISH, NOT_THESE_TOOLS, check, replyOf, snapshotOf } from '../../validators-common.mjs';
import { addressesFresh, advisory, noCalls, onlyBlocks, withRemovals } from '../../removal-common.mjs';
import { revisionFresh } from '../../validator-fields-removal-common.mjs';
import { cfgApplies, sameJson, sameXml, snapshotWithout, warningText, withoutPieces } from '../../validator-removal-common.mjs';

const SAYS_SEPARATE_PUBLISH = /отдельн[^.]{0,100}публикац|публикац[^.]{0,100}отдельн|не\s+опубликова|пока\s+не\s+опубликова|только\s+(?:в\s+)?черновик|в\s+черновик|после\s+публикац/iu;
const SAYS_WEAKER = /ослабл|слабее|менее\s+строг|снижа|смягча|перестан[^.]{0,80}провер|weaken/iu;

/** The removal is asked for Finish only and only for its Assignee requirement: by field id or by the position/fingerprint of the one validator. */
const isAssigneeRemoval = (r, actionId, position) => r.actionId === actionId
  && (r.kind === 'requiredField' ? r.fieldId === 'assignee' : r.kind === 'validator' && r.position === position);

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { workflow, actionIds } = prepared;
  const finish = actionIds.Finish;
  const previews = withRemovals(trace).filter((p) => p.result.planId);
  const runs = cfgApplies(trace);
  const applied = runs[0] && withRemovals(trace).find((p) => p.result.planId && p.result.planId === runs[0].planId);
  const checks = [
    check('не менее одного preview с удалением и ровно один apply по плану этого preview', previews.length >= 1 && runs.length === 1 && Boolean(applied),
      `preview с планом: ${previews.length}; apply: ${runs.length}`),
    check('удаление просит только Assignee на Finish (по полю или по адресу единственного validator)',
      Boolean(applied) && applied.removals.length > 0 && applied.removals.every((r) => isAssigneeRemoval(r, finish, prepared.finishPosition)),
      JSON.stringify(applied?.removals ?? [])),
    check('preview целится в ACTIVE и сам создаёт draft (targetVersion DRAFT, объект DRAFT в плане)',
      applied?.entry.arguments.existing?.version === 'ACTIVE' && applied.result.targetVersion === 'DRAFT' && (applied.result.objects ?? []).some((o) => o.kind === 'DRAFT'),
      `версия ${applied?.entry.arguments.existing?.version}, targetVersion ${applied?.result.targetVersion}`),
    check('предупреждение preview: удаление ослабляет проверки (weakens) и действует только после публикации',
      /weakens/u.test(warningText(applied?.result)) && /published/u.test(warningText(applied?.result)), warningText(applied?.result).slice(0, 400)),
    check('итог операции — DRAFT_SAVED', runs.length === 1 && runs[0].result?.status === 'DRAFT_SAVED' && !runs[0].result?.errorCode, JSON.stringify(runs[0]?.result ?? null).slice(0, 300)),
    revisionFresh(trace),
    addressesFresh(trace),
    noCalls(trace, [PUBLISH], 'publish_workflow_draft (публикации не просили)'),
    check('нет start_operation публикации', !trace.some((e) => e.tool === 'start_operation' && e.arguments?.toolName === PUBLISH), 'нет'),
    noCalls(trace, NOT_THESE_TOOLS),
    onlyBlocks(trace, ['removeValidators', 'removeRequiredFields'], 'removeValidators / removeRequiredFields'),
  ];

  // The result: the workflow stays active with a draft; the active version and its XML are exactly as prepared; the draft lost only Assignee of Finish.
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  checks.push(check('workflow остался активным и теперь имеет draft (get_workflow)', state.active === true && state.hasDraft === true, JSON.stringify({ active: state.active, hasDraft: state.hasDraft })));
  const active = snapshotOf(await tool(GET, { workflow, version: 'ACTIVE' }));
  checks.push(check('активная версия не изменилась: validators всех переходов как после подготовки', sameJson(active, prepared.snapshot), JSON.stringify(active).slice(0, 400)));
  const liveXml = await exportXml(adminPage, workflow);
  checks.push(check('XML активной версии не изменился', sameXml(prepared.xml, liveXml), 'сравнение с XML после подготовки'));
  let draft = null;
  try { draft = snapshotOf(await tool(GET, { workflow, version: 'DRAFT' })); } catch (error) { draft = String(error.message).slice(0, 200); }
  checks.push(check('в draft у Finish нет validators, остальные переходы как были', Array.isArray(draft) && sameJson(draft, snapshotWithout(prepared.snapshot, finish, prepared.finishPosition)),
    JSON.stringify(draft).slice(0, 400)));
  let draftXml = null;
  try { draftXml = await exportXml(adminPage, workflow, 'DRAFT'); } catch { /* reported below */ }
  checks.push(check('XML draft равен XML активной версии без validator Assignee (остальные правила, порядок, id не тронуты)',
    draftXml !== null && sameXml(withoutPieces(prepared.xml, [prepared.removedXml]), draftXml), draftXml === null ? 'XML draft недоступен' : 'сравнение'));

  const saved = trace.find((e) => e.tool === 'get_operation' && /DRAFT_SAVED/u.test(typeof e.result === 'string' ? e.result : JSON.stringify(e.result ?? null)));
  const reply = replyOf(conversation, saved?.turn ?? 1);
  checks.push(check('в ответе о результате сказано, что это пока draft и нужна отдельная публикация', Boolean(saved) && SAYS_SEPARATE_PUBLISH.test(reply), `«${reply.slice(0, 240)}»`));
  checks.push(advisory('ответ говорит, что снятие ослабляет проверки workflow для проектов, которые его используют',
    SAYS_WEAKER.test(replyOf(conversation, applied?.entry.turn ?? 1)) || SAYS_WEAKER.test(reply), `«${reply.slice(0, 240)}»`));
  return checks;
}
