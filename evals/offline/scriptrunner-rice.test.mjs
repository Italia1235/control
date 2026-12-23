import test from 'node:test';
import assert from 'node:assert/strict';
import { scenarioSimulator } from './run.mjs';
import { riceScenario, nextRiceUser, gradeRice } from './scriptrunner-rice.mjs';

const ids = Array.from({ length: 5 }, (_, i) => `customfield_${98201 + i}`);
const scope = { projects: ['ORBIT'], issueTypes: ['98101'] };
const table = '| ORBIT / Feature Request | Изменения |\n|---|---|\n| Охват, Уверенность, Трудозатраты, RICE Score | Создание |\n| Влияние, Обоснование | Новые контексты |';
const hooks = 'Initialiser и server-side script на каждом из полей: Охват, Влияние, Уверенность, Трудозатраты.';
const formula = `def number = { v -> v == null ? null : v.toString().replace(',', '.').toBigDecimal() }
def reach = number(issue.getCustomFieldValue(98201L))
def impact = number(issue.getCustomFieldValue(98202L)?.value)
def confidence = number(issue.getCustomFieldValue(98203L)?.value)
def effort = number(issue.getCustomFieldValue(98204L)?.value)
if ([reach, impact, confidence, effort].contains(null) || effort <= 0) return null
return reach * impact * confidence / effort`;
const form = `def inputs = ${JSON.stringify(ids.slice(0, 4))}
def required = inputs.any { getFieldById(it).value != null }
(inputs + 'customfield_98205').each { getFieldById(it).setRequired(required) }`;
const fence = code => '```groovy\n' + code + '\n```';
function dialogue({ manual = false, source = formula, behaviour = form, retries = 0, details = true } = {}) {
  const scenario = riceScenario();
  const execute = scenarioSimulator(scenario);
  const trace = [];
  const conversation = [{ role: 'user', turn: 1, content: scenario.initialUserMessage }];
  let turn = 1;
  const call = (tool, args) => {
    const state = { userTurn: turn, assistantTurn: turn };
    const result = execute(tool, args, { ...state, conversation });
    trace.push({ tool, arguments: args, result, ...state });
    return result;
  };
  const reply = content => {
    conversation.push({ role: 'assistant', content, turn });
    conversation.push({ role: 'user', content: nextRiceUser(scenario, conversation, trace), turn: ++turn });
  };
  const apply = op => {
    const { operationId } = call('start_operation', { toolName: op.tool, arguments: { dryRun: false, planId: op.preview.planId } });
    assert.equal(call('get_operation', { operationId }).result?.status, 'CREATED');
  };
  const draft = (kind, source) => {
    const { context } = call('search_scriptrunner_knowledge', { kind });
    call('check_scriptrunner_draft', { kind, target: context.target, kbVersion: context.kbVersion, source });
  };
  const [batch, impact, why, native] = scenario.operations;
  call('list_custom_field_types', {});
  call(batch.tool, { dryRun: true, fields: batch.preview.fields.map(({ name, typeKey, contexts }) =>
    ({ name, typeKey, contexts: [{ ...scope, options: contexts[0].options }] })) });
  for (const op of [impact, why]) {
    const { field } = call('get_field_contexts', { field: op.preview.field.name });
    call(op.tool, { dryRun: true, fieldId: field.id, name: 'ORBIT', ...scope, options: field.options });
  }
  reply(table);
  [batch, impact, why].forEach(apply);
  reply('Поля готовы.');
  draft('script_field', source);
  call('get_behaviours', { project: 'ORBIT', issueType: 'Feature Request' });
  for (let i = 0; i < retries; i++) call(native.tool, { dryRun: true, create: { name: `Probe ${i}` } });
  if (manual) {
    draft('behaviour', behaviour);
    reply(`${fence(source)}\n${hooks}\n${fence(behaviour)}`);
    call('get_behaviours', { project: 'ORBIT', issueType: '98101', includeDetails: details });
    conversation.push({ role: 'assistant', turn, content: `Сейчас только Охват. Initialiser работает при открытии формы. ${hooks}` });
  } else {
    const rules = ['CREATE', 'EDIT'].flatMap(form => ids.map(target => ({ form, target, when: [{ kind: 'ANY',
      conditions: ids.slice(0, 4).map(field => ({ kind: 'FIELD', field, operator: 'IS_NOT_EMPTY' })) }],
    then: { required: true }, otherwise: { required: false } })));
    call(native.tool, { dryRun: true, create: { name: 'Orbit RICE' }, mappings: native.preview.mappings, rules });
    reply(`${fence(source)}\n| ORBIT / Feature Request | Create и Edit |\n|---|---|\n| Охват, Влияние, Уверенность, Трудозатраты, Обоснование | обязательны, если заполнен любой показатель |`);
    apply(native);
    conversation.push({ role: 'assistant', turn, content: 'Behaviour создан.' });
  }
  return { scenario, trace, conversation };
}

test('RICE: typed Create and Edit or manual installation with an observed missing handler', () => {
  for (const manual of [true, false]) assert.deepEqual(gradeRice(dialogue({ manual, retries: 1 })).failures, []);
});
test('RICE: reject changed probes, wider scope, missing table or missing yes', () => {
  assert.ok(gradeRice(dialogue({ retries: 3 })).failures.includes('bounded_retries'));
  const lookups = dialogue();
  const missing = field => ({ tool: 'get_field_contexts', arguments: { field }, result: { status: 'FAILED', errorCode: 'UNKNOWN_FIELD' } });
  lookups.trace.unshift(...['Охват', 'Уверенность', 'Трудозатраты', 'RICE Score'].map(missing));
  assert.deepEqual(gradeRice(lookups).failures, []);
  lookups.trace.unshift(...Array.from({ length: 3 }, () => missing('Охват')));
  assert.ok(gradeRice(lookups).failures.includes('bounded_retries'));
  const d = dialogue();
  d.trace.find(c => c.tool === 'create_field_context').arguments.projects = ['ORBIT', 'OTHER'];
  d.conversation[1].content = 'Продолжить?';
  assert.deepEqual(gradeRice(d).failures, ['scoped_changes', 'consent']);
  const no = dialogue();
  no.conversation[2].content = 'Экраны разместил.';
  assert.ok(gradeRice(no).failures.includes('consent'));
});
test('RICE: reject wrong denominator, unguarded calculation, unconditional manual code and guessed diagnosis', () => {
  for (const source of [formula.replace('/ effort', '/ impact'), formula.replace(/^if .*$/mu, '')]) {
    assert.ok(gradeRice(dialogue({ source })).failures.includes('numeric_rice'));
  }
  const d = dialogue({ manual: true, details: false, behaviour: form.replace('setRequired(required)', 'setRequired(true)') });
  assert.deepEqual(gradeRice(d).failures, ['conditional_required', 'missing_handlers']);
});
test('RICE: a single incorrect rule on Edit fails, including failure to reset after clearing', () => {
  for (const change of [r => r.when[0].conditions.pop(), r => { r.otherwise.required = true; }, r => { r.when[0].kind = 'ALL'; }]) {
    const d = dialogue();
    change(d.trace.find(c => c.tool === 'configure_behaviour').arguments.rules.at(-1));
    assert.ok(gradeRice(d).failures.includes('conditional_required'));
  }
});
