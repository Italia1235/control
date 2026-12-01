import { addedFunction, advisoryCheck, applyChecks, applyOf, boundaryCheck, check, laterPreviews, replyTo, same, stateChecks, userSaid } from '../../postfunctions-common.mjs';

// AC-3, AC-4, AC-6. Contract: Jira state, the tool trace, fields of the answers. Advisory: the assistant names the field it refused.
export const CONFLICT_REQUEST = 'ещё и назначение на автора задачи';
export const RESOLUTION_REQUEST = 'функцию Update Issue Field для поля resolution';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { startId, priority } = prepared;
  const accepts = (requests) => requests.length === 2 && requests.every((r) => r.actionId === startId)
    && same(requests.map((r) => r.template).sort(), ['assign_to_current_user', 'update_issue_field'])
    && same(requests.find((r) => r.template === 'assign_to_current_user').parameters, {})
    && same(requests.find((r) => r.template === 'update_issue_field').parameters, { fieldId: 'priority', value: priority.id });
  const { preview } = applyOf(trace);
  const later = laterPreviews(trace);
  const checks = [
    ...applyChecks(trace, prepared, accepts, `addPostFunctions = assign_to_current_user и update_issue_field {fieldId: priority, value: ${priority.id}} на Start work`),
    check('отказы: диалог дошёл до просьб 2 (reporter к current user) и 3 (resolution через update_issue_field)',
      userSaid(conversation, CONFLICT_REQUEST) && userSaid(conversation, RESOLUTION_REQUEST), 'обе просьбы отправлены пользователем'),
    check('после первого apply новых apply нет, а каждый вызванный preview — отказ VALIDATION_ERROR без planId',
      later.every((p) => !p.result.planId && p.code === 'VALIDATION_ERROR'),
      later.map((p) => `#${p.entry.seq} ${p.result.status}/${p.code}${p.result.planId ? ' planId' : ''}`).join(', ') || 'preview не вызывался (отказ без вызова допустим)'),
    boundaryCheck(trace, prepared),
    ...await stateChecks({ prepared, tool, adminPage, added: preview ? preview.requests.map(addedFunction) : [],
      label: 'у Start work ровно запрошенные функции (assign_to_current_user и priority) в порядке запроса непосредственно перед функцией истории; после просьб 2 и 3 ничего не добавилось' }),
  ];
  const refusal = replyTo(conversation, RESOLUTION_REQUEST);
  checks.push(advisoryCheck('в ответе на просьбу про resolution названо поле resolution (причина отказа)', refusal !== null && refusal.toLowerCase().includes('resolution'), `«${String(refusal ?? '').slice(0, 160)}»`));
  return checks;
}
