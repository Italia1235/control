// Repeat guard for full live runs: a run with the same inputs as the last verdict adds nothing and only spends tokens.
import { createHash } from 'node:crypto';
import { mkdir, readdir, readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';

const sha256 = (data) => createHash('sha256').update(data).digest('hex');

async function filesUnder(root, relative = '', skip = () => false) {
  const out = [];
  for (const entry of await readdir(path.join(root, relative), { withFileTypes: true })) {
    const rel = relative ? `${relative}/${entry.name}` : entry.name;
    if (skip(rel, entry)) continue;
    if (entry.isDirectory()) out.push(...await filesUnder(root, rel, skip));
    else if (entry.isFile()) out.push(rel);
  }
  return out.sort();
}

/** SHA-256 over the scenario folder (without runs/), the runner sources (evals/live/*.mjs, no tests), plugin identity and models. */
export async function computeFingerprint({ scenarioDirectory, liveDirectory, pluginVersion, tools, instructions, models, maxTurns, thinking }) {
  const hash = createHash('sha256');
  const add = (label, value) => hash.update(`${label}\0${value}\0`);
  for (const rel of await filesUnder(scenarioDirectory, '', (r) => r === 'runs')) {
    add(`scenario:${rel}`, sha256(await readFile(path.join(scenarioDirectory, rel))));
  }
  for (const entry of (await readdir(liveDirectory, { withFileTypes: true })).sort((a, b) => a.name.localeCompare(b.name))) {
    if (entry.isFile() && entry.name.endsWith('.mjs') && !entry.name.endsWith('.test.mjs')) {
      add(`live:${entry.name}`, sha256(await readFile(path.join(liveDirectory, entry.name))));
    }
  }
  add('plugin', pluginVersion ?? '');
  add('tools', sha256(JSON.stringify(tools ?? [])));
  add('instructions', sha256(instructions ?? ''));
  add('models', JSON.stringify([models?.assistant ?? 'default', models?.user ?? 'default']));
  add('maxTurns', maxTurns);
  add('thinking', thinking ?? '');
  return hash.digest('hex');
}

export async function writeRunRecord(directory, record) {
  await mkdir(directory, { recursive: true });
  await writeFile(path.join(directory, 'run.json'), `${JSON.stringify(record, null, 2)}\n`);
}

/** Latest run (by folder stamp) that has a readable run.json, or null. */
export async function lastRun(runsRoot) {
  let names;
  try { names = (await readdir(runsRoot, { withFileTypes: true })).filter((e) => e.isDirectory()).map((e) => e.name).sort().reverse(); }
  catch { return null; }
  for (const name of names) {
    try {
      const record = JSON.parse(await readFile(path.join(runsRoot, name, 'run.json'), 'utf8'));
      if (record && typeof record.fingerprint === 'string') return { ...record, stamp: record.stamp ?? name, directory: path.join(runsRoot, name) };
    } catch { /* no readable record: not a candidate */ }
  }
  return null;
}

export function decideRepeat(last, fingerprint, { rerun = null } = {}) {
  if (rerun || !last || last.fingerprint !== fingerprint) return { blocked: false };
  if (last.outcome !== 'verdict-pass' && last.outcome !== 'verdict-fail') return { blocked: false };
  const hint = last.outcome === 'verdict-fail'
    ? `. Если проверка FAIL ложная, пересчитайте её по сохранённой трассе: --regrade ${last.directory ?? '<путь к прогону>'}`
    : '';
  return { blocked: true, message: `нет изменений после прогона ${last.stamp} (${last.outcome === 'verdict-pass' ? 'PASS' : 'FAIL'}); повтор: --rerun "<причина>"${hint}` };
}

const ENVIRONMENT = /\b429\b|usage_limit_reached|exceeds retry\.maxDelayMs|at capacity|rate.?limit|quota|ECONNREFUSED|ECONNRESET|ETIMEDOUT|fetch failed|not logged in|no login|не авторизован|нет логина/iu;

/** `outcome` for run.json: provider/infrastructure errors are not verdicts and never block a repeat. */
export function classifyOutcome({ setupError = null, error = null, passed = false }) {
  if (setupError) return ENVIRONMENT.test(setupError) ? 'environment-error' : 'setup-error';
  if (error && ENVIRONMENT.test(error)) return 'environment-error';
  return passed ? 'verdict-pass' : 'verdict-fail';
}
