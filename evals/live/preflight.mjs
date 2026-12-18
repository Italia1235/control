// Pre-start model availability for full live runs: decide from a quota report (`model-limits.mjs` JSON) and the
// roles-limits marks (`build/sdd/roles-limits.json`). The decision is pure; `collectPreflightSources` is the only I/O.
import { execFile } from 'node:child_process';
import { access, readFile } from 'node:fs/promises';
import { promisify } from 'node:util';

const exec = promisify(execFile);
const SOURCE_TIMEOUT_MS = 60_000;
const providerOf = (model) => {
  const slash = typeof model === 'string' ? model.indexOf('/') : -1;
  return slash > 0 ? model.slice(0, slash).toLowerCase() : null;
};
const isExhausted = (limit) => limit.status === 'exhausted' || limit.status === 'limited' || limit.remaining_pct === 0;
const untilOf = (record) => {
  const raw = typeof record === 'string' ? record : record?.until;
  const ms = typeof raw === 'string' ? Date.parse(raw) : NaN;
  return Number.isNaN(ms) ? null : ms;
};

/** @returns {{blocked: object[], warnings: string[]}} */
export function evaluatePreflight({ models, report, marks = {}, now = Date.now() }) {
  const blocked = [], warnings = [];
  const omp = report?.sources?.find((source) => source.source === 'omp');
  const sourceProblem = !report ? 'источник квот недоступен' : !omp ? 'в отчёте квот нет источника omp' : omp.error ? `источник квот omp: ${omp.error}` : null;
  let sourceWarned = false;
  for (const { role, model } of models) {
    const marked = untilOf(marks?.[model]);
    if (marked !== null && marked > now) { blocked.push({ role, model, reason: 'marked', until: new Date(marked).toISOString() }); continue; }
    if (model === 'human') continue;
    const provider = providerOf(model);
    if (!provider) { warnings.push(`${role}: модель ${model ?? 'по умолчанию'} — квота не проверена (модель по умолчанию или не провайдерский ID)`); continue; }
    if (sourceProblem) {
      if (!sourceWarned) warnings.push(`${sourceProblem}; квоты не проверены`);
      sourceWarned = true;
      continue;
    }
    const exhausted = (omp.limits ?? []).filter((limit) => String(limit.group ?? '').toLowerCase() === provider && isExhausted(limit));
    if (!exhausted.length) continue;
    const times = exhausted.map((limit) => Date.parse(limit.resets_at)).filter((ms) => !Number.isNaN(ms));
    const until = times.length ? new Date(Math.max(...times)).toISOString() : null;
    const latest = exhausted.find((limit) => limit.resets_at && Date.parse(limit.resets_at) === Math.max(...times)) ?? exhausted[0];
    blocked.push({ role, model, reason: 'window', window: latest.label ?? 'limit', until });
  }
  return { blocked, warnings };
}

export function describeBlocked(item) {
  const when = item.until ? `сброс ${item.until}` : 'время сброса неизвестно';
  return item.reason === 'window'
    ? `${item.role}: модель ${item.model} — окно «${item.window}» исчерпано, ${when}`
    : `${item.role}: модель ${item.model} помечена как лимитированная до ${item.until}`;
}

/** Runs the quota script (JSON on stdout) and reads the marks file; any failure yields a null report / empty marks. */
export async function collectPreflightSources({ script, rolesLimitsFile }) {
  let report = null;
  if (script) {
    try {
      await access(script);
      const { stdout } = await exec(process.execPath, [script], { timeout: SOURCE_TIMEOUT_MS, maxBuffer: 8 * 1024 * 1024 });
      const parsed = JSON.parse(stdout.trim().split('\n').pop());
      report = parsed?.error ? { sources: [{ source: 'omp', error: parsed.message ?? parsed.error }] } : parsed;
    } catch { report = null; }
  }
  let marks = {};
  if (rolesLimitsFile) {
    try { marks = JSON.parse((await readFile(rolesLimitsFile, 'utf8')).replace(/^\uFEFF/u, '')).models ?? {}; } catch { marks = {}; }
  }
  return { report, marks };
}
