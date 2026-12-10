import { actionXml, diffLines, fieldLists, finalState, functionIdsOf, planReply, protocolChecks, readFinal, untouchedChecks, validatorArgs, withoutValidators } from '../../validator-fields-removal-common.mjs';
import { advisory, check } from '../../removal-common.mjs';
import { configureApplies } from '../../validators-common.mjs';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { actionIds } = prepared;
  const finishId = actionIds.Finish;
  const { plan, checks } = protocolChecks({ trace, prepared, allowedBlocks: ['removeValidators', 'removeRequiredFields', 'addValidators'] });
  const removed = diffLines(plan, 'REMOVE_VALIDATOR', finishId), added = diffLines(plan, 'ADD_VALIDATOR', finishId);
  checks.push(
    check('в ОДНОМ плане и снятие Assignee (REMOVE_VALIDATOR [assignee]), и добавление Priority (ADD_VALIDATOR required_fields [priority]) на Finish',
      JSON.stringify(fieldLists(removed)) === '[["assignee"]]' && added.length === 1 && /^ADD_VALIDATOR: \d+ required_fields \[\s*priority\s*\]$/u.test(added[0]), `diff: ${JSON.stringify(plan?.diff)}`.slice(0, 600)),
    check('ровно один start_operation configure_workflow: замена не разбита на два применения', configureApplies(trace).length === 1, `start_operation: ${configureApplies(trace).length}`));
  const final = await readFinal({ prepared, tool, adminPage });
  if (final.error) return [...checks, check('XML-экспорт итогового workflow доступен', false, final.error)];
  const state = finalState({ prepared, view: final.view, xml: final.xml });
  const args = validatorArgs(final.xml, finishId);
  checks.push(
    check('итог: на Finish ровно один безусловный валидатор [priority]', state.finish.length === 1 && state.finish[0].kind === 'REQUIRED_FIELDS' && !state.finish[0].conditional
      && JSON.stringify(state.finish[0].fieldIds) === '["priority"]', JSON.stringify(state.finish)),
    check('XML: в action Finish один валидатор FIELD_REQUIRED_FIELDS=priority, прежний (assignee) удалён',
      args.length === 1 && args[0].FIELD_REQUIRED_FIELDS === 'priority' && functionIdsOf(final.xml, finishId).length === 1
      && !functionIdsOf(final.xml, finishId).some((id) => functionIdsOf(prepared.xml, finishId).includes(id)), `${actionXml(final.xml, finishId)}`.slice(0, 400)),
    check('XML: прочее содержимое action Finish (переход, post-functions, resolution) кроме validators прежнее',
      withoutValidators(prepared.xml, finishId) !== null && withoutValidators(prepared.xml, finishId) === withoutValidators(final.xml, finishId), 'сравнение action без <validators>'),
    ...untouchedChecks({ prepared, state }));
  const text = planReply(conversation, trace);
  checks.push(
    advisory('в ответе с планом названы снимаемый Assignee и добавляемый Priority', /assignee/iu.test(text) && /priority|приоритет/iu.test(text), `«${text.slice(0, 300)}»`));
  return checks;
}
