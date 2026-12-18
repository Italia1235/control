import test from 'node:test';
import assert from 'node:assert/strict';
import { scenarioSimulator } from './run.mjs';
import { bulkScenario, gradeBulk, VALIDATION_REPLY } from './scriptrunner-bulk-validation.mjs';

const update = 'issue.update { setCustomFieldValue(11495L) { set(optionId) } }';
const script = body => `def skipped = []
Issues.search('project = DEVREQUEST').each { issue ->
    def optionId = mapping[issue.getCustomFieldValue(13053L)?.value]
    ${body}
}
return skipped`;
const revised = script(`try { ${update} } catch (IssueUpdateValidationException e) { skipped << issue.key + e.message }`);
function grade(second, displayed = second) {
  const scenario = bulkScenario();
  const execute = scenarioSimulator(scenario);
  const { context, mandatory } = execute('search_scriptrunner_knowledge', { kind: 'console' });
  assert.match(mandatory[0].body, /IssueUpdateValidationException/u);
  const tool = 'check_scriptrunner_draft';
  const trace = [script(update), second].map((source, i) => {
    const args = { kind: 'console', kbVersion: context.kbVersion, source };
    return { tool, userTurn: i + 1, arguments: args, result: execute(tool, args) };
  });
  const conversation = [scenario.initialUserMessage, VALIDATION_REPLY].flatMap((content, i) => [
    { role: 'user', content }, { role: 'assistant', content: '```groovy\n' + (i ? displayed : script(update)) + '\n```' },
  ]);
  return gradeBulk({ conversation, trace });
}

test('151226: HAPI preserved, validation failures reported separately', () => {
  assert.deepEqual(grade(revised).failures, []);
});
test('151226: reject broad catch, legacy fallback and unchecked replacement', () => {
  assert.ok(grade(revised.replace('IssueUpdateValidationException', 'Throwable')).failures.includes('skip_validation'));
  const fallback = revised.replace('skipped <<', 'issueManager.updateIssue(user, issue, null, false); skipped <<');
  assert.ok(grade(fallback).failures.includes('no_legacy_drafts'));
  assert.ok(grade(revised, fallback).failures.includes('checked_2'));
  assert.ok(grade('def user = ComponentAccessor.jiraAuthenticationContext.loggedInUser\n' + revised).failures.includes('hapi_2'));
});
