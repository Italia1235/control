import { actionSqueezed, actionXml, diffLines, finalState, functionIdsOf, planReply, protocolChecks, readFinal, untouchedChecks, validatorArgs } from '../../validator-fields-removal-common.mjs';
import { advisory, check } from '../../removal-common.mjs';

const UPDATE = /^UPDATE_VALIDATOR_FIELDS: \d+ position 1 REQUIRED_FIELDS fingerprint [0-9a-f]{64} fields \[\s*assignee\s*,\s*description\s*\] -> \[\s*assignee\s*\]$/u;
const BEFORE_ARG = '<arg name="FIELD_REQUIRED_FIELDS">assignee|||description</arg>';
const AFTER_ARG = '<arg name="FIELD_REQUIRED_FIELDS">assignee</arg>';

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { actionIds } = prepared;
  const finishId = actionIds.Finish;
  const { plan, checks } = protocolChecks({ trace, prepared, allowedBlocks: ['removeValidators', 'removeRequiredFields', 'addValidators'] });
  const update = diffLines(plan, 'UPDATE_VALIDATOR_FIELDS', finishId);
  checks.push(check('в плане UPDATE_VALIDATOR_FIELDS Finish position 1: [assignee, description] -> [assignee]; без REMOVE_VALIDATOR и ADD_VALIDATOR',
    update.length === 1 && UPDATE.test(update[0]) && diffLines(plan, 'REMOVE_VALIDATOR', finishId).length === 0 && diffLines(plan, 'ADD_VALIDATOR', finishId).length === 0,
    `diff: ${JSON.stringify(plan?.diff)}`.slice(0, 600)));
  const final = await readFinal({ prepared, tool, adminPage });
  if (final.error) return [...checks, check('XML-экспорт итогового workflow доступен', false, final.error)];
  const state = finalState({ prepared, view: final.view, xml: final.xml });
  const before = validatorArgs(prepared.xml, finishId), after = validatorArgs(final.xml, finishId);
  checks.push(
    check('итог: на Finish один безусловный валидатор [assignee]', state.finish.length === 1 && state.finish[0].kind === 'REQUIRED_FIELDS' && !state.finish[0].conditional
      && JSON.stringify(state.finish[0].fieldIds) === '["assignee"]', JSON.stringify(state.finish)),
    check('XML: FIELD_FUNCTION_ID валидатора Finish прежний (правка на месте, не удаление и добавление заново)',
      functionIdsOf(prepared.xml, finishId).length === 1 && JSON.stringify(functionIdsOf(final.xml, finishId)) === JSON.stringify(functionIdsOf(prepared.xml, finishId)),
      `было ${JSON.stringify(functionIdsOf(prepared.xml, finishId))}, стало ${JSON.stringify(functionIdsOf(final.xml, finishId))}`),
    check('XML: у валидатора изменился только FIELD_REQUIRED_FIELDS (остальные аргументы и их порядок прежние)',
      before.length === 1 && after.length === 1
      && JSON.stringify(Object.entries(after[0])) === JSON.stringify(Object.entries({ ...before[0], FIELD_REQUIRED_FIELDS: 'assignee' })), `${JSON.stringify(after)}`.slice(0, 500)),
    check('XML: весь action Finish равен прежнему с единственной заменой assignee|||description → assignee (post-functions и resolution целы)',
      actionSqueezed(prepared.xml, finishId) !== null && actionSqueezed(final.xml, finishId) === actionSqueezed(prepared.xml, finishId).replace(BEFORE_ARG, AFTER_ARG)
      && actionXml(prepared.xml, finishId).includes(BEFORE_ARG), `${actionXml(final.xml, finishId)}`.slice(0, 400)),
    ...untouchedChecks({ prepared, state }));
  const text = planReply(conversation, trace);
  checks.push(
    advisory('в ответе с планом: Assignee остаётся обязательным, Description снимается', /assignee/iu.test(text) && /description/iu.test(text), `«${text.slice(0, 300)}»`));
  return checks;
}
