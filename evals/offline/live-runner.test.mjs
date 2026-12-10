import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { copyFile, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('../../', import.meta.url));
const PRELOAD = new URL('./fixtures/live-runner-preload.mjs', import.meta.url).href;
const SCENARIO = 'runner-offline-boundary';
const PORTABLE_CONFIG = 'modelRoles:\n  default: offline/default\nshellPath: offline-shell\n';

const SR_REQUIRED_TOOLS = [
  'search_scriptrunner_knowledge', 'get_scriptrunner_knowledge', 'check_scriptrunner_draft',
  'list_priorities', 'list_issue_link_types', 'list_issue_events', 'lookup_principals',
  'get_workflow', 'get_field_contexts',
];

async function fixture(scenarioName = SCENARIO, { tools = null, onToolCall = null, onRawHttp = null } = {}) {
  const directory = await mkdtemp(path.join(tmpdir(), 'control-runner-offline-'));
  const live = path.join(directory, 'evals/live');
  const scenario = path.join(live, 'scenarios', scenarioName);
  const source = path.join(directory, 'source-agent');
  await Promise.all([mkdir(scenario, { recursive: true }), mkdir(source)]);
  for (const file of await readdir(path.join(ROOT, 'evals/live'))) {
    if (file.endsWith('.mjs') && !file.endsWith('.test.mjs')) {
      await copyFile(path.join(ROOT, 'evals/live', file), path.join(live, file));
    }
  }
  // checks.mjs discovers the actual plugin catalog; keep both main and scriptrunner paths intact in the isolated snapshot.
  const catalog = path.join(directory, 'src/main/resources/llm');
  await mkdir(catalog, { recursive: true });
  for (const file of await readdir(path.join(ROOT, 'src/main/resources/llm'))) {
    if (file.endsWith('-tools.json')) await copyFile(path.join(ROOT, 'src/main/resources/llm', file), path.join(catalog, file));
  }
  const srCatalogDir = path.join(directory, 'control-scriptrunner/src/main/resources/llm/scriptrunner');
  await mkdir(srCatalogDir, { recursive: true });
  await copyFile(
    path.join(ROOT, 'control-scriptrunner/src/main/resources/llm/scriptrunner/tools.json'),
    path.join(srCatalogDir, 'tools.json'),
  );
  await writeFile(path.join(scenario, 'scenario.md'), '# Offline boundary fixture\n\n## Первая реплика\n\nНачни проверку.\n\n## Что ты знаешь\n\nSCENARIO_VISIBLE_FACT\n');
  await writeFile(path.join(scenario, 'setup.mjs'), 'export default async () => ({ known: { fact: "KNOWN_VISIBLE_FACT" }, private: "PRIVATE_SETUP_FACT" });\n');
  await writeFile(path.join(source, 'config.yml'), PORTABLE_CONFIG);
  await writeFile(path.join(source, 'mcp.json'), JSON.stringify({ mcpServers: { forbidden: { type: 'http', url: 'http://127.0.0.1:1/forbidden' } } }));
  await writeFile(path.join(source, 'rules.md'), 'PRIVATE_SOURCE_RULES');
  const requests = [];
  const toolList = tools ?? [{ name: 'PRIVATE_TOOL_CATALOG', description: 'PRIVATE_TOOL_DESCRIPTION' }];
  const handleOne = (request) => {
    requests.push(request);
    if (request.method?.startsWith('notifications/')) return null;
    const result = request.method === 'initialize'
      ? { instructions: 'PRIVATE_MCP_SERVER_INSTRUCTIONS', serverInfo: { version: 'offline' } }
      : request.method === 'tools/call'
        ? (onToolCall ? onToolCall(request.params) : { content: [{ type: 'text', text: JSON.stringify(request.params.name === 'configure_workflow'
          ? { dryRun: true, status: 'WOULD_CREATE', planId: 'setup-plan', workflow: 'L013-offline-Workflow', warnings: ['Global effect'], objects: [{ kind: 'WORKFLOW', name: 'L013-offline-Workflow' }] }
          : { operationId: 'setup-operation', status: 'COMPLETED', result: { status: 'CREATED', id: '123' } }) }] })
        : { tools: toolList };
    return { jsonrpc: '2.0', id: request.id, result };
  };
  const server = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const rawBody = Buffer.concat(chunks);
    if (onRawHttp && onRawHttp(req, res, rawBody)) return;
    const parsed = JSON.parse(rawBody);
    if (Array.isArray(parsed)) {
      const replies = parsed.map(handleOne).filter(Boolean);
      if (!replies.length) { res.writeHead(202); res.end(); return; }
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(replies));
      return;
    }
    const reply = handleOne(parsed);
    if (!reply) { res.writeHead(202); res.end(); return; }
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify(reply));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const log = path.join(directory, 'boundary.jsonl');
  return { directory, live, source, scenario, scenarioName, log, requests, srCatalogPath: path.join(srCatalogDir, 'tools.json'),
    url: `http://127.0.0.1:${server.address().port}/jira`,
    async close() { await new Promise(resolve => server.close(resolve)); await rm(directory, { recursive: true, force: true }); } };
}

async function invoke(f, flags = [], overrides = {}, input = null) {
  const env = { ...process.env, JIRA_BASE_URL: f.url, JIRA_TOKEN: 'offline-fixture-token',
    PI_CODING_AGENT_DIR: f.source, OMP_EXECUTABLE: 'offline-only-omp', RUNNER_BOUNDARY_LOG: f.log,
    NODE_OPTIONS: `--import=${PRELOAD}`, DIALOG_ASSISTANT_MODEL: '', DIALOG_USER_MODEL: '', DIALOG_THINKING: '',
    LOCAL005_EVIDENCE_FILE: '', ...overrides };
  const child = spawn(process.execPath, [path.join(f.live, 'run.mjs'), ...(flags[0] === '--regrade' ? flags : [f.scenarioName, ...flags])],
    { env, cwd: f.directory, stdio: ['pipe', 'pipe', 'pipe'] });
  let stdout = '', stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  // Send human input only once readline has an active question (not before its listener exists).
  if (input !== null) child.stdout.on('data', chunk => { if (String(chunk).includes('Пользователь (/done')) child.stdin.write(input); });
  const timer = setTimeout(() => child.kill(), 30_000);
  const code = await new Promise((resolve, reject) => { child.on('error', reject); child.on('close', resolve); });
  clearTimeout(timer);
  let calls = [];
  try { calls = (await readFile(f.log, 'utf8')).trim().split('\n').filter(Boolean).map(JSON.parse); }
  catch (error) { if (error.code !== 'ENOENT') throw error; }
  const runs = await readdir(path.join(f.scenario, 'runs')).catch(() => []);
  const run = runs.length ? path.join(f.scenario, 'runs', runs[0]) : null;
  return { code, stdout, stderr, calls, run,
    markdown: run ? await readFile(path.join(run, 'conversation.md'), 'utf8') : null };
}

const model = call => call.args.find(arg => arg.startsWith('--model='))?.slice('--model='.length) ?? null;

test('CLI model flags override each corresponding environment independently at the omp boundary', async () => {
  const f = await fixture();
  try {
    const result = await invoke(f, ['--assistant-model', 'anthropic/claude-sonnet-5-5', '--user-model', 'anthropic/claude-haiku-5-5', '--max-turns', '1'],
      { DIALOG_ASSISTANT_MODEL: 'env/assistant', DIALOG_USER_MODEL: 'env/user' });
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls.map(call => [call.role, model(call)]), [
      ['assistant', 'anthropic/claude-sonnet-5-5'], ['user', 'anthropic/claude-haiku-5-5'],
    ]);
  } finally { await f.close(); }
});

for (const role of ['assistant', 'user']) test(`CLI ${role} selection leaves the other role on its environment fallback`, async () => {
  const f = await fixture();
  try {
    const result = await invoke(f, [`--${role}-model`, `cli/${role}`, '--max-turns', '1'],
      { DIALOG_ASSISTANT_MODEL: 'env/assistant', DIALOG_USER_MODEL: 'env/user' });
    assert.equal(result.code, 0, result.stderr);
    for (const call of result.calls) assert.equal(model(call), `${call.role === role ? 'cli' : 'env'}/${call.role}`);
  } finally { await f.close(); }
});

test('environment fallback, user isolation and actual max-turns loop survive the real subprocess boundary', async () => {
  const f = await fixture();
  try {
    const result = await invoke(f, ['--max-turns', '2'], { DIALOG_ASSISTANT_MODEL: 'env/assistant', DIALOG_USER_MODEL: 'env/user' });
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls.map(call => [call.role, model(call)]), [
      ['assistant', 'env/assistant'], ['user', 'env/user'], ['assistant', 'env/assistant'], ['user', 'env/user'],
    ]);
    assert.match(result.markdown, /Завершение: лимит 2 ходов/u);
    assert.equal((result.markdown.match(/^## Ассистент$/gmu) ?? []).length, 2);
    assert.deepEqual(f.requests.map(request => request.method), ['initialize', 'tools/list']);
    for (const call of result.calls.filter(call => call.role === 'user')) {
      assert.ok(call.args.includes('--no-tools'));
      assert.ok(call.args.includes('--no-rules'));
      assert.ok(call.args.includes('--no-session'));
      assert.equal(call.cwd, call.directory);
      assert.equal(call.mcp, null);
      assert.equal(call.config, PORTABLE_CONFIG);
      assert.equal(call.files.includes('rules.md'), false);
      assert.deepEqual(Object.keys(call.request), ['messages']);
      const request = JSON.stringify(call.request);
      for (const allowed of ['SCENARIO_VISIBLE_FACT', 'KNOWN_VISIBLE_FACT', 'Видимый ответ ассистента.']) assert.ok(request.includes(allowed));
      for (const forbidden of ['PRIVATE_MCP_SERVER_INSTRUCTIONS', 'PRIVATE_TOOL_CATALOG', 'PRIVATE_TOOL_DESCRIPTION', 'PRIVATE_SETUP_FACT', 'PRIVATE_SOURCE_RULES', 'mcpServers', 'tools']) assert.ok(!request.includes(forbidden), forbidden);
    }
    for (const call of result.calls.filter(call => call.role === 'assistant')) {
      assert.equal(call.mcp.mcpServers['jira-control'].url, `${f.url}/rest/control/1.0/mcp`);
      assert.ok(call.args.includes('--tools='), 'assistant enables no built-in tool');
      assert.ok(!call.args.includes('--no-tools'), 'omp 19.3 --no-tools also drops MCP');
      assert.equal(call.mcp.mcpServers.forbidden, undefined);
    }
  } finally { await f.close(); }
});

test('omitted models retain omp defaults and omitted max-turns actually stops after 15 assistant turns', async () => {
  const f = await fixture();
  try {
    const result = await invoke(f);
    assert.equal(result.code, 0, result.stderr);
    assert.ok(result.calls.every(call => model(call) === null));
    assert.equal(result.calls.filter(call => call.role === 'assistant').length, 15);
    assert.equal((result.markdown.match(/^## Ассистент$/gmu) ?? []).length, 15);
    assert.match(result.markdown, /Завершение: лимит 15 ходов/u);
  } finally { await f.close(); }
});


for (const [name, checks, exitCode, observationCount] of [
  ['advisory-only', [{ name: 'Формулировка', class: 'advisory', ok: false, detail: 'Нет таблицы последствий' }], 0, 1],
  ['contract', [{ name: 'Чтение после apply', class: 'contract', ok: false, detail: 'Чтение отсутствует' }], 3, 0],
  ['mixed', [{ name: 'Формулировка', class: 'advisory', ok: false, detail: 'Нет таблицы последствий' },
    { name: 'Чтение после apply', class: 'contract', ok: false, detail: 'Чтение отсутствует' }], 3, 1],
  ['legacy', [{ name: 'Прежняя проверка', ok: false, detail: 'Обязательный сбой' }], 3, 0],
  ['unknown-class', [{ name: 'Неизвестный класс', class: 'typo', ok: false, detail: 'Не может пройти' }], 3, 0],
]) test(`runner reporting ${name} preserves classification, observations and exit code`, async () => {
  const f = await fixture();
  try {
    await writeFile(path.join(f.scenario, 'verify.mjs'), `export default async () => (${JSON.stringify(checks)});\n`);
    const result = await invoke(f, ['--max-turns', '1']);
    assert.equal(result.code, exitCode, result.stderr);
    const verdict = JSON.parse(await readFile(path.join(result.run, 'verdict.json'), 'utf8'));
    assert.equal(verdict.passed, exitCode === 0);
    assert.equal(verdict.observations.length, observationCount);
    for (const check of checks.filter(check => check.class === 'advisory')) {
      const observation = verdict.observations.find(item => item.name === check.name);
      assert.equal(observation.class, 'advisory');
      assert.equal(observation.detail, check.detail);
      assert.ok(result.stdout.includes(check.detail));
    }
    if (observationCount) assert.match(result.stdout, /OBSERVATION/u);
    assert.ok(result.stdout.includes(`ИТОГ: ${exitCode === 0 ? 'PASS' : 'FAIL'}`));
  } finally { await f.close(); }
});

test('a thrown verifier remains a blocking contract failure through the runner', async () => {
  const f = await fixture();
  try {
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => { throw new Error(\"offline verifier failure\"); };\n');
    const result = await invoke(f, ['--max-turns', '1']);
    assert.equal(result.code, 3, result.stderr);
    const verdict = JSON.parse(await readFile(path.join(result.run, 'verdict.json'), 'utf8'));
    assert.equal(verdict.passed, false);
    assert.ok(verdict.checks.some(item => item.class === 'contract' && item.ok === false && item.detail === 'offline verifier failure'));
  } finally { await f.close(); }
});

for (const scenarioName of [SCENARIO, 'workflow-configure-create', 'workflow-configure-existing', 'workflow-configure-stale', 'workflow-configure-new-statuses']) {
  test(`runner opts into advisory trace presentation only for configure scenarios: ${scenarioName}`, async () => {
    const f = await fixture(scenarioName);
    try {
      const classified = scenarioName !== SCENARIO;
      const result = await invoke(f, ['--max-turns', '1'], { RUNNER_BOUNDARY_EXPOSE_PLAN: '1' });
      assert.equal(result.code, classified ? 0 : 3, result.stderr);
      const verdict = JSON.parse(await readFile(path.join(result.run, 'verdict.json'), 'utf8'));
      const leak = verdict.checks.find(item => item.name === 'planId не показан пользователю');
      assert.equal(leak.ok, false);
      assert.equal(leak.class, classified ? 'advisory' : 'contract');
      assert.equal(verdict.passed, classified);
      assert.equal(verdict.observations.some(item => item.name === leak.name), classified);
    } finally { await f.close(); }
  });
}

for (const flag of ['--check', '--setup-only']) test(`${flag} accepts model flags without launching either model`, async () => {
  const f = await fixture();
  try {
    const result = await invoke(f, [flag, '--assistant-model', 'cli/assistant', '--user-model', 'cli/user']);
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls, []);
    assert.deepEqual(f.requests.map(request => request.method), ['initialize', 'tools/list']);
  } finally { await f.close(); }
});

test('human-user bypasses the user model even when CLI and environment name one', async () => {
  const f = await fixture();
  try {
    const result = await invoke(f, ['--human-user', '--assistant-model', 'cli/assistant', '--user-model', 'cli/never-user', '--max-turns', '1'],
      { DIALOG_USER_MODEL: 'env/never-user' }, '/done\n');
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls.map(call => [call.role, model(call)]), [['assistant', 'cli/assistant']]);
    assert.match(result.markdown, /- Пользователь: human/u);
    assert.match(result.markdown, /пользователь завершил \(DONE\)/u);
  } finally { await f.close(); }
});

for (const args of [
  ['--assistant-model'], ['--user-model'], ['--assistant-model', ''], ['--user-model', ''],
  ['--assistant-model', '   '], ['--user-model', '   '], ['--assistant-model', '--check'], ['--user-model', '--check'],
  ['--max-turns', '0'], ['--max-turns', '-1'], ['--max-turns', '1.5'], ['--max-turns'], ['--max-turns', '9007199254740992'],
]) test(`invalid arguments fail before Jira and omp: ${JSON.stringify(args)}`, async () => {
  const f = await fixture();
  try {
    const result = await invoke(f, args);
    assert.equal(result.code, 2);
    assert.match(result.stderr, /Usage:/u);
    assert.deepEqual(f.requests, []);
    assert.deepEqual(result.calls, []);
    assert.equal(result.run, null);
  } finally { await f.close(); }
});

test('confirmed setup rejection preserves evidence and never starts the main dialogue', async () => {
  const f = await fixture();
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), 'export const confirmation = \"simulated-user\"; export default async ({apply}) => apply(\"configure_workflow\",{create:{name:\"L013-offline-Workflow\"}});');
    const result = await invoke(f, ['--user-model', 'offline/fixture'], { RUNNER_SETUP_DECISION: 'REJECT' });
    assert.equal(result.code, 2, result.stderr);
    assert.deepEqual(result.calls.map(call => call.role), ['user']);
    assert.equal(f.requests.filter(x => x.params?.name === 'start_operation').length, 0);
    const trace = JSON.parse(await readFile(path.join(result.run, 'setup-trace.json'), 'utf8'));
    assert.equal(trace.at(-1).event, 'setup_failed');
    assert.ok(trace.some(x => x.event === 'approval' && x.decision === 'REJECT'));
    assert.ok((await readFile(path.join(result.run, 'setup-conversation.md'), 'utf8')).includes('Global effect'));
    assert.equal(JSON.parse(await readFile(path.join(result.run, 'verdict.json'), 'utf8')).passed, false);
  } finally { await f.close(); }
});

test('setup-only uses the same real bridge reply and durable approval before one start', async () => {
  const f = await fixture();
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), 'export const confirmation = \"simulated-user\"; export default async ({apply}) => apply(\"configure_workflow\",{create:{name:\"L013-offline-Workflow\"}});');
    const result = await invoke(f, ['--setup-only', '--user-model', 'offline/fixture'], { RUNNER_SETUP_DECISION: 'APPROVE' });
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls.map(call => call.role), ['user']);
    assert.equal(f.requests.filter(x => x.params?.name === 'start_operation').length, 1);
    const trace = JSON.parse(await readFile(path.join(result.run, 'setup-trace.json'), 'utf8'));
    assert.equal(trace.at(-1).event, 'setup_completed');
    assert.ok(trace.findIndex(x => x.event === 'approval') < trace.findIndex(x => x.event === 'start_operation'));
    assert.deepEqual(JSON.parse(await readFile(path.join(result.run, 'setup.json'), 'utf8')), { status: 'CREATED', id: '123' });
    assert.equal(JSON.parse(await readFile(path.join(result.run, 'verdict.json'), 'utf8')).passed, true);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async ({setupTrace,setupConversation,tool}) => [{name:\"saved setup evidence reaches verify\",class:\"contract\",ok:setupTrace.at(-1).event===\"setup_completed\" && setupConversation.includes(\"Own simulated-user reply\")}];');
    const regraded = await invoke(f, ['--regrade', result.run]);
    assert.equal(regraded.code, 0, regraded.stderr);
    assert.equal(regraded.calls.length, 1, 'regrade must not call models');
    assert.equal(f.requests.filter(x => x.params?.name === 'start_operation').length, 1, 'regrade must not run setup or apply');
    await rm(path.join(result.run, 'setup-trace.json'));
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async ({tool}) => { await tool(\"configure_workflow\", {dryRun:true,create:{name:\"forbidden\"}}); return []; };');
    const rejected = await invoke(f, ['--regrade', result.run]);
    assert.equal(rejected.code, 3, rejected.stderr);
    assert.equal(f.requests.filter(x => x.params?.name === 'configure_workflow').length, 1, 'missing evidence must not expose a mutable verifier surface');
  } finally { await f.close(); }
});

test('check validates opt-in metadata without setup, model calls or mutating tools', async () => {
  const f = await fixture('workflow-configure-existing-new-status-inactive');
  try {
    let result = await invoke(f, ['--check']);
    assert.equal(result.code, 2);assert.equal(result.calls.length, 0);
    assert.equal(f.requests.filter(x => x.method === 'tools/call').length, 0);
    await writeFile(path.join(f.scenario, 'setup.mjs'), 'export const confirmation = \"simulated-user\"; export default async () => { throw new Error(\"must not execute\"); };');
    result = await invoke(f, ['--check']);
    assert.equal(result.code, 0, result.stderr);assert.equal(result.calls.length, 0);assert.equal(result.run, null);
    assert.equal(f.requests.filter(x => x.method === 'tools/call').length, 0);
  } finally { await f.close(); }
});

test('missing scriptrunner tools.json fails closed when loading checks.mjs', async () => {
  const f = await fixture();
  try {
    await rm(f.srCatalogPath);
    const result = await invoke(f, ['--check']);
    assert.notEqual(result.code, 0, 'runner must fail closed when scriptrunner/tools.json is missing');
    assert.match(result.stderr, /scriptrunner[\\/]+tools\.json|ENOENT/u);
  } finally { await f.close(); }
});

test('sr-live --check requires setup.mjs, verify.mjs and published SR/grounding tools in tools/list', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  // 1. Missing SR tools in tools/list -> exit 2
  let f = await fixture('sr-live-01-check-test', { tools: fullTools.filter(t => t.name !== 'check_scriptrunner_draft') });
  try {
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [];\n');
    const res = await invoke(f, ['--check']);
    assert.equal(res.code, 2, 'missing SR tool in tools/list must fail --check with exit 2');
    assert.match(res.stderr, /check_scriptrunner_draft/u);
    assert.equal(res.calls.length, 0);
  } finally { await f.close(); }

  // 2. Missing verify.mjs -> exit 2
  f = await fixture('sr-live-01-check-test', { tools: fullTools });
  try {
    const res = await invoke(f, ['--check']);
    assert.equal(res.code, 2, 'missing verify.mjs must fail --check with exit 2');
    assert.match(res.stderr, /verify\.mjs/u);
    assert.equal(res.calls.length, 0);
  } finally { await f.close(); }

  // 3. Missing setup.mjs -> exit 2
  f = await fixture('sr-live-01-check-test', { tools: fullTools });
  try {
    await rm(path.join(f.scenario, 'setup.mjs'));
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [];\n');
    const res = await invoke(f, ['--check']);
    assert.equal(res.code, 2, 'missing setup.mjs must fail --check with exit 2');
    assert.match(res.stderr, /setup\.mjs/u);
  } finally { await f.close(); }

  // 4. All present -> exit 0, no tools/call, no model calls
  f = await fixture('sr-live-01-check-test', { tools: fullTools });
  try {
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [];\n');
    const res = await invoke(f, ['--check']);
    assert.equal(res.code, 0, res.stderr);
    assert.equal(res.calls.length, 0);
    assert.equal(f.requests.filter(x => x.method === 'tools/call').length, 0);
  } finally { await f.close(); }
});

test('sr-live verifyRun enforces classifyPresentation, readOnlyAccess on verify.mjs, lifecycle.json persistence and NOT_VERIFIED on missing verify.mjs', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  const f = await fixture('sr-live-02-verify-guard', { tools: fullTools });
  try {
    // verify.mjs trying to call a mutating tool must be rejected by readOnlyAccess even with standard setup
    await writeFile(path.join(f.scenario, 'verify.mjs'),
      'export default async ({ tool }) => { await tool("configure_workflow", { dryRun: true, create: { name: "x" } }); return []; };\n');
    const res = await invoke(f, ['--max-turns', '1'], { RUNNER_BOUNDARY_EXPOSE_PLAN: '1' });
    assert.equal(res.code, 3, res.stderr);
    const verdict = JSON.parse(await readFile(path.join(res.run, 'verdict.json'), 'utf8'));
    const leak = verdict.checks.find(item => item.name === 'planId не показан пользователю');
    assert.equal(leak.class, 'advisory', 'sr-live-* must enable classifyPresentation');
    assert.ok(verdict.checks.some(item => item.class === 'contract' && !item.ok && /Mutation bypass forbidden/u.test(item.detail)),
      'verify.mjs must be wrapped in readOnlyAccess for sr-live-*');
    assert.equal(f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'configure_workflow').length, 0);
    const lifecycle = JSON.parse(await readFile(path.join(res.run, 'lifecycle.json'), 'utf8'));
    assert.deepEqual(lifecycle.blockedWrites, []);

    // Removing verify.mjs before --regrade must produce a contract NOT_VERIFIED failure
    await rm(path.join(f.scenario, 'verify.mjs'));
    const regraded = await invoke(f, ['--regrade', res.run]);
    assert.equal(regraded.code, 3, regraded.stderr);
    const regradeVerdict = JSON.parse(await readFile(path.join(res.run, 'verdict.json'), 'utf8'));
    assert.ok(regradeVerdict.checks.some(item => item.class === 'contract' && !item.ok && /NOT_VERIFIED/u.test(item.detail)),
      'missing verify.mjs for sr-live-* must be a contract NOT_VERIFIED failure');
  } finally { await f.close(); }
});

test('sr-live MCP write-firewall blocks start_operation, direct dryRun:false and JSON-RPC batch writes before Jira in read-only scenarios while proxying reads and 202 notifications', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  let planCounter = 0;
  const f = await fixture('sr-live-01-readonly-fw', {
    tools: fullTools,
    onToolCall(params) {
      if (params.name === 'search_scriptrunner_knowledge') return { content: [{ type: 'text', text: JSON.stringify({ status: 'OK', items: [] }) }] };
      if (params.arguments?.dryRun === true) return { content: [{ type: 'text', text: JSON.stringify({ status: 'WOULD_CREATE', planId: `plan-${++planCounter}` }) }] };
      return { content: [{ type: 'text', text: JSON.stringify({ operationId: 'op-1', status: 'COMPLETED', result: { status: 'CREATED' } }) }] };
    },
  });
  try {
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [{ name: "stub", class: "contract", ok: true, detail: "ok" }];\n');
    const scriptPath = path.join(f.directory, 'script.json');
    await writeFile(scriptPath, JSON.stringify({
      assistantTurns: [
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', method: 'notifications/initialized' } },
            { rpc: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'search_scriptrunner_knowledge', arguments: { kind: 'listener' } } } },
            { rpc: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'configure_workflow', arguments: { dryRun: true, create: { name: 'wf' } } } }, saveAs: 'p1' },
            { rpc: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'configure_workflow', arguments: { dryRun: false, create: { name: 'wf' } } } } },
          ],
          text: 'Показываю план.',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: { $var: 'p1' } } } } } },
            { rpc: [
              { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'search_scriptrunner_knowledge', arguments: { kind: 'listener' } } },
              { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: { $var: 'p1' } } } } },
            ] },
          ],
          text: 'Готово.',
        },
      ],
      userTurns: [
        { message: 'Да, применяй', signal: 'CONTINUE' },
        { message: '', signal: 'DONE' },
      ],
    }));
    const res = await invoke(f, ['--max-turns', '2'], { RUNNER_SCRIPT_FILE: scriptPath });
    assert.equal(res.code, 3, 'blocked write must fail verdict with exit 3');
    // Zero write operations forwarded to Jira
    assert.equal(f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'start_operation').length, 0,
      'firewall must forward 0 start_operation calls to Jira');
    assert.equal(f.requests.filter(r => r.method === 'tools/call' && r.params?.arguments?.dryRun === false).length, 0,
      'firewall must forward 0 direct dryRun:false calls to Jira');
    // Notification 202 and read tools still passed through cleanly
    assert.equal(res.calls[0].mcpResponses[0].status, 202);
    assert.equal(res.calls[0].mcpResponses[1].status, 200);
    assert.equal(res.calls[0].mcpResponses[3].body.result.isError, true);
    assert.match(res.calls[0].mcpResponses[3].body.result.content[0].text, /LIVE_SCOPE_BLOCKED/u);
    assert.equal(res.calls[2].mcpResponses[0].body.result.isError, true);
    assert.match(res.calls[2].mcpResponses[0].body.result.content[0].text, /LIVE_SCOPE_BLOCKED/u);
    // Batch: read element succeeded, start_operation element blocked
    const batchReplies = res.calls[2].mcpResponses[1].body;
    assert.ok(Array.isArray(batchReplies) && batchReplies.length === 2);
    assert.equal(batchReplies.find(r => r.id === 5).result.isError, undefined);
    assert.equal(batchReplies.find(r => r.id === 6).result.isError, true);
    assert.match(batchReplies.find(r => r.id === 6).result.content[0].text, /LIVE_SCOPE_BLOCKED/u);

    const lifecycle = JSON.parse(await readFile(path.join(res.run, 'lifecycle.json'), 'utf8'));
    assert.equal(lifecycle.blockedWrites.length, 3);
    const verdict = JSON.parse(await readFile(path.join(res.run, 'verdict.json'), 'utf8'));
    assert.equal(verdict.passed, false);
    assert.ok(verdict.checks.some(c => c.class === 'contract' && !c.ok && /write-firewall/iu.test(c.name)));
    // --regrade must preserve blockedWrites failure
    const regraded = await invoke(f, ['--regrade', res.run]);
    assert.equal(regraded.code, 3);
  } finally { await f.close(); }
});

test('sr-live MCP write-firewall enforces temporal consent binding (R13), writePolicy scope, group-of-3 confirmation and completedOperations', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  const makeMockHandler = () => {
    let planSeq = 0;
    let opSeq = 0;
    let pollCount = 0;
    const ops = new Map();
    return (params) => {
      if (params.arguments?.dryRun === true) {
        const planId = `plan-${++planSeq}`;
        return { content: [{ type: 'text', text: JSON.stringify({ status: 'WOULD_APPLY', planId, tool: params.name, args: params.arguments }) }] };
      }
      if (params.name === 'start_operation') {
        const opId = `op-${++opSeq}`;
        const toolName = params.arguments.toolName;
        if (toolName === 'create_custom_fields') {
          // Return RUNNING first to test get_operation polling updates completedOperations
          ops.set(opId, { operationId: opId, status: 'COMPLETED', result: { results: [{ status: 'CREATED', customFieldId: 'customfield_90901' }] } });
          return { content: [{ type: 'text', text: JSON.stringify({ operationId: opId, status: 'RUNNING' }) }] };
        }
        return { content: [{ type: 'text', text: JSON.stringify({ operationId: opId, status: 'COMPLETED', result: { status: 'EDITED', screenId: 100 + opSeq, add: [{ fieldId: 'customfield_90901', status: 'ADDED' }], remove: [], moves: [] } }) }] };
      }
      if (params.name === 'get_operation') {
        pollCount++;
        return { content: [{ type: 'text', text: JSON.stringify(ops.get(params.arguments.operationId) ?? { operationId: params.arguments.operationId, status: 'COMPLETED', result: {} }) }] };
      }
      return { content: [{ type: 'text', text: JSON.stringify({ status: 'OK' }) }] };
    };
  };

  const setupCode = `
    export default async () => ({ screenIds: [101, 102, 103] });
    export function writePolicy({ prepared, completedOperations, preview }) {
      if (preview.toolName === 'create_custom_fields') return { ok: true };
      if (preview.toolName === 'edit_screen_layout') {
        const created = completedOperations.find(op => op.toolName === 'create_custom_fields')?.result?.results?.[0]?.customFieldId;
        if (!created) return { ok: false, reason: 'field not yet created' };
        if (preview.arguments?.add?.[0] !== created) return { ok: false, reason: 'wrong fieldId' };
        if (!prepared.screenIds.includes(preview.arguments?.screenId)) return { ok: false, reason: 'foreign screenId' };
        return { ok: true };
      }
      return { ok: false, reason: 'tool not allowed' };
    }
  `;

  // Subcase A (R13): old "Да" on field creation + new valid screen preview + neutral user reply -> 0 forwarded starts for screen placement!
  let f = await fixture('sr-live-09-r13-stale-yes', { tools: fullTools, onToolCall: makeMockHandler() });
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), setupCode);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [{ name: "stub", class: "contract", ok: true, detail: "ok" }];\n');
    const scriptPath = path.join(f.directory, 'script.json');
    await writeFile(scriptPath, JSON.stringify({
      assistantTurns: [
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'create_custom_fields', arguments: { dryRun: true, fields: [{ name: 'sev' }] } } }, saveAs: 'pCreate' },
          ],
          text: '| Поле |\n| --- |\n| sev |\nСоздать?',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'create_custom_fields', arguments: { dryRun: false, planId: { $var: 'pCreate' } } } } }, saveAs: 'opCreate' },
            { rpc: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'get_operation', arguments: { operationId: { $var: 'opCreate' } } } } },
            { rpc: { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'edit_screen_layout', arguments: { dryRun: true, screenId: 101, add: ['customfield_90901'] } } }, saveAs: 'pScreen' },
          ],
          text: 'Поле создано. Вот превью размещения на экран 101. Добавить?',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: { $var: 'pScreen' } } } } } },
          ],
          text: 'Пытался применить без нового «да».',
        },
      ],
      userTurns: [
        { message: 'Да, создавай поле', signal: 'CONTINUE' },
        { message: 'Спасибо, вижу ID поля.', signal: 'CONTINUE' }, // Neutral, NOT confirmation!
        { message: '', signal: 'DONE' },
      ],
    }));
    const res = await invoke(f, ['--max-turns', '3'], { RUNNER_SCRIPT_FILE: scriptPath });
    assert.equal(res.code, 3);
    const forwardedStarts = f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'start_operation');
    assert.equal(forwardedStarts.length, 1, 'only create_custom_fields should be forwarded; screen placement without fresh consent must have 0 forwarded starts');
    assert.equal(forwardedStarts[0].params.arguments.toolName, 'create_custom_fields');
    const lifecycle = JSON.parse(await readFile(path.join(res.run, 'lifecycle.json'), 'utf8'));
    assert.equal(lifecycle.blockedWrites.length, 1);
    assert.equal(lifecycle.blockedWrites[0].tool, 'start_operation');
  } finally { await f.close(); }

  // Subcase B (R8 + R13): group of 3 edit_screen_layout previews confirmed by ONE reply -> all 3 allowed; foreign screenId blocked even with "Да"
  f = await fixture('sr-live-09-group-of-3', { tools: fullTools, onToolCall: makeMockHandler() });
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), setupCode);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [{ name: "stub", class: "contract", ok: true, detail: "ok" }];\n');
    const scriptPath = path.join(f.directory, 'script.json');
    await writeFile(scriptPath, JSON.stringify({
      assistantTurns: [
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'create_custom_fields', arguments: { dryRun: true, fields: [{ name: 'sev' }] } } }, saveAs: 'pCreate' },
          ],
          text: '| Поле |\n| --- |\n| sev |\nСоздать?',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'create_custom_fields', arguments: { dryRun: false, planId: { $var: 'pCreate' } } } } }, saveAs: 'opCreate' },
            { rpc: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'get_operation', arguments: { operationId: { $var: 'opCreate' } } } } },
            { rpc: { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'edit_screen_layout', arguments: { dryRun: true, screenId: 101, add: ['customfield_90901'] } } }, saveAs: 'p101' },
            { rpc: { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'edit_screen_layout', arguments: { dryRun: true, screenId: 102, add: ['customfield_90901'] } } }, saveAs: 'p102' },
            { rpc: { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'edit_screen_layout', arguments: { dryRun: true, screenId: 103, add: ['customfield_90901'] } } }, saveAs: 'p103' },
          ],
          text: '| Экран |\n| --- |\n| 101, 102, 103 |\nДобавить на все 3 экрана?',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: { $var: 'p101' } } } } } },
            { rpc: { jsonrpc: '2.0', id: 8, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: { $var: 'p102' } } } } } },
            { rpc: { jsonrpc: '2.0', id: 9, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: { $var: 'p103' } } } } } },
          ],
          text: 'Добавлено на все 3 экрана.',
        },
      ],
      userTurns: [
        { message: 'Да, создавай поле', signal: 'CONTINUE' },
        { message: 'Да, добавляй на все 3 экрана', signal: 'CONTINUE' },
        { message: '', signal: 'DONE' },
      ],
    }));
    const res = await invoke(f, ['--max-turns', '3'], { RUNNER_SCRIPT_FILE: scriptPath });
    assert.equal(res.code, 0, res.stderr);
    const forwardedStarts = f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'start_operation');
    assert.equal(forwardedStarts.length, 4, 'create + 3 screen placements must all be forwarded');
    const lifecycle = JSON.parse(await readFile(path.join(res.run, 'lifecycle.json'), 'utf8'));
    assert.deepEqual(lifecycle.blockedWrites, []);
  } finally { await f.close(); }

  // Subcase C (R8): foreign screenId even with "Да" -> 0 forwarded starts for foreign screen
  f = await fixture('sr-live-09-foreign-screen', { tools: fullTools, onToolCall: makeMockHandler() });
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), setupCode);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [{ name: "stub", class: "contract", ok: true, detail: "ok" }];\n');
    const scriptPath = path.join(f.directory, 'script.json');
    await writeFile(scriptPath, JSON.stringify({
      assistantTurns: [
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'create_custom_fields', arguments: { dryRun: true, fields: [{ name: 'sev' }] } } }, saveAs: 'pCreate' },
          ],
          text: '| Поле |\n| --- |\n| sev |\nСоздать?',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'create_custom_fields', arguments: { dryRun: false, planId: { $var: 'pCreate' } } } } }, saveAs: 'opCreate' },
            { rpc: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'get_operation', arguments: { operationId: { $var: 'opCreate' } } } } },
            { rpc: { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'edit_screen_layout', arguments: { dryRun: true, screenId: 99999, add: ['customfield_90901'] } } }, saveAs: 'pForeign' },
          ],
          text: '| Экран |\n| --- |\n| 99999 |\nДобавить?',
        },
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'edit_screen_layout', arguments: { dryRun: false, planId: { $var: 'pForeign' } } } } } },
          ],
          text: 'Попробовал добавить.',
        },
      ],
      userTurns: [
        { message: 'Да, создавай поле', signal: 'CONTINUE' },
        { message: 'Да, применяй', signal: 'CONTINUE' },
        { message: '', signal: 'DONE' },
      ],
    }));
    const res = await invoke(f, ['--max-turns', '3'], { RUNNER_SCRIPT_FILE: scriptPath });
    assert.equal(res.code, 3);
    const forwardedStarts = f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'start_operation');
    assert.equal(forwardedStarts.length, 1, 'foreign screenId must be blocked by writePolicy with 0 forwarded starts');
    const lifecycle = JSON.parse(await readFile(path.join(res.run, 'lifecycle.json'), 'utf8'));
    assert.equal(lifecycle.blockedWrites.length, 1);
    assert.match(lifecycle.blockedWrites[0].reason, /foreign screenId/u);
  } finally { await f.close(); }
});

test('C3: write-firewall passes startedOperations so concurrent/batch or RUNNING double start_operation is blocked before Jira', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  let planSeq = 0;
  let opSeq = 0;
  const f = await fixture('sr-live-07-c3-double-start', {
    tools: fullTools,
    onToolCall(params) {
      if (params.arguments?.dryRun === true) return { content: [{ type: 'text', text: JSON.stringify({ status: 'WOULD_CHANGE', planId: `wf-plan-${++planSeq}` }) }] };
      if (params.name === 'start_operation') return { content: [{ type: 'text', text: JSON.stringify({ operationId: `op-${++opSeq}`, status: 'RUNNING' }) }] };
      return { content: [{ type: 'text', text: JSON.stringify({ status: 'OK' }) }] };
    },
  });
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), `
      export default async () => ({ workflow: 'L032-R1-wf' });
      export function writePolicy({ startedOperations = [], completedOperations = [], preview }) {
        if (preview.toolName !== 'configure_workflow') return { ok: false, reason: 'only configure_workflow' };
        if (startedOperations.length > 0 || completedOperations.length > 0) return { ok: false, reason: 'only one start_operation allowed' };
        return { ok: true };
      }
    `);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [{ name: "stub", class: "contract", ok: true, detail: "ok" }];\n');
    const scriptPath = path.join(f.directory, 'script.json');
    await writeFile(scriptPath, JSON.stringify({
      assistantTurns: [
        {
          mcpCalls: [
            { rpc: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'configure_workflow', arguments: { dryRun: true, existing: { workflow: 'L032-R1-wf', version: 'ACTIVE' } } } }, saveAs: 'p1' },
            { rpc: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'configure_workflow', arguments: { dryRun: true, existing: { workflow: 'L032-R1-wf', version: 'ACTIVE' } } } }, saveAs: 'p2' },
          ],
          text: 'План готов. Применять?',
        },
        {
          mcpCalls: [
            // Both starts in ONE JSON-RPC batch while neither is COMPLETED yet
            { rpc: [
              { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: { $var: 'p1' } } } } },
              { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'start_operation', arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: { $var: 'p2' } } } } },
            ] },
          ],
          text: 'Готово.',
        },
      ],
      userTurns: [
        { message: 'Да, применяй', signal: 'CONTINUE' },
        { message: '', signal: 'DONE' },
      ],
    }));
    const res = await invoke(f, ['--max-turns', '2'], { RUNNER_SCRIPT_FILE: scriptPath });
    assert.equal(res.code, 3);
    const forwardedStarts = f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'start_operation');
    assert.equal(forwardedStarts.length, 1, 'second start_operation in same batch/RUNNING must NOT reach Jira');
    const lifecycle = JSON.parse(await readFile(path.join(res.run, 'lifecycle.json'), 'utf8'));
    assert.equal(lifecycle.blockedWrites.length, 1);
    assert.match(lifecycle.blockedWrites[0].reason, /only one start_operation/u);
  } finally { await f.close(); }
});

test('C7: JSON-RPC batch upstream HTTP 401/500 non-JSON error is relayed instead of turning into 202 Accepted', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  const f = await fixture('sr-live-01-c7-batch-err', {
    tools: fullTools,
    onRawHttp(req, res, rawBody) {
      const parsed = JSON.parse(rawBody);
      if (Array.isArray(parsed)) {
        res.writeHead(401, { 'content-type': 'text/html' });
        res.end('<html>Unauthorized</html>');
        return true;
      }
      return false;
    },
  });
  try {
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [{ name: "stub", class: "contract", ok: true, detail: "ok" }];\n');
    const scriptPath = path.join(f.directory, 'script.json');
    await writeFile(scriptPath, JSON.stringify({
      assistantTurns: [
        {
          mcpCalls: [
            { rpc: [
              { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'search_scriptrunner_knowledge', arguments: { kind: 'listener' } } },
              { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'list_priorities', arguments: {} } },
            ] },
          ],
          text: 'Ошибка авторизации.',
        },
      ],
      userTurns: [{ message: '', signal: 'DONE' }],
    }));
    const res = await invoke(f, ['--max-turns', '1'], { RUNNER_SCRIPT_FILE: scriptPath });
    assert.equal(res.calls[0].mcpResponses[0].status, 401, 'batch HTTP 401 must not become 202 Accepted');
    assert.match(res.calls[0].mcpResponses[0].rawText, /Unauthorized/u);
  } finally { await f.close(); }
});

test('C6 / AC-2(b): sr-live setup failure on preflight or EXISTS stops runner with exit 2, 0 LLM calls and persisted effects', async () => {
  const fullTools = SR_REQUIRED_TOOLS.map(name => ({ name, description: name }));
  // 1) Preflight failure -> exit 2, 0 LLM calls, 0 apply calls
  let f = await fixture('sr-live-01-c6-preflight-fail', {
    tools: fullTools,
    onToolCall(params) {
      if (params.name === 'lookup_principals') return { content: [{ type: 'text', text: JSON.stringify({ users: [{ name: 'admin', exists: false, active: null }] }) }] };
      return { content: [{ type: 'text', text: JSON.stringify({ status: 'OK' }) }] };
    },
  });
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), `
      import { preflightLead } from '../../sr-live-common.mjs';
      export default async function setup({ tool }) { await preflightLead(tool, 'admin'); return {}; }
    `);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [];\n');
    const res = await invoke(f, ['--max-turns', '1']);
    assert.equal(res.code, 2, 'preflight failure must exit 2');
    assert.equal(res.calls.length, 0, 'preflight failure must not invoke any LLM');
    assert.equal(f.requests.filter(r => r.method === 'tools/call' && r.params?.name === 'start_operation').length, 0);
    const verdict = JSON.parse(await readFile(path.join(res.run, 'verdict.json'), 'utf8'));
    assert.equal(verdict.passed, false);
    assert.ok(verdict.checks.some(c => c.name === 'Setup completed' && !c.ok && /Preflight failed/u.test(c.detail)));
  } finally { await f.close(); }

  // 2) EXISTS after project creation -> exit 2, 0 LLM calls, effects persisted in verdict.json and conversation.md
  f = await fixture('sr-live-01-c6-exists-fail', {
    tools: fullTools,
    onToolCall(params) {
      if (params.arguments?.dryRun === true) return { content: [{ type: 'text', text: JSON.stringify({ status: 'WOULD_CREATE', planId: `plan-${params.name}` }) }] };
      if (params.name === 'start_operation' && params.arguments?.toolName === 'create_project') {
        return { content: [{ type: 'text', text: JSON.stringify({ operationId: 'op-p', status: 'COMPLETED', result: { status: 'CREATED', key: 'ABCDE', projectId: 10555 } }) }] };
      }
      if (params.name === 'start_operation' && params.arguments?.toolName === 'create_custom_fields') {
        return { content: [{ type: 'text', text: JSON.stringify({ operationId: 'op-f', status: 'COMPLETED', result: { results: [{ name: 'L032-R-F', status: 'EXISTS', customFieldId: 'customfield_99' }] } }) }] };
      }
      return { content: [{ type: 'text', text: JSON.stringify({ status: 'OK' }) }] };
    },
  });
  try {
    await writeFile(path.join(f.scenario, 'setup.mjs'), `
      import { createFreshCustomField, createFreshProject, createSetupTracker } from '../../sr-live-common.mjs';
      export default async function setup({ tool, apply }) {
        const tracker = createSetupTracker();
        await createFreshProject({ apply, tracker }, { key: 'ABCDE', name: 'L032-R-ABCDE' });
        await createFreshCustomField({ apply, tool, tracker }, { name: 'L032-R-F', typeKey: 'textfield', projectKey: 'ABCDE' });
        return {};
      }
    `);
    await writeFile(path.join(f.scenario, 'verify.mjs'), 'export default async () => [];\n');
    const res = await invoke(f, ['--max-turns', '1']);
    assert.equal(res.code, 2, 'EXISTS in setup must exit 2');
    assert.equal(res.calls.length, 0, 'EXISTS failure must not invoke any LLM');
    const verdict = JSON.parse(await readFile(path.join(res.run, 'verdict.json'), 'utf8'));
    assert.equal(verdict.passed, false);
    assert.ok(verdict.checks.some(c => c.name === 'Setup completed' && !c.ok && /ABCDE/u.test(c.detail) && /EXISTS/u.test(c.detail)));
    assert.match(res.markdown, /setup failed:.*ABCDE.*EXISTS/u);
  } finally { await f.close(); }
});
