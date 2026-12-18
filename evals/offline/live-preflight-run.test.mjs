// GH-61: pre-start model check, setup-before-assistant order and the repeat guard of run.mjs, at the real process boundary
// (isolated copy of the runner, fake Jira MCP, fake omp, fake quota script). No model, Jira stand or real quota source is used.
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
const SCENARIO = 'preflight-offline';

async function fixture({ setup = 'export default async () => ({ known: {} });\n', verify = null } = {}) {
  const directory = await mkdtemp(path.join(tmpdir(), 'control-preflight-'));
  const live = path.join(directory, 'evals/live');
  const scenario = path.join(live, 'scenarios', SCENARIO);
  const source = path.join(directory, 'source-agent');
  await Promise.all([mkdir(scenario, { recursive: true }), mkdir(source), mkdir(path.join(directory, 'src/main/resources/llm'), { recursive: true }),
    mkdir(path.join(directory, 'control-scriptrunner/src/main/resources/llm/scriptrunner'), { recursive: true })]);
  for (const file of await readdir(path.join(ROOT, 'evals/live'))) {
    if (file.endsWith('.mjs') && !file.endsWith('.test.mjs')) await copyFile(path.join(ROOT, 'evals/live', file), path.join(live, file));
  }
  for (const file of await readdir(path.join(ROOT, 'src/main/resources/llm'))) {
    if (file.endsWith('-tools.json')) await copyFile(path.join(ROOT, 'src/main/resources/llm', file), path.join(directory, 'src/main/resources/llm', file));
  }
  await copyFile(path.join(ROOT, 'control-scriptrunner/src/main/resources/llm/scriptrunner/tools.json'),
    path.join(directory, 'control-scriptrunner/src/main/resources/llm/scriptrunner/tools.json'));
  await writeFile(path.join(scenario, 'scenario.md'), '# Fixture\n\n## Первая реплика\n\nНачни.\n');
  await writeFile(path.join(scenario, 'setup.mjs'), setup);
  if (verify) await writeFile(path.join(scenario, 'verify.mjs'), verify);
  await writeFile(path.join(source, 'config.yml'), 'modelRoles:\n  default: offline/default\nshellPath: offline-shell\n');
  const requests = [];
  const server = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const request = JSON.parse(Buffer.concat(chunks));
    requests.push(request.method);
    if (request.method?.startsWith('notifications/')) { res.writeHead(202); res.end(); return; }
    const result = request.method === 'initialize' ? { instructions: 'I', serverInfo: { version: 'offline' } } : { tools: [{ name: 'T' }] };
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  return { directory, live, source, scenario, requests, log: path.join(directory, 'boundary.jsonl'), url: `http://127.0.0.1:${server.address().port}/jira`,
    runs: path.join(scenario, 'runs'),
    async close() { await new Promise(resolve => server.close(resolve)); await rm(directory, { recursive: true, force: true }); } };
}

async function invoke(f, flags = [], env = {}) {
  const child = spawn(process.execPath, [path.join(f.live, 'run.mjs'), SCENARIO, ...flags], {
    cwd: f.directory, stdio: ['ignore', 'pipe', 'pipe'],
    env: { ...process.env, JIRA_BASE_URL: f.url, JIRA_TOKEN: 'offline-fixture-token', PI_CODING_AGENT_DIR: f.source, OMP_EXECUTABLE: 'offline-only-omp',
      RUNNER_BOUNDARY_LOG: f.log, NODE_OPTIONS: `--import=${PRELOAD}`, DIALOG_ASSISTANT_MODEL: '', DIALOG_USER_MODEL: '', DIALOG_THINKING: '',
      LOCAL005_EVIDENCE_FILE: '', LIVE_ROLES_LIMITS_FILE: path.join(f.directory, 'none.json'), ...env } });
  let stdout = '', stderr = '';
  child.stdout.on('data', c => { stdout += c; });
  child.stderr.on('data', c => { stderr += c; });
  const timer = setTimeout(() => child.kill(), 30_000);
  const code = await new Promise((resolve, reject) => { child.on('error', reject); child.on('close', resolve); });
  clearTimeout(timer);
  let calls = [];
  try { calls = (await readFile(f.log, 'utf8')).trim().split('\n').filter(Boolean).map(JSON.parse); } catch (e) { if (e.code !== 'ENOENT') throw e; }
  const stamps = (await readdir(f.runs).catch(() => [])).sort();
  const records = await Promise.all(stamps.map(async s => JSON.parse(await readFile(path.join(f.runs, s, 'run.json'), 'utf8').catch(() => 'null'))));
  return { code, stdout, stderr, calls, stamps, records };
}

const quotaScript = async (f, body) => {
  const file = path.join(f.directory, 'quota.mjs');
  await writeFile(file, body);
  return { LIVE_MODEL_LIMITS_SCRIPT: file };
};
const exhausted = `console.log(JSON.stringify({ sources: [{ source: 'omp', limits: [{ group: 'anthropic', label: 'Weekly', remaining_pct: 0, status: 'exhausted', resets_at: '2026-12-31T00:00:00.000Z' }] }] }));`;

test('exhausted provider window: exit 4 with model, window and reset; no MCP call, no run folder, no model call', async () => {
  const f = await fixture();
  try {
    const env = await quotaScript(f, exhausted);
    const result = await invoke(f, ['--assistant-model', 'anthropic/claude-x', '--max-turns', '1'], env);
    assert.equal(result.code, 4, result.stderr);
    assert.match(result.stderr, /anthropic\/claude-x/u);
    assert.match(result.stderr, /Weekly/u);
    assert.match(result.stderr, /2026-12-31T00:00:00\.000Z/u);
    assert.deepEqual(f.requests, []);
    assert.deepEqual(result.stamps, []);
    assert.deepEqual(result.calls, []);
  } finally { await f.close(); }
});

test('exhausted user model blocks a full run too; another provider and --setup-only without a user model are not blocked', async () => {
  const f = await fixture();
  try {
    const env = await quotaScript(f, exhausted);
    assert.equal((await invoke(f, ['--assistant-model', 'openai-codex/x', '--user-model', 'anthropic/y', '--max-turns', '1'], env)).code, 4);
    assert.equal((await invoke(f, ['--assistant-model', 'openai-codex/x', '--user-model', 'openai-codex/y', '--max-turns', '1'], env)).code, 0);
    assert.equal((await invoke(f, ['--setup-only', '--assistant-model', 'anthropic/y'], env)).code, 0);
  } finally { await f.close(); }
});

test('model marked limited until a future time blocks before setup', async () => {
  const f = await fixture();
  try {
    const marks = path.join(f.directory, 'roles-limits.json');
    await writeFile(marks, JSON.stringify({ models: { 'anthropic/claude-x': { until: '2999-01-01T00:00:00.000Z' } } }));
    const result = await invoke(f, ['--assistant-model', 'anthropic/claude-x'], { LIVE_ROLES_LIMITS_FILE: marks, LIVE_MODEL_LIMITS_SCRIPT: path.join(f.directory, 'absent.mjs') });
    assert.equal(result.code, 4);
    assert.match(result.stderr, /2999-01-01/u);
    assert.deepEqual(f.requests, []);
  } finally { await f.close(); }
});

test('unavailable quota source only warns and the run proceeds', async () => {
  const f = await fixture();
  try {
    const env = await quotaScript(f, 'process.exit(1);');
    const result = await invoke(f, ['--assistant-model', 'anthropic/claude-x', '--max-turns', '1'], env);
    assert.equal(result.code, 0, result.stderr);
    assert.match(result.stderr, /WARNING.*квот/u);
  } finally { await f.close(); }
});

test('setup failure ends the run before any assistant or user model call', async () => {
  const f = await fixture({ setup: 'export default async () => { throw new Error("Unknown tool: list_screens"); };\n' });
  try {
    const result = await invoke(f, ['--max-turns', '2']);
    assert.equal(result.code, 2);
    assert.match(result.stderr, /Unknown tool: list_screens/u);
    assert.deepEqual(result.calls, []);
    const verdict = JSON.parse(await readFile(path.join(f.runs, result.stamps[0], 'verdict.json'), 'utf8'));
    assert.deepEqual(verdict.checks.map(c => [c.name, c.ok]), [['Setup completed', false]]);
    assert.equal(result.records[0].outcome, 'setup-error');
  } finally { await f.close(); }
});

test('a missing required tool fails before setup runs', async () => {
  const f = await fixture({ setup: 'export const requiredTools = ["list_screens"];\nexport default async () => { throw new Error("setup must not run"); };\n' });
  try {
    const result = await invoke(f, ['--max-turns', '1']);
    assert.equal(result.code, 2);
    assert.match(result.stderr, /list_screens/u);
    assert.doesNotMatch(result.stderr, /setup must not run/u);
  } finally { await f.close(); }
});

test('same inputs after a PASS verdict are refused with exit 5; --rerun allows it and records the reason', async () => {
  const f = await fixture();
  try {
    const first = await invoke(f, ['--max-turns', '1']);
    assert.equal(first.code, 0, first.stderr);
    assert.equal(first.records[0].outcome, 'verdict-pass');
    const callsBefore = first.calls.length;
    const refused = await invoke(f, ['--max-turns', '1']);
    assert.equal(refused.code, 5);
    assert.match(refused.stderr, new RegExp(`нет изменений после прогона ${first.stamps[0]}`, 'u'));
    assert.equal(refused.calls.length, callsBefore);
    assert.equal(refused.stamps.length, 1);
    const rerun = await invoke(f, ['--max-turns', '1', '--rerun', 'проверка после правки стенда']);
    assert.equal(rerun.code, 0, rerun.stderr);
    assert.equal(rerun.records.at(-1).rerunReason, 'проверка после правки стенда');
    const changed = await invoke(f, ['--max-turns', '2']);
    assert.equal(changed.code, 0, 'a different --max-turns is a different fingerprint');
  } finally { await f.close(); }
});

test('a FAIL verdict blocks the repeat and points at --regrade; a scenario edit unblocks it', async () => {
  const failing = 'export default async () => [{ name: "C", class: "contract", ok: false, detail: "x" }];\n';
  const f = await fixture({ verify: failing });
  try {
    assert.equal((await invoke(f, ['--max-turns', '1'])).code, 3);
    const refused = await invoke(f, ['--max-turns', '1']);
    assert.equal(refused.code, 5);
    assert.match(refused.stderr, /--regrade/u);
    await writeFile(path.join(f.scenario, 'verify.mjs'), failing.replace('"x"', '"y"'));
    assert.equal((await invoke(f, ['--max-turns', '1'])).code, 3);
  } finally { await f.close(); }
});

test('environment and setup errors never block a repeat; --check and --regrade stay outside the guard', async () => {
  const f = await fixture({ setup: 'export default async () => { throw new Error("HTTP 429 usage_limit_reached"); };\n' });
  try {
    for (let i = 0; i < 2; i++) assert.equal((await invoke(f, ['--max-turns', '1'])).code, 2);
    const records = (await invoke(f, ['--check'])).records;
    assert.deepEqual(records.map(r => r.outcome), ['environment-error', 'environment-error']);
    assert.equal((await invoke(f, ['--check'])).code, 0);
  } finally { await f.close(); }
});

test('LIVE_RUNS_DIR redirects run folders and the repeat history away from the scenario folder', async () => {
  const f = await fixture();
  const runsRoot = await mkdtemp(path.join(tmpdir(), 'control-runs-'));
  try {
    assert.equal((await invoke(f, ['--max-turns', '1'], { LIVE_RUNS_DIR: runsRoot })).code, 0);
    assert.deepEqual(await readdir(f.scenario).then(names => names.includes('runs')), false);
    assert.equal((await readdir(path.join(runsRoot, SCENARIO, 'runs'))).length, 1);
    assert.equal((await invoke(f, ['--max-turns', '1'], { LIVE_RUNS_DIR: runsRoot })).code, 5);
  } finally { await rm(runsRoot, { recursive: true, force: true }); await f.close(); }
});
