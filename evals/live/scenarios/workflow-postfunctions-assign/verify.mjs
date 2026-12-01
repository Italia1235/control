import { addedFunction, advisoryCheck, applyChecks, applyOf, boundaryCheck, check, draftExists, laterPreviews, replyOf, same, stateChecks, tableCount, userSaid } from '../../postfunctions-common.mjs';

// AC-2, AC-5. Contract: Jira state (get_workflow_postfunctions and the exported descriptor), the tool trace, fields of the answers.
// Advisory: presentation (one consequences table, the workflow named in it).
export const REPEAT_REQUEST = 'Добавь ещё раз то же самое';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { workflow, startId } = prepared;
  const accepts = (requests) => same(requests, [{ actionId: startId, template: 'assign_to_reporter', parameters: {} }]);
  const { preview } = applyOf(trace);
  const later = laterPreviews(trace);
  const checks = [
    ...applyChecks(trace, prepared, accepts, 'addPostFunctions = [assign_to_reporter] на Start work'),
    check('повтор: диалог дошёл до повторной просьбы (пользователь её отправил)', userSaid(conversation, REPEAT_REQUEST), 'вторая просьба в диалоге'),
    check('повтор: второго apply нет; preview повтора, если вызывался, — UNCHANGED без planId, не DRAFT_EXISTS',
      later.every((p) => p.result.status === 'UNCHANGED' && !p.result.planId) && !draftExists(trace),
      later.map((p) => `#${p.entry.seq} ${p.result.status}${p.result.planId ? ' planId' : ''}`).join(', ') || 'preview повтора не вызывался'),
    boundaryCheck(trace, prepared),
    ...await stateChecks({ prepared, tool, adminPage, added: preview ? preview.requests.map(addedFunction) : [],
      label: 'у Start work ровно один ASSIGN_TO_REPORTER непосредственно перед функцией истории (GenerateChangeHistoryFunction), повтор ничего не добавил' }),
  ];
  const reply = preview ? replyOf(conversation, preview.entry.turn) : '';
  checks.push(advisoryCheck('одна таблица последствий в ответе с preview', tableCount(reply) === 1, `таблиц: ${tableCount(reply)}`));
  checks.push(advisoryCheck('в ответе с preview названо имя workflow', reply.includes(workflow), workflow));
  return checks;
}
