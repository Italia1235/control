// Test helper: drives the real offline runner (evals/offline/run.mjs) with a scripted assistant over loopback HTTP.
// No model, no Jira, no outside network; the synthetic user and the judge are forbidden. The script is the list of
// assistant messages, one per request.
import assert from 'node:assert/strict';
import http from 'node:http';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { readFile, rm } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const exec = promisify(execFile);
export const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const ASSISTANT_MODEL = 'offline-scripted-assistant';

let callId = 0;
/** One tool call of an assistant message. */
export const tool = (name, argumentsValue) => ({ id: `${name}-${++callId}`, type: 'function',
  function: { name, arguments: JSON.stringify(argumentsValue) } });
/** An assistant message that only calls tools. */
export const call = (...calls) => ({ role: 'assistant', content: null, tool_calls: calls });
/** An assistant message with visible text. */
export const say = content => ({ role: 'assistant', content });

/** Runs the scenario with the scripted messages; returns exit code, saved artifacts and the number of requests. */
export async function runScripted(scenario, messages) {
  let requests = 0;
  const errors = [];
  const server = http.createServer(async (request, response) => {
    try {
      let text = ''; for await (const chunk of request) text += chunk;
      const body = JSON.parse(text);
      assert.equal(body.model, ASSISTANT_MODEL);
      assert.ok(Array.isArray(body.tools), 'No synthetic-user or judge request allowed');
      const message = messages[requests++];
      assert.ok(message, 'Unexpected assistant request');
      response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ choices: [{ message }],
        usage: { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 } }));
    } catch (error) { errors.push(error.message); response.writeHead(400).end(JSON.stringify({ error: error.message })); }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  let directory;
  try {
    const env = { ...process.env, EVAL_API_KEY: 'offline-test-key', EVAL_ASSISTANT_MODEL: ASSISTANT_MODEL,
      EVAL_USER_MODEL: 'forbidden-user', EVAL_JUDGE_MODEL: 'forbidden-judge',
      EVAL_BASE_URL: `http://127.0.0.1:${server.address().port}`, EVAL_TOOL_BACKEND: 'simulated',
      EVAL_TOKEN_LIMIT_MODE: 'soft', EVAL_MAX_TOKENS_PER_RUN: '300000' };
    let stdout, code = 0;
    try { ({ stdout } = await exec(process.execPath, ['evals/offline/run.mjs', scenario],
      { cwd: ROOT, env, timeout: 30000, maxBuffer: 2 * 1024 * 1024 })); }
    catch (error) { stdout = error.stdout ?? ''; code = error.code; }
    const artifact = stdout.match(/Артефакты:\s+(.+)$/mu);
    assert.ok(artifact, stdout);
    directory = path.resolve(ROOT, artifact[1].trim());
    const verdict = JSON.parse(await readFile(path.join(directory, 'verdict.json'), 'utf8'));
    const trace = JSON.parse(await readFile(path.join(directory, 'tool-trace.json'), 'utf8'));
    const conversation = await readFile(path.join(directory, 'conversation.md'), 'utf8');
    assert.deepEqual(errors, []);
    return { code, verdict, trace, conversation, requests };
  } finally { await new Promise(resolve => server.close(resolve)); if (directory) await rm(directory, { recursive: true, force: true }); }
}
