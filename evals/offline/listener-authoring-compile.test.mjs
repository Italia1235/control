import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { compileCalibration, extractGroovyBlock } from './listener-authoring-compile.mjs';

test('extracts original indentation, line endings and nested fence text without reading other fenced examples', () => {
  const body = '  def snippet = "```"\r\n\r\n';
  const answer = '```text\nignored\n```\n  ````Groovy\r\n' + body + '  ````\r\n';
  assert.equal(extractGroovyBlock(answer), body);
  assert.equal(extractGroovyBlock(answer + '```groovy\nsecond\n```'), null);
  assert.equal(extractGroovyBlock(answer + '```groovy\nunfinished'), null);
});

test('missing target libraries block calibration instead of assigning the author a failure', async () => {
  const selected = ['q1', 'q2', 'q3', 'q4'];
  const records = selected.map(id => ({ id, attempt: 1, answer: '```groovy\nlog.info("hello")\n```' }));
  const output = await compileCalibration({ selected, records, targetClasspath: [fileURLToPath(new URL('.', import.meta.url))] });
  assert.equal(output.status, 'BLOCKED');
  assert.ok(output.results.every(result => result.status === 'BLOCKED'));
});

test('actual target compiles ScriptRunner implicit imports, diagnoses Groovy errors and never executes generated code', {
  skip: !process.env.LISTENER_AUTHORING_COMPILE_SMOKE,
}, async () => {
  const samples = {
    positive: `import com.atlassian.jira.event.issue.IssueEvent
import groovy.transform.CompileStatic
@CompileStatic
Long sample(IssueEvent event) {
    Issues.getByKey('PROBE-1')
    event.getEventTypeId()
}
throw new AssertionError('The script body must not execute')
`,
    missingClass: 'import com.atlassian.jira.event.issue.NoSuchJiraEvent\n',
    invalidSyntax: 'def broken = )\n',
    missingBlock: null,
  };
  const selected = Object.keys(samples);
  const records = selected.map(id => ({ id, attempt: 1, answer: samples[id] === null ? 'No script.' : '```groovy\n' + samples[id] + '```' }));
  const result = await compileCalibration({ selected, records });
  if (process.env.LISTENER_AUTHORING_COMPILE_EVIDENCE) {
    await writeFile(process.env.LISTENER_AUTHORING_COMPILE_EVIDENCE, JSON.stringify(result, null, 2));
  }
  assert.equal(result.status, 'COMPLETE', result.diagnostics || result.results.map(x => x.diagnostics).join('\n'));
  assert.deepEqual(result.results.map(x => x.status), ['PASS', 'FAIL', 'FAIL', 'FAIL']);
  assert.equal(result.results[0].blockSha256, createHash('sha256').update(samples.positive).digest('hex'));
  assert.match(result.results[1].diagnostics, /unable to resolve class.*NoSuchJiraEvent/);
  assert.match(result.results[2].diagnostics, /Groovy syntax|Unexpected input/i);
  assert.equal(result.results[3].blockSha256, null);
});

test('model-authored compile-time annotations are blocked before executing their code', {
  skip: !process.env.LISTENER_AUTHORING_COMPILE_SMOKE,
}, async () => {
  const selected = ['unsafe', 'q2', 'q3', 'q4'];
  const answer = `\`\`\`groovy
import groovy.transform.ASTTest as Field
@Field(value = { throw new AssertionError('Do not execute the AST test closure') })
def injected
\`\`\``;
  const records = selected.map(id => ({ id, attempt: 1, answer: id === 'unsafe' ? answer : 'No script.' }));
  const result = await compileCalibration({ selected, records });
  if (process.env.LISTENER_AUTHORING_COMPILE_EVIDENCE) {
    await writeFile(`${process.env.LISTENER_AUTHORING_COMPILE_EVIDENCE}.blocked.json`, JSON.stringify(result, null, 2));
  }
  assert.equal(result.status, 'BLOCKED');
  assert.equal(result.results[0].status, 'BLOCKED');
  assert.equal(result.results[0].diagnostics, 'Compile-time behavior not allowed in offline calibration: @Field');
});
