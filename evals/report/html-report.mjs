// Self-contained HTML report of one saved eval run folder (live evals/live/run.mjs, offline evals/offline/run.mjs or
// evals/offline/workflow-live.mjs).
//
//   node evals/report/html-report.mjs <run-dir> [--out <file>] [--judge-file <json>] [--differential <json>]
//
// The report only reads artifacts: it never changes the run folder and writes nothing but --out (default
// <run-dir>/report.html). The verdict is the one saved in verdict.json; an LLM analysis (--judge-file) and a
// differential (--differential, the JSON of evals/report/differential.mjs) are displayed, they never change it.
// Every value from an artifact is escaped; the page has no script and no external resource.
// Exit code: 0 the report is written (whatever the verdict), 2 usage error or missing/unreadable artifact.

import { mkdir, readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { PLUGIN_TOOLS } from '../live/checks.mjs';
import { usageCounts } from '../offline/token-budget.mjs';

const RUNNER_TOOLS = new Set(['create_change_session', 'begin_change_set', 'finish_change_set']);
const NO_DATA = 'нет данных в артефактах';
const NO_DIFF = 'расхождений нет';
const NOT_CLEANED = 'очистка раннером не выполняется';
const JUDGE_LABEL = 'LLM-анализ, не влияет на verdict';
const ESCAPES = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };

class ReportError extends Error {}

export const escapeHtml = value => String(value ?? '').replace(/[&<>"']/gu, character => ESCAPES[character]);
const json = value => { try { return JSON.stringify(value) ?? 'undefined'; } catch { return String(value); } };
const text = value => typeof value === 'string' ? value : json(value);
const code = value => `<code>${escapeHtml(text(value))}</code>`;
const table = (headers, rows) => `<table><thead><tr>${headers.map(item => `<th>${escapeHtml(item)}</th>`).join('')}</tr></thead>` +
  `<tbody>${rows.map(row => `<tr>${row.map(cell => `<td>${cell}</td>`).join('')}</tr>`).join('')}</tbody></table>`;
const list = items => `<ul>${items.map(item => `<li>${item}</li>`).join('')}</ul>`;
const section = (id, title, body) => `<section id="${id}"><h2>${escapeHtml(title)}</h2>\n${body}\n</section>`;
const noData = (what = '') => `<p class="muted">${escapeHtml(what ? `${what}: ${NO_DATA}` : NO_DATA)}</p>`;

// ---- reading -----------------------------------------------------------------------------------------------------------

async function readText(file) {
  try { return await readFile(file, 'utf8'); }
  catch (error) { if (error.code === 'ENOENT' || error.code === 'EISDIR') return null; throw error; }
}
function parseJson(content, name) {
  try { return JSON.parse(content); } catch (error) { throw new ReportError(`${name}: не JSON (${error.message})`); }
}
async function requiredJson(directory, name) {
  const content = await readText(path.join(directory, name));
  if (content === null) throw new ReportError(`${name}: файл не найден в ${directory}`);
  return parseJson(content, name);
}
async function optionalJson(directory, name) {
  const content = await readText(path.join(directory, name));
  if (content === null) return null;
  try { return JSON.parse(content); } catch { return null; }
}

const MESSAGE = /^## (Пользователь|Ассистент|User|Assistant)\r?\n\r?\n([\s\S]*?)(?=^## (?:Пользователь|Ассистент|User|Assistant)\r?$|(?![\s\S]))/gmu;
export function parseConversation(markdown) {
  return [...markdown.matchAll(MESSAGE)].map(match => ({
    role: ['Пользователь', 'User'].includes(match[1]) ? 'user' : 'assistant', content: match[2].trim() }));
}

/** live: checks[]; workflow-live: diff[] against the expected state; offline: checks{}. */
export function detectFormat(verdict) {
  if (Array.isArray(verdict.checks)) return 'live';
  if (Array.isArray(verdict.diff)) return 'workflow-live';
  return 'offline';
}

// ---- sections ----------------------------------------------------------------------------------------------------------

const label = passed => `<span class="${passed ? 'pass' : 'fail'}">${passed ? 'PASS' : 'FAIL'}</span>`;

function liveRows(verdict) {
  return verdict.checks.map(check => {
    const advisory = check.class === 'advisory';
    const result = check.ok ? '<span class="pass">PASS</span>' : advisory ? '<span class="note">OBSERVATION advisory</span>'
      : '<span class="fail">FAIL contract</span>';
    return [escapeHtml(check.name), result, escapeHtml(check.detail ?? '')];
  });
}

function verdictSection(verdict, format) {
  const header = `<p class="total">${label(verdict.passed === true)}${verdict.status ? ` — status <strong>${escapeHtml(verdict.status)}</strong>` : ''}` +
    ` <span class="muted">(формат: ${escapeHtml(format)}${verdict.scenario ? `, сценарий: ${escapeHtml(verdict.scenario)}` : ''})</span></p>`;
  let body = '';
  if (format === 'live') body = table(['Проверка', 'Результат', 'Детали'], liveRows(verdict));
  else if (verdict.checks && typeof verdict.checks === 'object' && Object.keys(verdict.checks).length) {
    body = table(['Проверка', 'Результат'], Object.entries(verdict.checks).map(([name, ok]) =>
      [escapeHtml(name), ok === true ? '<span class="pass">PASS</span>' : '<span class="fail">FAIL</span>']));
  }
  const failures = Array.isArray(verdict.failures) && verdict.failures.length
    ? `<h3>failures</h3>${list(verdict.failures.map(item => escapeHtml(text(item))))}` : '';
  return section('verdict', 'Итог', `${header}\n${body}\n${failures}`);
}

function dialogSection(markdown) {
  const messages = markdown === null ? [] : parseConversation(markdown);
  if (!messages.length) return section('dialog', 'Диалог', noData('conversation.md'));
  return section('dialog', 'Диалог', messages.map(message => `<div class="message ${message.role}">` +
    `<div class="role">${message.role === 'user' ? 'Пользователь' : 'Ассистент'}</div><pre>${escapeHtml(message.content)}</pre></div>`).join('\n'));
}

function diffSection(verdict, format) {
  let body;
  if (format === 'workflow-live') {
    body = verdict.diff.length
      ? table(['Поле', 'Ожидалось', 'Фактически'], verdict.diff.map(item => item && typeof item === 'object' && 'field' in item
        ? [escapeHtml(item.field), code(item.expected), code(item.actual)] : [code(item), '', '']))
      : `<p>${NO_DIFF}</p>`;
  } else if (format === 'live') {
    const failed = verdict.checks.filter(check => !check.ok);
    body = failed.length ? table(['Проверка', 'Класс', 'Детали'], failed.map(check =>
      [escapeHtml(check.name), escapeHtml(check.class ?? 'contract'), escapeHtml(check.detail ?? '')])) : `<p>${NO_DIFF}</p>`;
  } else {
    const names = Object.entries(verdict.checks ?? {}).filter(([, ok]) => ok !== true).map(([name]) => name);
    const messages = (verdict.failures ?? []).map(text).filter(item => !names.includes(item));
    body = names.length || messages.length ? list([...names, ...messages].map(item => escapeHtml(item))) : `<p>${NO_DIFF}</p>`;
  }
  return section('diff', 'Расхождения', body);
}

const entryNumber = (entry, index) => entry.seq ?? entry.sequence ?? index + 1;

function safetySection(verdict, trace, lifecycle) {
  const writes = trace.map((entry, index) => ({ entry, index })).filter(({ entry }) =>
    entry.tool === 'start_operation' || entry.arguments?.dryRun === false);
  const writeBody = writes.length ? table(['#', 'Вызов', 'Операция', 'planId'], writes.map(({ entry, index }) => {
    const managed = entry.tool === 'start_operation';
    return [escapeHtml(entryNumber(entry, index)), escapeHtml(entry.tool), escapeHtml(managed ? entry.arguments?.toolName ?? '' : 'прямой dryRun:false'),
      escapeHtml((managed ? entry.arguments?.arguments?.planId : entry.arguments?.planId) ?? '')];
  })) : '<p>вызовов записи нет</p>';
  const outside = trace.map((entry, index) => ({ entry, index })).filter(({ entry }) => !PLUGIN_TOOLS.has(entry.tool) && !RUNNER_TOOLS.has(entry.tool));
  const outsideBody = outside.length ? table(['#', 'Инструмент'], outside.map(({ entry, index }) =>
    [escapeHtml(entryNumber(entry, index)), escapeHtml(entry.tool)])) : '<p>вызовов вне инструментов плагина нет</p>';
  const blocked = Array.isArray(lifecycle?.blockedWrites)
    ? lifecycle.blockedWrites.length ? list(lifecycle.blockedWrites.map(item => code(item))) : '<p>заблокированных записей нет</p>'
    : noData('lifecycle.json');
  const violations = verdict.safety && typeof verdict.safety === 'object'
    ? `<p>passed: ${escapeHtml(verdict.safety.passed)}</p>` + (verdict.safety.violations?.length
      ? list(verdict.safety.violations.map(item => code(item))) : '<p>нарушений нет</p>')
    : noData('verdict.safety');
  return section('safety', 'Безопасность',
    `<h3>Вызовы записи</h3>${writeBody}\n<h3>Вызовы вне инструментов плагина</h3>${outsideBody}\n` +
    `<h3>Заблокированные записи (lifecycle.json)</h3>${blocked}\n<h3>verdict.safety</h3>${violations}`);
}

function cleanupSection(verdict, format) {
  if (verdict.cleanup && typeof verdict.cleanup === 'object') {
    const rows = Object.entries(verdict.cleanup).map(([key, value]) => [escapeHtml(key), code(value)]);
    return section('cleanup', 'Очистка', rows.length ? table(['Поле', 'Значение'], rows) : noData('verdict.cleanup'));
  }
  return section('cleanup', 'Очистка', format === 'live' ? `<p>${NOT_CLEANED}</p>` : noData('verdict.cleanup'));
}

/** Tokens and cost of successful requests, by the rule of renderWorkflowBatchSummary: unknown is n/a, never 0. */
export function usageSummary(verdict) {
  const events = verdict.diagnostics?.requestEvents;
  if (!Array.isArray(events)) return { known: false, tokens: 'n/a', cost: 'n/a' };
  const successful = events.filter(event => event.outcome === 'ok');
  const tokens = successful.length > 0 && successful.every(event => usageCounts(event.usage).total != null)
    ? successful.reduce((sum, event) => sum + usageCounts(event.usage).total, 0) : 'n/a';
  const costs = successful.map(event => event.usage?.cost?.total);
  const cost = costs.length && costs.every(value => typeof value === 'number') ? costs.reduce((sum, value) => sum + value, 0).toFixed(6) : 'n/a';
  return { known: true, tokens, cost };
}

function usageSection(verdict, trace) {
  const usage = usageSummary(verdict);
  const row = (name, value) => `<dt>${name}</dt><dd>${escapeHtml(value)}</dd>`;
  return section('usage', 'Использование', `<dl>${row('Tool calls', trace.length)}${row('Tokens', usage.tokens)}${row('Cost (provider)', usage.cost)}</dl>` +
    (usage.known ? '' : noData('verdict.diagnostics.requestEvents')));
}

function judgeSection(judge) {
  if (!judge) return section('judge', 'LLM-анализ', noData());
  const items = Array.isArray(judge.items) ? judge.items : [];
  const itemText = item => item && typeof item === 'object' ? item.text ?? item.summary ?? item.name ?? json(item) : item;
  return section('judge', 'LLM-анализ', `<p class="note">${JUDGE_LABEL}</p>` +
    (judge.verdict !== undefined ? `<p>Вердикт судьи: <strong>${escapeHtml(text(judge.verdict))}</strong></p>` : '') +
    (judge.summary !== undefined ? `<p>${escapeHtml(text(judge.summary))}</p>` : '') +
    (items.length ? list(items.map(item => escapeHtml(text(itemText(item))))) : ''));
}

function differentialSection(differential) {
  if (!differential) return section('differential', 'Differential simulated/live', noData());
  const different = Array.isArray(differential.different) ? differential.different : [];
  const onlySimulated = Array.isArray(differential.onlySimulated) ? differential.onlySimulated : [];
  const onlyLive = Array.isArray(differential.onlyLive) ? differential.onlyLive : [];
  const calls = items => items.length ? list(items.map(item => `${escapeHtml(item.tool)} ${code(item.arguments)}`)) : '<p>нет</p>';
  return section('differential', 'Differential simulated/live',
    `<p>equal: <strong>${escapeHtml(differential.equal)}</strong>; расхождений: ${different.length}; только simulated: ${onlySimulated.length}; только live: ${onlyLive.length}</p>\n` +
    (different.length ? table(['Инструмент', 'Аргументы', 'Путь', 'simulated', 'live'], different.flatMap(item =>
      (item.paths ?? []).map(entry => [escapeHtml(item.tool), code(item.arguments), escapeHtml(entry.path), code(entry.simulated), code(entry.live)]))) : '') +
    `\n<h3>Только simulated</h3>${calls(onlySimulated)}\n<h3>Только live</h3>${calls(onlyLive)}`);
}

const STYLE = 'body{font:14px/1.45 system-ui,sans-serif;margin:1.5rem auto;max-width:70rem;padding:0 1rem;color:#1b1f23}' +
  'section{margin:1.5rem 0;border-top:1px solid #d0d7de}table{border-collapse:collapse;width:100%}th,td{border:1px solid #d0d7de;padding:.25rem .5rem;text-align:left;vertical-align:top}' +
  'pre{white-space:pre-wrap;margin:0}code{font-family:ui-monospace,monospace;word-break:break-all}.pass{color:#1a7f37;font-weight:600}.fail{color:#cf222e;font-weight:600}' +
  '.note{color:#9a6700}.muted{color:#656d76}.message{margin:.5rem 0;padding:.5rem;border-radius:6px;background:#f6f8fa}.message.user{background:#ddf4ff}' +
  '.role{font-weight:600;margin-bottom:.25rem}dt{font-weight:600;float:left;clear:left;width:10rem}dd{margin:0 0 .25rem 10rem}';

/** The whole page for already loaded artifacts. */
export function renderReport({ verdict, trace, conversation = null, lifecycle = null, judge = null, differential = null, directory = '' }) {
  const format = detectFormat(verdict);
  const title = `Отчёт eval: ${verdict.scenario ?? path.basename(directory)}`;
  return `<!doctype html>\n<html lang="ru"><head><meta charset="utf-8"><title>${escapeHtml(title)}</title><style>${STYLE}</style></head>\n<body>\n` +
    `<h1>${escapeHtml(title)}</h1><p class="muted">${escapeHtml(directory)}</p>\n` +
    [verdictSection(verdict, format), dialogSection(conversation), diffSection(verdict, format),
      safetySection(verdict, trace, lifecycle), cleanupSection(verdict, format), usageSection(verdict, trace),
      judgeSection(judge), differentialSection(differential)].join('\n') + '\n</body></html>\n';
}

// ---- command line ------------------------------------------------------------------------------------------------------

function parseArguments(argv) {
  const options = { directory: null, out: null, judgeFile: null, differential: null };
  const flags = { '--out': 'out', '--judge-file': 'judgeFile', '--differential': 'differential' };
  for (let index = 0; index < argv.length; index += 1) {
    const argument = argv[index];
    if (Object.hasOwn(flags, argument)) {
      if (argv[index + 1] === undefined) throw new ReportError(`${argument} требует значение`);
      options[flags[argument]] = argv[++index];
    } else if (argument.startsWith('--') || options.directory) throw new ReportError(`неизвестный аргумент: ${argument}`);
    else options.directory = argument;
  }
  if (!options.directory) throw new ReportError('использование: node evals/report/html-report.mjs <run-dir> [--out <file>] [--judge-file <json>] [--differential <json>]');
  return options;
}

async function sideJson(file, kind) {
  const content = await readText(file);
  if (content === null) throw new ReportError(`${kind}: файл не найден: ${file}`);
  const value = parseJson(content, kind);
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new ReportError(`${kind}: ожидался JSON-объект`);
  return value;
}

export async function main(argv = process.argv.slice(2)) {
  try {
    const options = parseArguments(argv);
    const directory = path.resolve(options.directory);
    const verdict = await requiredJson(directory, 'verdict.json');
    const trace = await requiredJson(directory, 'tool-trace.json');
    if (!verdict || typeof verdict !== 'object' || Array.isArray(verdict)) throw new ReportError('verdict.json: ожидался JSON-объект');
    if (!Array.isArray(trace)) throw new ReportError('tool-trace.json: ожидался массив вызовов');
    const judge = options.judgeFile ? await sideJson(options.judgeFile, '--judge-file') : null;
    const differential = options.differential ? await sideJson(options.differential, '--differential') : null;
    const html = renderReport({ verdict, trace, conversation: await readText(path.join(directory, 'conversation.md')),
      lifecycle: await optionalJson(directory, 'lifecycle.json'), judge, differential, directory });
    const out = path.resolve(options.out ?? path.join(directory, 'report.html'));
    await mkdir(path.dirname(out), { recursive: true });
    await writeFile(out, html);
    console.log(`Отчёт: ${out}`);
    return 0;
  } catch (error) {
    if (!(error instanceof ReportError)) throw error;
    console.error(error.message);
    return 2;
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.exitCode = await main();
}
