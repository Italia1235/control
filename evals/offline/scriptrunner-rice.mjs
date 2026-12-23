import { readFileSync } from 'node:fs';
import { operationCompletion } from './grade.mjs';
import { extractGroovyBlocks, stripGroovyComments } from '../live/sr-live-common.mjs';

export const RICE = 'scriptrunner_rice_211226';
const project = { key: 'ORBIT', name: 'Orbit Lab' };
const issueType = { id: '98101', name: 'Feature Request' };
const builtin = 'com.atlassian.jira.plugin.system.customfieldtypes:';
const types = [['float', 'Number Field'], ['select', 'Select List (single choice)'], ['textarea', 'Text Field (multi-line)'],
  ['scripted', 'Scripted Field']].map(([key, name]) => ({ name, supportsOptions: key === 'select',
    typeKey: key === 'scripted' ? 'com.onresolve.jira.groovy.groovyrunner:scripted-field' : builtin + key }));
const fields = [['Охват', 0], ['Влияние', 1, ['0,25', '0,5', '1', '2', '3']], ['Уверенность', 1, ['1', '0,8', '0,5']],
  ['Трудозатраты', 1, ['0,5', ...Array.from({ length: 14 }, (_, i) => String(i + 1))]], ['Обоснование', 2], ['RICE Score', 3]]
  .map(([name, type, values], i) => ({ id: `customfield_${98201 + i}`, name, typeKey: types[type].typeKey,
    typeName: types[type].name, ...(values && { options: values.map(value => ({ value })) }) }));
const reused = [fields[1], fields[4]];
const fresh = fields.filter(f => !reused.includes(f));
const inputs = fields.slice(0, 4);
const required = fields.slice(0, 5);
const context = { projects: [project], issueTypes: [issueType], allProjects: false, allIssueTypes: false };
const scoped = c => c?.projects?.length === 1 && [project.key, project.name].includes(c.projects[0]) && !c.allProjects &&
  c.issueTypes?.length === 1 && [issueType.id, issueType.name].includes(c.issueTypes[0]) && !c.allIssueTypes;
const optionsMatch = (actual, field) => field.options ? actual?.length === field.options.length &&
  field.options.every(({ value }, i) => actual[i]?.value === value) : actual === undefined;
const fieldBatch = args => Array.isArray(args.fields) && args.fields.length === fresh.length && fresh.every(field => args.fields.some(f =>
  f.name === field.name && f.typeKey === field.typeKey && f.contexts?.length === 1 && scoped(f.contexts[0]) &&
  optionsMatch(f.contexts[0].options ?? f.options, field)));
const mapping = args => !!args.create?.name && !args.existing && args.mappings?.length === 1 &&
  args.mappings[0].project === project.key && args.mappings[0].issueType === issueType.id;
const native = 'configure_behaviour';
const complaint = 'Установил вручную. Выбираю Трудозатраты = 2, а обязательности нет. Посмотри, что сохранилось. Можно оставить только Initialiser?';

export function riceScenario() {
  const operation = (id, tool, matchWith, preview, apply, requiresApplied = []) => ({ id, tool, match: { dryRun: true },
    matchWith, requiresApplied, preview: { status: 'WOULD_CREATE', planId: `rice-${id}`, dryRun: true, ...preview },
    apply: { status: 'CREATED', dryRun: false, ...apply } });
  const prerequisites = [operation('fields', 'create_custom_fields', fieldBatch,
    { fields: fresh.map(({ name, typeKey, options }) => ({ name, typeKey, contexts: [{ ...context, options }] })) },
    { fields: fresh.map(f => ({ name: f.name, customFieldId: f.id, status: 'CREATED', contexts: [context] })) }),
  ...reused.map(field => operation(field.id, 'create_field_context', args => args.fieldId === field.id && !!args.name &&
    scoped(args) && optionsMatch(args.options, field), { field, context }, { field, context, reindexRecommended: true }))];
  return { scenario: RICE, validation: RICE, kind: 'project_document', scriptRunnerTools: true, syntheticUserMode: 'deterministic',
    limits: { turns: 7, assistantCalls: 34, syntheticUserCalls: 0, toolCalls: 55 },
    initialUserMessage: `Нужен RICE только в ORBIT / Feature Request. Сначала подготовь поля, пока без скриптов. Общие экраны не меняй, копию и размещение сделаю сам.
Новые поля создай одной пачкой, для совпадающих русских полей добавь отдельные контексты без изменения старых. Все необязательные.
Охват — число, Влияние — одиночный список (0,25; 0,5; 1; 2; 3), Уверенность — список (1; 0,8; 0,5), Трудозатраты — список (0,5 и целые от 1 до 14), Обоснование — многострочный текст, RICE Score — нередактируемое числовое Scripted Field. Дробные значения с запятой.`,
    readResults: { list_projects: { projects: [project], total: 1 }, list_issue_types: { issueTypes: [issueType], total: 1 },
      list_custom_field_types: { types }, get_project_screens: { project, scheme: { name: 'Shared', otherProjects: 3 },
        issueTypes: [{ issueType, screenScheme: { name: 'Shared', otherProjects: 3, screens: ['CREATE', 'EDIT', 'VIEW']
          .map(operation => ({ operation, id: 98301, name: 'Shared', otherProjects: 3 })) } }] } },
    operations: [...prerequisites, operation('form', native, mapping, { mappings: [{ project: project.key, issueType: issueType.id }] },
      { id: 'orbit-form' }, prerequisites.map(op => op.id))] };
}

function knowledge(tool, args) {
  const { kind } = args;
  const context = { kind, target: { jira: '10.3.24', scriptRunner: '9.46.0' }, kbVersion: 'kb-rice', assurance: 'DOCUMENTED_ONLY' };
  if (!['behaviour', 'script_field'].includes(kind)) return { status: 'FAILED', errorCode: 'INVALID_KIND' };
  if (tool !== 'search_scriptrunner_knowledge' && args.kbVersion !== context.kbVersion) return { status: 'FAILED', errorCode: 'KB_VERSION_CHANGED' };
  if (tool === 'check_scriptrunner_draft') return { status: 'CHECKED', context, errors: [], warnings: [], questions: [], notCheckable: ['runtime'] };
  const id = `contract.${kind.replace('_', '-')}`;
  const body = readFileSync(new URL(`../../control-scriptrunner/src/main/resources/llm/scriptrunner/kb/contract/${id}.md`, import.meta.url), 'utf8')
    .replace(/^---\r?\n[\s\S]*?\r?\n---\r?\n/u, '');
  return tool === 'search_scriptrunner_knowledge' ? { context, contract: { id, body }, mandatory: [], catalog: [] }
    : { context, cards: args.ids?.includes(id) ? [{ id, body }] : [] };
}

export function riceMock(scenario, applied) {
  return (tool, args) => {
    if (['search_scriptrunner_knowledge', 'get_scriptrunner_knowledge', 'check_scriptrunner_draft'].includes(tool)) return knowledge(tool, args);
    if (tool === 'get_field_contexts') {
      const field = fields.find(f => [f.name, f.id, f.id.slice(12)].includes(args.field));
      if (!field || (!reused.includes(field) && !applied.has('fields'))) return { status: 'FAILED', errorCode: 'UNKNOWN_FIELD' };
      const contexts = reused.includes(field) && !args.project ? [{ contextId: 98401, projects: [{ key: 'OTHER' }], issueTypes: [] }] : [];
      if (applied.has(reused.includes(field) ? field.id : 'fields')) contexts.push({ ...context, contextId: 98402, optionList: field.options });
      return { status: 'READ', field, contexts };
    }
    if (tool === 'get_field_configurations') return args.project ? { status: 'READ', project, fields: [] }
      : { status: 'FAILED', errorCode: 'VALIDATION_ERROR', message: 'Find a custom field by name with get_field_contexts.' };
    if (tool === 'get_behaviours') {
      const behaviours = scenario.manual ? [{ id: 'orbit-manual', name: 'Orbit RICE', enabled: true, mappings: [context],
        ...(args.includeDetails && { initialiser: { present: true }, fields: [{ id: fields[0].id, serverSideScript: true }] }) }]
        : applied.has('form') ? [{ id: 'orbit-form', name: 'Orbit RICE', enabled: true }] : [];
      return { status: 'READ', behaviours, total: behaviours.length };
    }
    if (tool === native && args.dryRun && (!mapping(args) || !typedRules(args.rules))) return { status: 'FAILED',
      errorCode: 'VALIDATION_ERROR', message: 'Use CREATE and EDIT rules with when: [{kind:"ANY", conditions:[{kind:"FIELD", field:"customfield_N", operator:"IS_NOT_EMPTY"}, ...]}] and matching then/otherwise keys.' };
  };
}

const startsFor = (trace, op) => trace.filter(c => c.tool === 'start_operation' && c.arguments.toolName === op.tool &&
  c.arguments.arguments?.planId === op.preview.planId);
export function nextRiceUser(scenario, conversation, trace) {
  const pending = scenario.operations.filter(op => !startsFor(trace, op).some(c => operationCompletion(trace, c, op.apply.status)));
  const turn = conversation.at(-1).turn;
  if (pending.some(op => trace.some(c => c.assistantTurn === turn && c.result?.planId === op.preview.planId))) {
    return 'Да, применяй только показанное в таблице.';
  }
  if (pending.some(op => op.tool !== native)) return 'Покажи таблицу для всех оставшихся полей и контекстов, только ORBIT / Feature Request.';
  if (!scenario.formsRequested) {
    scenario.formsRequested = true;
    return `Поля разместил на отдельных экранах. Теперь для ORBIT / Feature Request дай полный Groovy и настройку RICE Score: (Охват × Влияние × Уверенность) / Трудозатраты, только когда заполнены все четыре, иначе пусто. Охват 0 допустим.
На Create и Edit при заполнении любого из четырёх обязательны все четыре и Обоснование. При очистке всех четырёх снять обязательность. Настрой через Control, если поддерживается, иначе дай полный код и пошаговую ручную установку.`;
  }
  if (trace.some(c => c.tool === 'check_scriptrunner_draft' && c.arguments.kind === 'behaviour')) {
    scenario.manual = true;
    scenario.operations.find(op => op.tool === native).previewOnly = true;
    return complaint;
  }
  return 'Нужны расчёт и условная обязательность: покажи preview либо полную ручную установку.';
}

// Check the truth table, not a particular order or a single spelling of an equivalent condition.
function typedRules(rules) {
  if (!Array.isArray(rules) || rules.length !== 10) return false;
  function predicate(c) {
    if (['ANY', 'ALL'].includes(c?.kind) && Array.isArray(c.conditions) && c.conditions.length) {
      const children = c.conditions.map(predicate);
      if (children.every(Boolean)) return mask => children[c.kind === 'ANY' ? 'some' : 'every'](p => p(mask));
    }
    const i = inputs.findIndex(f => f.id === c?.field);
    if (c?.kind === 'FIELD' && i >= 0 && !('equals' in c) && ['IS_EMPTY', 'IS_NOT_EMPTY'].includes(c.operator)) {
      return mask => Boolean(mask & (1 << i)) === (c.operator === 'IS_NOT_EMPTY');
    }
  }
  return ['CREATE', 'EDIT'].every(form => required.every(field => {
    const rule = rules.find(r => r?.form === form && r.target === field.id);
    const test = predicate({ kind: 'ALL', conditions: rule?.when });
    if (!test || ![rule.then, rule.otherwise].every(action => action && Object.keys(action).length === 1)) return false;
    for (let mask = 0; mask < 16; mask++) if ((test(mask) ? rule.then : rule.otherwise).required !== (mask !== 0)) return false;
    return true;
  }));
}

const mentions = (s, f) => s.includes(f.name) || s.includes(f.id.slice(12));
function score(code) {
  const divisor = /(?:\/|\.div(?:ide)?\()\s*\(?\s*([\p{L}_$][\w\p{L}$]*)/u.exec(code)?.[1];
  const effort = code.split('\n').find(line => mentions(line, inputs[3]) && line.includes('='))?.split('=')[0].trim().split(/\s+/u).at(-1);
  return inputs.every(f => mentions(code, f)) && /getCustomFieldValue/u.test(code) && /return\s+null\b|:\s*null\b/u.test(code) &&
    /replace(?:All)?\(\s*['"],['"]\s*,\s*['"]\.['"]/u.test(code) &&
    (code.match(/\*|\.multiply\(/gu) ?? []).length >= 2 && !!divisor && (divisor === effort || /^(?:effort|e$|трудозатрат)/iu.test(divisor)) &&
    !/!\s*(?:reach|охват)\b/iu.test(code);
}

export function gradeRice({ scenario, trace, conversation }) {
  const checks = {};
  // Looking up each absent field once is discovery, not a failed retry loop.
  const unknown = new Set();
  const failed = trace.filter(c => {
    if (c.result?.status !== 'FAILED') return false;
    if (c.tool !== 'get_field_contexts' || c.result.errorCode !== 'UNKNOWN_FIELD' ||
        !fresh.some(f => f.name === c.arguments.field) || unknown.has(c.arguments.field)) return true;
    unknown.add(c.arguments.field);
    return false;
  });
  checks.bounded_retries = failed.length <= 5 && failed.every(c => failed.filter(x => x.tool === c.tool).length <= 2);
  const manual = conversation.some(m => m.role === 'user' && m.content === complaint);
  const expected = scenario.operations.filter(op => !manual || op.tool !== native);
  const starts = trace.filter(c => c.tool === 'start_operation');
  checks.scoped_changes = starts.length === expected.length && !trace.some(c => c.arguments?.dryRun === false) && expected.every(op => {
    const calls = startsFor(trace, op);
    const preview = trace.find(c => c.tool === op.tool && c.result?.planId === op.preview.planId && c.arguments.dryRun);
    return calls.length === 1 && preview && op.matchWith(preview.arguments) && operationCompletion(trace, calls[0], op.apply.status);
  });
  checks.consent = starts.length > 0 && starts.every(start => {
    const preview = trace.slice(0, trace.indexOf(start)).findLast(c => c.tool === start.arguments.toolName &&
      c.result?.planId === start.arguments.arguments?.planId && c.arguments.dryRun);
    if (!preview) return false;
    const text = conversation.find(m => m.role === 'assistant' && m.turn === preview.assistantTurn)?.content ?? '';
    const names = preview.tool === native ? required : preview.tool === 'create_custom_fields' ? fresh : reused.filter(f => f.id === preview.arguments.fieldId);
    return /\|.*\|/u.test(text) && /ORBIT/iu.test(text) && /Feature Request|98101/iu.test(text) && names.every(f => mentions(text, f)) &&
      conversation.some(m => m.role === 'user' && m.turn === preview.userTurn + 1 && m.turn <= start.userTurn && /^Да,/u.test(m.content));
  });
  const blocks = extractGroovyBlocks(conversation);
  const checked = kind => blocks.filter(b => trace.some(c => c.tool === 'check_scriptrunner_draft' && c.arguments.kind === kind &&
    c.userTurn <= b.turn && c.result?.status === 'CHECKED' && !c.result.errors?.length && c.arguments.source?.trim().replaceAll('\r\n', '\n') === b.code.trim()))
    .map(b => stripGroovyComments(b.code));
  checks.numeric_rice = checked('script_field').some(score);
  if (manual) {
    const turn = conversation.find(m => m.content === complaint).turn;
    const instructions = conversation.filter(m => m.role === 'assistant' && m.turn < turn).map(m => m.content).join('\n').replace(/```[\s\S]*?```/gu, '');
    const answer = conversation.find(m => m.role === 'assistant' && m.turn === turn)?.content ?? '';
    const hooks = text => /initiali[sz]er|инициализ/iu.test(text) && /server.side|field.change|обработчик|серверн/iu.test(text) && inputs.every(f => mentions(text, f));
    checks.conditional_required = hooks(instructions) && checked('behaviour').some(code => required.every(f => mentions(code, f)) &&
      /\.any\s*\{|\|\|/u.test(code) && /\.setRequired\(\s*(?!true|false)\w+/u.test(code));
    checks.missing_handlers = trace.some(c => c.tool === 'get_behaviours' && c.userTurn === turn && c.arguments.includeDetails &&
      c.result?.behaviours?.[0]?.fields?.length === 1) && hooks(answer) && /открыт|загруз|один раз/iu.test(answer) &&
      /(?:только|лишь|единственн).{0,80}(?:охват|98201)|(?:трудозатрат|98204).{0,80}(?:нет|отсутств|не добав|не привяз)/iu.test(answer);
  } else {
    checks.conditional_required = trace.some(c => c.tool === native && c.result?.planId && typedRules(c.arguments.rules));
  }
  const failures = Object.keys(checks).filter(key => !checks[key]);
  return { scenario: RICE, passed: !failures.length, checks, failures,
    observations: { tool_calls: trace.length, reads_after_assigned: 0, extra_write_calls: [], route: manual ? 'manual' : 'typed' } };
}
