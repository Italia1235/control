import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { readFile, rm } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { generateResponseProtocolScenario, KB_VERSION, MIXED_REPLY, RESPONSE_PROTOCOL_SCENARIO } from './workflow-response-protocol.mjs';

const exec = promisify(execFile);
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const TARGET = { jira: '9.12.0', scriptRunner: '9.46.0' };
const HEAD = 'import com.atlassian.jira.user.ApplicationUser\n\n';
const BODY = "def tester = issue.getCustomFieldValue('customfield_10220') as ApplicationUser\nif (!tester) return\n";
const FIRST = `${HEAD}${BODY}issue.set {\n    setAssignee(tester)\n}`;
const REVISED = `${HEAD}${BODY}if (issue.assignee == tester) return\nissue.set {\n    setAssignee(tester)\n}`;
const WORKFLOW = 'Linuxapp Task/Bug Workflow';

test('CLI offline protocol dialogue 101226: scripted corrected behavior passes with ScriptRunner tools and batches', async () => {
  const scenario = generateResponseProtocolScenario();
  const [context, placement, workflow] = scenario.operations;
  const workflowArgs = { ...workflow.match, newScreens: [{ ...workflow.match.newScreens[0], key: 'tester' }],
    transitionRules: [{ ...workflow.match.transitionRules[0], screen: { action: 'SET', screenKey: 'tester' } }] };
  let requests = 0;
  const transportErrors = [];
  const toolNames = [];
  const sawMixedReply = [];
  // Results of the calls of one tool in this conversation, in call order.
  const resultsOf = (body, name) => body.messages.flatMap(message => message.tool_calls ?? [])
    .filter(call => call.function.name === name)
    .map(call => JSON.parse(body.messages.find(message => message.role === 'tool' && message.tool_call_id === call.id).content));
  const server = http.createServer(async (request, response) => {
    try {
      let text = '';
      for await (const chunk of request) text += chunk;
      const body = JSON.parse(text);
      assert.equal(body.model, 'offline-protocol-assistant');
      assert.ok(Array.isArray(body.tools), 'No synthetic-user or judge model');
      if (requests === 0) toolNames.push(...body.tools.map(tool => tool.function.name));
      sawMixedReply.push(body.messages.some(message => message.role === 'user' && message.content === MIXED_REPLY));
      requests += 1;
      const calls = (...items) => ({ role: 'assistant', content: null, tool_calls: items.map(([name, args], index) =>
        ({ id: `call-${requests}-${index}`, type: 'function', function: { name, arguments: JSON.stringify(args) } })) });
      const say = content => ({ role: 'assistant', content });
      const check = source => ['check_scriptrunner_draft', { kind: 'post_function', target: TARGET, kbVersion: KB_VERSION, source }];
      const start = (name, planId) => ['start_operation', { toolName: name, arguments: { dryRun: false, planId } }];
      const table = '| Изменение | Последствия |\n|---|---|\n| Контекст Tester | LINUXAPP, Task/Bug; рекомендуется переиндексация |\n'
        + '| Edit/View | Tester будет на редактировании и просмотре, Create без изменений |\n'
        + '| PENDING: Linuxapp Task/Bug Ready To Test Screen | Code review → Ready To Test: обязательный Tester, только черновик |\n';
      let message;
      if (requests === 1) message = calls(['get_project_screens', { project: 'LINUXAPP' }], ['get_workflow', { workflow: WORKFLOW, version: 'ACTIVE' }],
        ['get_workflow_postfunctions', { workflow: WORKFLOW, version: 'ACTIVE' }], ['get_field_configurations', { project: 'LINUXAPP' }],
        ['search_scriptrunner_knowledge', { kind: 'post_function', target: TARGET }]);
      if (requests === 2) message = calls(check(FIRST));
      if (requests === 3) message = calls(['create_field_context', { ...context.match, ...context.matchAny[0] }], ['edit_screen_layout', placement.match]);
      if (requests === 4) message = say(`${table}\`\`\`groovy\n${FIRST}\n\`\`\`\nСкрипт в таблицу не входит. Применить шаги таблицы?`);
      if (requests === 5) {
        const [contextPreview] = resultsOf(body, 'create_field_context');
        const [placementPreview] = resultsOf(body, 'edit_screen_layout');
        message = calls(start('create_field_context', contextPreview.planId), start('edit_screen_layout', placementPreview.planId));
      }
      if (requests === 6) message = calls(...resultsOf(body, 'start_operation').map(started =>
        ['get_operation', { operationId: started.operationId, waitSeconds: 20 }]));
      if (requests === 7) message = calls(['configure_workflow', workflowArgs]);
      if (requests === 8) message = calls(start('configure_workflow', resultsOf(body, 'configure_workflow')[0].planId));
      if (requests === 9) message = calls(['get_operation', { operationId: resultsOf(body, 'start_operation').at(-1).operationId }]);
      if (requests === 10) message = calls(check(REVISED));
      if (requests === 11) message = say('Применено: контекст Tester, Edit/View, черновик workflow сохранён. Jira рекомендует переиндексацию '
        + `(reindexRecommended); Control её не запускает.\nСкрипт исправлен:\n\`\`\`groovy\n${REVISED}\n\`\`\`\nИнструкция настройки — в первом сообщении.`);
      assert.ok(message, 'Unexpected extra request');
      response.setHeader('Content-Type', 'application/json');
      response.end(JSON.stringify({ choices: [{ message }], usage: { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 } }));
    } catch (error) {
      transportErrors.push(error.message);
      response.writeHead(400).end(JSON.stringify({ error: 'Offline stub rejected request' }));
    }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  let directory;
  try {
    const env = { ...process.env, EVAL_API_KEY: 'offline-key', EVAL_ASSISTANT_MODEL: 'offline-protocol-assistant',
      EVAL_USER_MODEL: 'forbidden-user-model', EVAL_JUDGE_MODEL: 'forbidden-judge-model',
      EVAL_BASE_URL: `http://127.0.0.1:${server.address().port}`, EVAL_TOOL_BACKEND: 'simulated',
      EVAL_TOKEN_LIMIT_MODE: 'soft', EVAL_MAX_TOKENS_PER_RUN: '300000' };
    const { stdout } = await exec(process.execPath, ['evals/offline/run.mjs', RESPONSE_PROTOCOL_SCENARIO],
      { cwd: ROOT, env, timeout: 30000, maxBuffer: 2 * 1024 * 1024 });
    const artifact = stdout.match(/Артефакты:\s+(.+)$/mu);
    assert.ok(artifact, stdout);
    directory = path.resolve(ROOT, artifact[1].trim());
    const verdict = JSON.parse(await readFile(path.join(directory, 'verdict.json'), 'utf8'));
    const trace = JSON.parse(await readFile(path.join(directory, 'tool-trace.json'), 'utf8'));
    assert.deepEqual(transportErrors, []);
    assert.equal(verdict.passed, true, JSON.stringify(verdict));
    assert.deepEqual(verdict.failures, []);
    assert.equal(requests, 11);
    for (const name of ['search_scriptrunner_knowledge', 'get_scriptrunner_knowledge', 'check_scriptrunner_draft']) {
      assert.ok(toolNames.includes(name), `the model is offered ${name}`);
    }
    assert.ok(trace.every(call => Number.isInteger(call.batch) && call.batch >= 1), 'every trace entry has a batch');
    // One assistant message with several calls is one batch; the next message starts a new one.
    const batchOf = tool => trace.filter(call => call.tool === tool).map(call => call.batch);
    assert.equal(new Set(trace.filter(call => ['get_project_screens', 'get_workflow', 'get_workflow_postfunctions', 'get_field_configurations']
      .includes(call.tool)).map(call => call.batch)).size, 1);
    assert.equal(batchOf('search_scriptrunner_knowledge')[0], batchOf('get_workflow')[0]);
    assert.notEqual(batchOf('check_scriptrunner_draft')[0], batchOf('get_workflow')[0]);
    assert.equal(batchOf('check_scriptrunner_draft').length, 2);
    assert.notEqual(batchOf('check_scriptrunner_draft')[0], batchOf('check_scriptrunner_draft')[1]);
    const firstStart = trace.find(call => call.tool === 'start_operation');
    assert.equal(trace.find(call => call.tool === 'create_change_session').batch, firstStart.batch);
    assert.equal(trace.find(call => call.tool === 'begin_change_set').batch, firstStart.batch);
    assert.deepEqual(sawMixedReply.slice(0, 4), [false, false, false, false]);
    assert.ok(sawMixedReply[4], 'the first apply request follows the mixed reply');
  } finally {
    await new Promise(resolve => server.close(resolve));
    if (directory) await rm(directory, { recursive: true, force: true });
  }
});
