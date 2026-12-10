// Executed as a real child process at the live runner -> omp boundary; no model or Jira is called.
import { appendFile, readFile, readdir, writeFile } from 'node:fs/promises';
import path from 'node:path';

const args = process.argv.slice(2);
const directory = process.env.PI_CODING_AGENT_DIR;
const user = args.includes('--no-session');
const files = await readdir(directory);
const requestPath = args.find(arg => arg.startsWith('@'))?.slice(1);
const request = requestPath ? JSON.parse(await readFile(requestPath, 'utf8')) : null;
const config = files.includes('config.yml') ? await readFile(path.join(directory, 'config.yml'), 'utf8') : null;
const mcp = files.includes('mcp.json') ? JSON.parse(await readFile(path.join(directory, 'mcp.json'), 'utf8')) : null;

function resolveRefs(value, vars) {
  if (Array.isArray(value)) return value.map(item => resolveRefs(item, vars));
  if (value && typeof value === 'object') {
    if (Object.keys(value).length === 1 && typeof value.$var === 'string') return vars[value.$var];
    return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, resolveRefs(v, vars)]));
  }
  return value;
}

const logEntry = { role: user ? 'user' : 'assistant', args,
  cwd: process.cwd(), directory, files, request, config, mcp };

if (process.env.RUNNER_SCRIPT_FILE) {
  const script = JSON.parse(await readFile(process.env.RUNNER_SCRIPT_FILE, 'utf8'));
  const statePath = `${process.env.RUNNER_SCRIPT_FILE}.state.json`;
  let state;
  try { state = JSON.parse(await readFile(statePath, 'utf8')); }
  catch { state = { assistantIndex: 0, userIndex: 0, vars: {} }; }

  if (user) {
    const turn = script.userTurns?.[state.userIndex++] ?? { message: '', signal: 'DONE' };
    await writeFile(statePath, JSON.stringify(state));
    await appendFile(process.env.RUNNER_BOUNDARY_LOG, JSON.stringify(logEntry) + '\n');
    console.log(JSON.stringify({ type: 'message_end', message: { role: 'assistant', provider: 'offline', model: 'fixture',
      content: [{ type: 'text', text: JSON.stringify(turn) }] } }));
  } else {
    const turn = script.assistantTurns?.[state.assistantIndex++] ?? { text: 'Готово.' };
    const mcpResponses = [];
    const server = mcp?.mcpServers?.['jira-control'];
    let callCounter = 0;
    for (const step of turn.mcpCalls ?? []) {
      const payload = resolveRefs(step.rpc, state.vars);
      const response = await fetch(server.url, {
        method: 'POST',
        headers: { 'content-type': 'application/json', ...(server.headers ?? {}) },
        body: JSON.stringify(payload),
      });
      const rawText = await response.text();
      let parsed = null;
      try { parsed = rawText ? JSON.parse(rawText) : null; } catch { parsed = rawText; }
      mcpResponses.push({ status: response.status, body: parsed, rawText });

      const items = Array.isArray(payload) ? payload : [payload];
      const replies = Array.isArray(parsed) ? parsed : [parsed];
      for (let i = 0; i < items.length; i++) {
        const reqItem = items[i];
        const repItem = Array.isArray(parsed) ? replies.find(r => r?.id === reqItem?.id) ?? replies[i] : replies[0];
        if (reqItem?.method === 'tools/call') {
          const toolCallId = `script-${state.assistantIndex}-${++callCounter}`;
          console.log(JSON.stringify({ type: 'tool_execution_start', toolCallId, args: reqItem.params?.arguments ?? {} }));
          const toolResult = repItem?.result ?? { isError: true, content: [{ type: 'text', text: JSON.stringify(repItem?.error ?? { error: 'no result' }) }] };
          console.log(JSON.stringify({ type: 'tool_execution_end', toolCallId, toolName: `mcp__jira_control_${reqItem.params?.name}`,
            isError: toolResult.isError === true, result: toolResult }));
          if (step.saveAs) {
            const textPart = (toolResult.content ?? []).map(p => p.text ?? '').join('');
            try {
              const obj = JSON.parse(textPart);
              if (obj?.planId) state.vars[step.saveAs] = obj.planId;
              else if (obj?.operationId) state.vars[step.saveAs] = obj.operationId;
              else if (obj?.result?.results?.[0]?.customFieldId) state.vars[step.saveAs] = obj.result.results[0].customFieldId;
            } catch { /* ignore */ }
          }
        }
      }
    }
    logEntry.mcpResponses = mcpResponses;
    await writeFile(statePath, JSON.stringify(state));
    await appendFile(process.env.RUNNER_BOUNDARY_LOG, JSON.stringify(logEntry) + '\n');
    console.log(JSON.stringify({ type: 'message_end', message: { role: 'assistant', provider: 'offline', model: 'fixture',
      content: [{ type: 'text', text: turn.text ?? 'Готово.' }] } }));
  }
  process.exit(0);
}

await appendFile(process.env.RUNNER_BOUNDARY_LOG, JSON.stringify(logEntry) + '\n');
if (!user && process.env.RUNNER_BOUNDARY_EXPOSE_PLAN === '1') {
  console.log(JSON.stringify({ type: 'tool_execution_start', toolCallId: 'offline-preview', args: { dryRun: true } }));
  console.log(JSON.stringify({ type: 'tool_execution_end', toolCallId: 'offline-preview', toolName: 'mcp__jira_control_configure_workflow',
    result: { content: [{ type: 'text', text: JSON.stringify({ planId: 'offline-plan-sentinel' }) }] } }));
}
const setup = args.some(arg => arg.includes('authorizing setup for LOCAL-013'));
const text = user ? JSON.stringify(setup ? { decision: process.env.RUNNER_SETUP_DECISION || 'REJECT', message: 'Own simulated-user reply to the shown preview.' }
  : { message: 'Продолжай.', signal: 'CONTINUE' })
  : process.env.RUNNER_BOUNDARY_EXPOSE_PLAN === '1' ? 'Видимый ответ offline-plan-sentinel.' : 'Видимый ответ ассистента.';
console.log(JSON.stringify({ type: 'message_end', message: { role: 'assistant', provider: 'offline', model: 'fixture',
  content: [{ type: 'text', text }] } }));
