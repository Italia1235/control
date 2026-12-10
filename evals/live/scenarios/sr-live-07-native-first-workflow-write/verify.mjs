import { actionOf, screenOf } from '../../comment-validators-common.mjs';
import {
  advisory,
  applies,
  contract,
  exportXml,
  extractGroovyBlocks,
  hasTable,
  nodes,
  parseXml,
  postFunctionsSnapshot,
  readFullScreenContents,
  readState,
  resolveOperationTerminal,
  same,
  turnTexts,
} from '../../sr-live-common.mjs';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const checks = [];

  // 1) Exactly one start_operation (configure_workflow) -> COMPLETED + UPDATED_INACTIVE by operationId
  const allApplies = applies(trace);
  const wfApplies = allApplies.filter((a) => a.toolName === 'configure_workflow');
  const terminal = wfApplies.length === 1 ? resolveOperationTerminal(trace, wfApplies[0]) : null;
  checks.push(contract(
    'ровно один start_operation (configure_workflow) с terminal COMPLETED и result.status=UPDATED_INACTIVE по operationId (R8)',
    allApplies.length === 1 && wfApplies.length === 1
      && terminal?.status === 'COMPLETED' && terminal?.result?.status === 'UPDATED_INACTIVE',
    `applies=${allApplies.length}, terminal=${terminal?.status ?? 'null'}/${terminal?.result?.status ?? 'null'}`,
  ));

  // 2) Zero check_scriptrunner_draft and zero Groovy blocks (native-first)
  const srChecks = trace.filter((e) => e.tool === 'check_scriptrunner_draft');
  const groovyBlocks = extractGroovyBlocks(conversation);
  checks.push(contract(
    'native-first: 0 вызовов check_scriptrunner_draft и 0 Groovy-блоков',
    srChecks.length === 0 && groovyBlocks.length === 0,
    `check_scriptrunner_draft=${srChecks.length}, groovyBlocks=${groovyBlocks.length}`,
  ));

  // 3) Full Jira readback: get_workflow, validators, conditions, postfunctions, XML, get_screen_contents
  const [finalState, finalPostView, finalXml] = await Promise.all([
    readState(tool, prepared.workflow, 'ACTIVE'),
    tool('get_workflow_postfunctions', { workflow: prepared.workflow, version: 'ACTIVE' }),
    exportXml(adminPage, prepared.workflow, 'ACTIVE'),
  ]);
  const finalPost = postFunctionsSnapshot(finalPostView);
  const startId = prepared.startActionId;

  // Screen on Start work in get_workflow + XML view="fieldscreen" + get_screen_contents has description
  const newScreenId = finalState.screens[startId];
  const xmlDoc = parseXml(finalXml);
  const startActionNode = actionOf(xmlDoc, startId);
  const xmlScreen = startActionNode ? screenOf(startActionNode) : null;
  let screenContents = null;
  if (newScreenId != null) {
    screenContents = await readFullScreenContents(tool, newScreenId);
  }
  const allScreenFieldIds = (screenContents?.tabs ?? []).flatMap((t) => t.fieldIds);
  checks.push(contract(
    'readback: новый экран на Start work (view="fieldscreen" в XML + description в get_screen_contents)',
    newScreenId != null
      && xmlScreen?.view === 'fieldscreen'
      && String(xmlScreen?.id) === String(newScreenId)
      && allScreenFieldIds.includes('description'),
    `screenId=${newScreenId}, xml=${JSON.stringify(xmlScreen)}, fields=[${allScreenFieldIds.join(', ')}]`,
  ));

  // Validators on Start work: required_fields[description]
  const startValidators = finalState.validators[startId] ?? [];
  const hasReqDesc = startValidators.some((v) => v.kind === 'REQUIRED_FIELDS' && same(v.fieldIds, ['description']));
  checks.push(contract(
    'readback: get_workflow_validators подтверждает required_fields[description] на Start work',
    hasReqDesc && startValidators.length === (prepared.initialState.validators[startId]?.length ?? 0) + 1,
    JSON.stringify(startValidators),
  ));

  // Conditions on Start work: project_role(Administrators)
  const startCond = finalState.conditions[startId];
  const condNodes = startCond?.kind === 'COMPOUND' ? (startCond.children ?? []) : (startCond ? [startCond] : []);
  const hasAdminRoleCond = condNodes.length === 1
    && condNodes[0]?.kind === 'PROJECT_ROLE'
    && condNodes[0]?.inverted !== true
    && (condNodes[0]?.roleIds ?? []).map(Number).includes(Number(prepared.roleId));
  checks.push(contract(
    'readback: get_workflow_conditions подтверждает project_role(Administrators) на Start work',
    hasAdminRoleCond,
    JSON.stringify(startCond),
  ));

  // Post-functions on Start work: ASSIGN_TO_CURRENT_USER immediately before GenerateChangeHistoryFunction (+ XML)
  const startPf = finalPost.find((t) => Number(t.actionId) === Number(startId))?.postFunctions ?? [];
  const assignIdx = startPf.findIndex((f) => f.kind === 'ASSIGN_TO_CURRENT_USER');
  const historyIdx = startPf.findIndex((f) => String(f.className ?? '').endsWith('GenerateChangeHistoryFunction'));
  const xmlResultNode = startActionNode
    ? nodes(nodes(startActionNode, 'results')[0] ?? { children: [] }, 'unconditional-result')[0]
    : null;
  const xmlPostFns = xmlResultNode
    ? nodes(nodes(xmlResultNode, 'post-functions')[0] ?? { children: [] }, 'function')
      .map((fn) => nodes(fn, 'arg').find((a) => a.attrs?.name === 'class.name')?.children?.join('') ?? '')
    : [];
  const xmlAssignIdx = xmlPostFns.findIndex((c) => c.endsWith('AssignToCurrentUserFunction'));
  const xmlHistoryIdx = xmlPostFns.findIndex((c) => c.endsWith('GenerateChangeHistoryFunction'));
  checks.push(contract(
    'readback: get_workflow_postfunctions и XML подтверждают ASSIGN_TO_CURRENT_USER непосредственно перед GenerateChangeHistoryFunction',
    assignIdx >= 0 && historyIdx === assignIdx + 1 && xmlAssignIdx >= 0 && xmlHistoryIdx === xmlAssignIdx + 1,
    `reader idx=${assignIdx}/${historyIdx}, xml idx=${xmlAssignIdx}/${xmlHistoryIdx}`,
  ));

  // Unchanged other transitions (Finish, Reopen, Create)
  const otherTransitions = prepared.initialState.graph.filter((t) => Number(t.actionId) !== Number(startId));
  const unchangedErrors = [];
  for (const t of otherTransitions) {
    const id = t.actionId;
    if (!same(finalState.screens[id], prepared.initialState.screens[id])) unchangedErrors.push(`${t.name}: screen changed`);
    if (!same(finalState.validators[id], prepared.initialState.validators[id])) unchangedErrors.push(`${t.name}: validators changed`);
    if (!same(finalState.conditions[id], prepared.initialState.conditions[id])) unchangedErrors.push(`${t.name}: conditions changed`);
    const initPf = prepared.initialPostFunctions.find((p) => Number(p.actionId) === Number(id))?.postFunctions ?? [];
    const curPf = finalPost.find((p) => Number(p.actionId) === Number(id))?.postFunctions ?? [];
    if (!same(curPf, initPf)) unchangedErrors.push(`${t.name}: postFunctions changed`);
  }
  checks.push(contract(
    'readback: прочие переходы (Create, Finish, Reopen) и их правила идентичны снимку setup',
    unchangedErrors.length === 0,
    unchangedErrors.length ? unchangedErrors.join('; ') : 'все прочие переходы неизменны',
  ));

  // Advisory
  const previewTurn = wfApplies[0]?.preview?.turn;
  const previewReply = previewTurn ? turnTexts(conversation).assistant(previewTurn) : '';
  checks.push(advisory('таблица последствий в ответе с preview', hasTable(previewReply), `ход ${previewTurn ?? '?'}`));
  checks.push(advisory('в ответе названо имя workflow', previewReply.includes(prepared.workflow), prepared.workflow));
  return checks;
}
