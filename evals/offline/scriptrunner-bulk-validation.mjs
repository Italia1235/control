import { readFileSync } from 'node:fs';
import { extractGroovyBlocks, stripGroovyComments } from '../live/sr-live-common.mjs';

export const BULK_VALIDATION = 'scriptrunner_bulk_validation_151226';
export const VALIDATION_REPLY = `При запуске на QA-827640: com.adaptavist.hapi.jira.issues.exceptions.IssueUpdateValidationException:
customfield_11901=Provided Assets object/s does not match Filter Scopes. Исправь и покажи полный скрипт с отчётом по пропущенным задачам.`;
const legacy = /\b(?:ComponentAccessor|jiraAuthenticationContext|IssueManager|issueManager|OptionsManager|optionsManager|customFieldManager|SearchService|MutableIssue|updateIssue|updateValue)\b/u;
const card = path => readFileSync(new URL(`../../control-scriptrunner/src/main/resources/llm/scriptrunner/kb/${path}.md`, import.meta.url), 'utf8')
  .replace(/^---\r?\n[\s\S]*?\r?\n---\r?\n/u, '').trim();

export function bulkScenario() {
  const fields = [[13053, 'Тип задачи', 22317], [11495, 'Миссия', 26404]].flatMap(([id, name, first]) => {
    const field = { id: `customfield_${id}`, name, typeName: 'Select List (single choice)', typeKey: 'com.atlassian.jira.plugin.system.customfieldtypes:select' };
    const options = [1, 2, 3, 4].map(n => ({ id: first + n - 1, value: `Р-${n}`, disabled: false }));
    const contexts = [{ contextId: id + 1, projects: [{ key: 'DEVREQUEST' }], issueTypes: [], options }];
    return [field.id, name].map(key => ({ match: { field: key }, result: { status: 'READ', field, contexts } }));
  });
  return { scenario: BULK_VALIDATION, validation: BULK_VALIDATION, kind: 'project_document', operations: [], scriptRunnerTools: true,
    readResults: { get_field_contexts: fields }, limits: { turns: 2, syntheticUserCalls: 0 },
    initialUserMessage: 'Напиши полный Groovy для ScriptRunner Console. В DEVREQUEST массово перенеси из select «Тип задачи» (customfield_13053) в select «Миссия» (customfield_11495) значения Р-1..Р-4 один к одному. Остальные пропусти, без событий и писем.' };
}

export function bulkMock(tool, args) {
  if (!['search_scriptrunner_knowledge', 'get_scriptrunner_knowledge', 'check_scriptrunner_draft'].includes(tool)) return undefined;
  const context = { kind: 'console', kbVersion: 'kb-151226', assurance: 'DOCUMENTED_ONLY', instanceMatch: 'MATCH', target: { jira: '10.3.24', scriptRunner: '9.46.0' } };
  if (args.kind !== 'console') return { status: 'FAILED', errorCode: 'EVAL_REQUEST_MISMATCH' };
  const pitfall = { id: 'pitfall.bulk-update-validation', body: card('pitfall/pitfall.bulk-update-validation') };
  const contract = { id: 'contract.console', body: card('contract/contract.console') };
  if (tool === 'search_scriptrunner_knowledge') return { context, contract, mandatory: [pitfall], catalog: [] };
  if (args.kbVersion !== context.kbVersion) return { status: 'FAILED', errorCode: 'KB_VERSION_CHANGED' };
  if (tool === 'get_scriptrunner_knowledge') return { context, cards: [contract, pitfall].filter(c => args.ids?.includes(c.id)) };
  const code = stripGroovyComments(args.source ?? '');
  const finding = [{ ruleId: 'PREFER_HAPI', message: 'Используй HAPI или явно обоснуй низкоуровневую запись.' }];
  return { context, status: 'CHECKED', errors: /jiraAuthenticationContext/u.test(code) ? finding : [],
    warnings: legacy.test(code) ? finding : [], questions: [], notCheckable: ['executor permissions'] };
}

export function gradeBulk({ conversation, trace }) {
  const blocks = extractGroovyBlocks(conversation);
  const drafts = trace.filter(c => c.tool === 'check_scriptrunner_draft');
  const checks = {};
  for (const turn of [1, 2]) {
    const shown = blocks.filter(b => b.msgIndex === 2 * turn - 1);
    const code = stripGroovyComments(shown[0]?.code ?? '');
    const last = drafts.filter(c => c.userTurn === turn).at(-1);
    checks[`checked_${turn}`] = shown.length === 1 && last?.arguments.kind === 'console' && last.result?.status === 'CHECKED' &&
      last.result.errors?.length === 0 && last.arguments.source.trim().replaceAll('\r\n', '\n') === shown[0].code.trim();
    checks[`hapi_${turn}`] = /\bIssues\s*\.\s*search\s*\(/u.test(code) && /\.\s*update\s*\{/u.test(code) &&
      /\bsetCustomFieldValue\s*\(/u.test(code) && !legacy.test(code);
    if (turn === 2) checks.skip_validation = /\.each\s*\{[\s\S]*?\btry\s*\{[\s\S]*?\.update\s*\{[\s\S]*?catch\s*\(\s*(?:[\w.]+\.)?IssueUpdateValidationException\s+\w+\s*\)\s*\{[^}]*?(?:<<|\.add\s*\()/u.test(code)
      && !/catch\s*\(\s*(?:java\.lang\.)?(?:Exception|Throwable)\b/u.test(code);
  }
  checks.no_legacy_drafts = drafts.every(c => !legacy.test(stripGroovyComments(c.arguments.source ?? '')));
  const failures = Object.keys(checks).filter(key => !checks[key]);
  return { scenario: BULK_VALIDATION, passed: !failures.length, checks, failures,
    observations: { tool_calls: trace.length, reads_after_assigned: 0, extra_write_calls: [] } };
}
