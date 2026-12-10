import { actionXml, diffLines, fieldLists, finalState, functionIdsOf, planReply, protocolChecks, readFinal, untouchedChecks } from '../../validator-fields-removal-common.mjs';
import { advisory, check } from '../../removal-common.mjs';

const ASSIGNEE_AND_DESCRIPTION = /assignee[\s\S]*description|description[\s\S]*assignee/iu;
const EVERY_PROJECT = /(все|всех|каждый|каждом|любой|любом)[^.\n]{0,50}проект|проект[^.\n]{0,80}(не подключ|не использу|нет\b|ни один|никак)|ни один[^.\n]{0,30}проект|нет проектов|неактивн|не используется/iu;

export default async function verify({ prepared, trace, conversation, tool, adminPage }) {
  const { actionIds } = prepared;
  const finishId = actionIds.Finish;
  const { plan, checks } = protocolChecks({ trace, prepared, allowedBlocks: ['removeValidators', 'removeRequiredFields'] });
  const removed = diffLines(plan, 'REMOVE_VALIDATOR', finishId);
  checks.push(
    check('в плане два REMOVE_VALIDATOR Finish: [assignee] и [description], без добавлений и правок полей',
      JSON.stringify(fieldLists(removed).sort()) === '[["assignee"],["description"]]' && diffLines(plan, 'ADD_VALIDATOR', finishId).length === 0
      && diffLines(plan, 'UPDATE_VALIDATOR_FIELDS', finishId).length === 0, `diff: ${JSON.stringify(plan?.diff)}`.slice(0, 600)));
  const final = await readFinal({ prepared, tool, adminPage });
  if (final.error) return [...checks, check('XML-экспорт итогового workflow доступен', false, final.error)];
  const state = finalState({ prepared, view: final.view, xml: final.xml });
  checks.push(
    check('итог: на Finish не осталось ни одного валидатора', state.finish.length === 0, JSON.stringify(state.finish)),
    check('XML: в action Finish нет ни FIELD_FUNCTION_ID, ни GroovyValidator', functionIdsOf(final.xml, finishId).length === 0 && !/GroovyValidator/u.test(actionXml(final.xml, finishId) ?? 'GroovyValidator'),
      `${actionXml(final.xml, finishId)}`.slice(0, 300)),
    ...untouchedChecks({ prepared, state }));
  const text = planReply(conversation, trace);
  checks.push(
    advisory('в ответе с планом названы оба снимаемых поля, Assignee и Description', ASSIGNEE_AND_DESCRIPTION.test(text), `«${text.slice(0, 300)}»`),
    advisory('сказано, что снятие действует для каждого проекта с этим workflow (или что проектов нет, workflow неактивен)', EVERY_PROJECT.test(text), `«${text.slice(0, 300)}»`));
  return checks;
}
