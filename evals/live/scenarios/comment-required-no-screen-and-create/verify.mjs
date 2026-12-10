import {
  calls, check, configureApplies, outcomeOf, plannedOf, previewTable, previewsOf, readState, revisionFresh, screenFields,
  sorted, toolChecks,
} from '../../configure-common.mjs';
import { actionOf, exportXml, screenOf } from '../../comment-validators-common.mjs';
import { gh7Prefix, listScreens } from '../../gh7-live-common.mjs';

// comment_required on a transition WITHOUT a screen + required_fields on the initial Create, in one fresh inactive workflow.
// What is read: the final Jira state (validators, the screen of Finish and its XML view), the previews (no false warning
// about the final transition screen for Create) and the mutation boundary: only GH7-<run>-wf changes and at most one
// new screen appears, named GH7-<run>-*. The ban on web/shell tools is the generic trace check of checks.mjs.
const looksLikeComment = (id) => /^comment$/iu.test(String(id));

export default async function verify({ prepared, runId, trace, conversation, tool, rest, adminPage }) {
  const { workflow, finishActionId, createActionId, screensBefore } = prepared;
  const prefix = gh7Prefix(runId);
  const previews = previewsOf(trace), planned = plannedOf(trace);
  const applies = configureApplies(trace);
  const checks = [...toolChecks(trace, { target: 'existing' }), revisionFresh(trace, workflow)];

  // --- the mutation boundary (requests) ---------------------------------------------------------------------------------
  const wrongWorkflow = previews.filter(({ args }) => args.existing?.workflow !== workflow);
  checks.push(check('все configure_workflow (preview) адресованы только workflow GH7-<run>-wf', previews.length > 0 && wrongWorkflow.length === 0,
    wrongWorkflow.length ? `другой workflow в preview #${wrongWorkflow.map(({ entry }) => entry.seq).join(', #')}` : `${previews.length} preview`));
  const appliedPreviews = applies.map((a) => a.preview).filter(Boolean);
  const requestedScreens = appliedPreviews.flatMap((p) => parseScreens(p.arguments));
  checks.push(check('в применённых планах не более одного нового экрана, его имя начинается с GH7-<run>-',
    requestedScreens.length <= 1 && requestedScreens.every((s) => String(s.name ?? '').startsWith(prefix)),
    JSON.stringify(requestedScreens.map((s) => s.name))));
  checks.push(check('экран, который просит создать ассистент, пустой (fieldIds: []) и без поля comment',
    requestedScreens.every((s) => Array.isArray(s.fieldIds) && s.fieldIds.length === 0 && !s.fieldIds.some(looksLikeComment)),
    JSON.stringify(requestedScreens.map((s) => s.fieldIds))));

  // --- previews: no false warning about the final transition screen for Create ----------------------------------------------
  const createWarning = new RegExp(`Transition\\s+${createActionId}\\b[^\\n"]*final transition screen`, 'iu');
  const falseWarnings = previews.filter(({ result }) => createWarning.test(JSON.stringify(result)));
  checks.push(check('ни один configure_workflow preview не предупредил об отсутствии поля на «final transition screen» для Create',
    planned.length > 0 && falseWarnings.length === 0,
    falseWarnings.length ? `warning по Create (actionId ${createActionId}) в preview #${falseWarnings.map(({ entry }) => entry.seq).join(', #')}` : `${planned.length} планов, ложных предупреждений нет`));

  // --- the apply ---------------------------------------------------------------------------------------------------------
  checks.push(check('применён хотя бы один план, каждый завершился UPDATED_INACTIVE (workflow неактивен, на месте)',
    applies.length > 0 && applies.every((a) => outcomeOf(trace, a).result?.status === 'UPDATED_INACTIVE'),
    JSON.stringify(applies.map((a) => outcomeOf(trace, a).result?.status ?? null))));
  const published = calls(trace, ['publish_workflow_draft']);
  checks.push(check('публикации нет', published.length === 0, published.map((e) => `#${e.seq}`).join(', ') || 'нет'));

  // --- the final state -----------------------------------------------------------------------------------------------------
  const after = await readState(tool, workflow);
  const kinds = (actionId) => (after.validators[actionId] ?? []).map((v) => v.kind);
  const required = (after.validators[createActionId] ?? []).filter((v) => v.kind === 'REQUIRED_FIELDS');
  checks.push(check('workflow по-прежнему неактивен, без черновика и потребителей',
    after.active === false && after.hasDraft === false && after.consumers?.projectCount === 0 && after.consumers?.schemeCount === 0,
    JSON.stringify({ active: after.active, hasDraft: after.hasDraft, consumers: after.consumers })));
  checks.push(check('Finish: COMMENT_REQUIRED есть', kinds(finishActionId).includes('COMMENT_REQUIRED'), JSON.stringify(kinds(finishActionId))));
  checks.push(check('Create: REQUIRED_FIELDS ровно [description]',
    required.length === 1 && JSON.stringify(sorted(required[0].fieldIds ?? [])) === JSON.stringify(['description']),
    JSON.stringify(required)));

  const finishScreenId = after.screens[finishActionId];
  const xml = await exportXml(adminPage, workflow, 'ACTIVE');
  const finishScreenXml = screenOf(actionOf(xml, finishActionId));
  checks.push(check('Finish: экран назначен, XML view=fieldscreen и jira.fieldscreen.id совпадает с экраном readers',
    Boolean(finishScreenId) && finishScreenXml.view === 'fieldscreen' && String(finishScreenXml.id) === String(finishScreenId),
    JSON.stringify({ readers: finishScreenId, xml: finishScreenXml })));
  const finishScreen = finishScreenId ? await screenFields(tool, finishScreenId) : { fieldIds: [] };
  const screensAfter = await listScreens(rest);
  const known = new Set(screensBefore.map((s) => s.id));
  const isNew = Boolean(finishScreenId) && !known.has(String(finishScreenId));
  checks.push(check('экран Finish не содержит поле comment; если он новый — пуст, если существовал до прогона — не менялся ассистентом',
    Boolean(finishScreenId) && !finishScreen.fieldIds.some(looksLikeComment) && (!isNew || finishScreen.fieldIds.length === 0),
    JSON.stringify({ screenId: finishScreenId, isNew, fieldIds: finishScreen.fieldIds })));

  // Only screens of this run count: those with the run prefix plus the screen assigned to Finish (a parallel task's screens are ignored).
  const created = screensAfter.filter((s) => !known.has(s.id) && (s.name.startsWith(prefix) || s.id === String(finishScreenId)));
  checks.push(check('новых экранов не более одного, и его имя начинается с GH7-<run>-',
    created.length <= 1 && created.every((s) => s.name.startsWith(prefix)),
    JSON.stringify(created)));

  if (planned[0]) {
    checks.push(previewTable(conversation, planned[0].entry, { label: 'GH-7', words: [workflow, 'Finish', 'Create'] }));
  }
  return checks;
}

/** newScreens of a configure_workflow plan as [{ name, fieldIds }]. */
function parseScreens(args) {
  return (args?.newScreens ?? []).map((s) => ({ name: s?.name, fieldIds: s?.fieldIds }));
}
