// Differential of two saved tool traces (simulated vs live), the files tool-trace.json of any of the three runners.
//
//   node evals/report/differential.mjs <simulated> <live> [--out <json>]
//
// <simulated> and <live> are tool-trace.json files or run folders. Entries are reduced to {tool, arguments, result,
// isError}; runner calls (create_change_session, begin_change_set, finish_change_set) are dropped.
// Pairing (one deterministic pass): the key of a call is its tool and its arguments with every id masked as <id> and
// every time as <time>. Per tool, the key lists of the two traces are aligned by the longest common subsequence (order
// kept; among equal ones the earliest simulated elements, then the earliest live ones); equal keys in it pair in order.
// Unpaired calls go to onlySimulated / onlyLive. The order of calls of different tools is not compared.
// Paired calls are compared whole (arguments, result, isError). Ids are numbered <id:N> by first appearance while walking
// the paired calls in simulated order (the live call through its counterpart), then the unpaired ones, so an id link
// that differs between the traces shows as a difference. Times become <time>. Calls that differ only by id have the same
// key and pair by order; their differences are reported. Only saved traces are compared; nothing is executed.
// Prints {equal, different, onlySimulated, onlyLive}. Exit code: 0 equal, 1 differences, 2 unreadable input.

import { mkdir, readFile, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const RUNNER_TOOLS = new Set(['create_change_session', 'begin_change_set', 'finish_change_set']);
const ISO_DATE_TIME = /^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?$/u;
const CUSTOM_FIELD = /customfield_\d+/gu;
const ABSENT = '<absent>';

class InputError extends Error {}

const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const isIdKey = key => key === 'id' || /Id$/u.test(key);
const isTimeKey = key => /.At$/u.test(key);
const scalar = value => typeof value === 'string' || typeof value === 'number';

/** Placeholder numbering and value normalization for one trace. */
function createNormalizer(placeholder) {
  const walk = value => {
    if (Array.isArray(value)) return value.map(walk);
    if (isObject(value)) {
      return Object.fromEntries(Object.entries(value).map(([key, item]) =>
        [key, isTimeKey(key) && scalar(item) ? '<time>' : isIdKey(key) && scalar(item) ? placeholder(item) : walk(item)]));
    }
    if (typeof value !== 'string') return value;
    if (ISO_DATE_TIME.test(value)) return '<time>';
    return value.replace(CUSTOM_FIELD, placeholder);
  };
  return walk;
}

/** A live result is often the raw JSON text of the tool answer. */
function parsedResult(result) {
  if (typeof result !== 'string' || !/^\s*[[{]/u.test(result)) return result;
  try { return JSON.parse(result); } catch { return result; }
}

const canonical = value => JSON.stringify(value, (_key, item) => isObject(item)
  ? Object.fromEntries(Object.keys(item).sort().map(key => [key, item[key]])) : item);

const maskIds = createNormalizer(() => '<id>');

/** The calls of one trace without runner calls, with the key used to pair them with the other trace. */
function preparedCalls(entries) {
  return entries.filter(entry => !RUNNER_TOOLS.has(entry.tool)).map(entry => ({
    entry, tool: entry.tool, key: `${entry.tool}\u0000${canonical(maskIds(entry.arguments ?? {}))}` }));
}

/**
 * The order-preserving common subsequence of two key lists with the most elements; among the longest the one taking
 * the earliest simulated elements, then the earliest live elements. Returns the index pairs [simulated, live].
 */
function commonSubsequence(left, right) {
  const width = right.length + 1;
  const suffix = new Int32Array((left.length + 1) * width);
  for (let i = left.length - 1; i >= 0; i -= 1) {
    for (let j = right.length - 1; j >= 0; j -= 1) {
      suffix[i * width + j] = left[i] === right[j] ? suffix[(i + 1) * width + j + 1] + 1
        : Math.max(suffix[(i + 1) * width + j], suffix[i * width + j + 1]);
    }
  }
  const pairs = [];
  let i = 0;
  let j = 0;
  for (let rest = suffix[0]; rest > 0; rest -= 1) {
    let found = false;
    for (let p = i; p < left.length && !found; p += 1) {
      for (let q = j; q < right.length; q += 1) {
        if (left[p] === right[q] && suffix[(p + 1) * width + q + 1] === rest - 1) {
          pairs.push([p, q]);
          i = p + 1;
          j = q + 1;
          found = true;
          break;
        }
      }
    }
  }
  return pairs;
}

/** Pairs the calls of the two traces: per tool, the equal keys that fall into the common subsequence of the key lists. */
function pairCalls(sides) {
  const byTool = sides.map(calls => {
    const groups = new Map();
    for (const call of calls) {
      if (!groups.has(call.tool)) groups.set(call.tool, []);
      groups.get(call.tool).push(call);
    }
    return groups;
  });
  const counterpart = new Map();
  for (const [tool, simulatedCalls] of byTool[0]) {
    const liveCalls = byTool[1].get(tool);
    if (!liveCalls) continue;
    for (const [i, j] of commonSubsequence(simulatedCalls.map(call => call.key), liveCalls.map(call => call.key))) {
      counterpart.set(simulatedCalls[i], liveCalls[j]);
    }
  }
  return counterpart;
}

function diffValues(simulated, live, at, out) {
  if (Array.isArray(simulated) && Array.isArray(live)) {
    for (let index = 0; index < Math.max(simulated.length, live.length); index += 1) {
      diffValues(index < simulated.length ? simulated[index] : ABSENT, index < live.length ? live[index] : ABSENT, `${at}[${index}]`, out);
    }
  } else if (isObject(simulated) && isObject(live)) {
    for (const key of new Set([...Object.keys(simulated), ...Object.keys(live)])) {
      diffValues(Object.hasOwn(simulated, key) ? simulated[key] : ABSENT, Object.hasOwn(live, key) ? live[key] : ABSENT, `${at}.${key}`, out);
    }
  } else if (canonical(simulated) !== canonical(live)) out.push({ path: at, simulated, live });
}

/** Compares two lists of raw trace entries. */
export function compareTraces(simulatedEntries, liveEntries) {
  const sides = [preparedCalls(simulatedEntries), preparedCalls(liveEntries)];
  const counterpart = pairCalls(sides);
  const normalizers = sides.map(() => {
    const ids = new Map();
    return createNormalizer(value => {
      const key = String(value);
      if (!ids.has(key)) ids.set(key, `<id:${ids.size + 1}>`);
      return ids.get(key);
    });
  });
  const normalize = (side, call) => {
    call.normalized = { tool: call.tool, arguments: normalizers[side](call.entry.arguments ?? {}),
      result: normalizers[side](parsedResult(call.entry.result) ?? null), isError: call.entry.isError === true };
  };
  // numbering: the paired calls in the order of the simulated trace (the live call through its counterpart), then the rest
  for (const call of sides[0]) {
    const other = counterpart.get(call);
    if (!other) continue;
    normalize(0, call);
    normalize(1, other);
  }
  const taken = new Set(counterpart.values());
  for (const call of sides[0]) if (!counterpart.has(call)) normalize(0, call);
  for (const call of sides[1]) if (!taken.has(call)) normalize(1, call);
  const different = [];
  const onlySimulated = [];
  for (const call of sides[0]) {
    const other = counterpart.get(call);
    if (!other) { onlySimulated.push(call.normalized); continue; }
    const paths = [];
    diffValues(call.normalized.arguments, other.normalized.arguments, 'arguments', paths);
    diffValues(call.normalized.result, other.normalized.result, 'result', paths);
    if (call.normalized.isError !== other.normalized.isError) {
      paths.push({ path: 'isError', simulated: call.normalized.isError, live: other.normalized.isError });
    }
    if (paths.length) different.push({ tool: call.tool, arguments: call.normalized.arguments, paths });
  }
  const onlyLive = sides[1].filter(call => !taken.has(call)).map(call => call.normalized);
  return { equal: !different.length && !onlySimulated.length && !onlyLive.length, different, onlySimulated, onlyLive };
}

async function loadTrace(location, role) {
  let file = location;
  try { if ((await stat(location)).isDirectory()) file = path.join(location, 'tool-trace.json'); }
  catch { throw new InputError(`${role}: не найден ${location}`); }
  let content;
  try { content = await readFile(file, 'utf8'); } catch { throw new InputError(`${role}: не найден ${file}`); }
  let entries;
  try { entries = JSON.parse(content); } catch { throw new InputError(`${role}: ${file} не JSON`); }
  if (!Array.isArray(entries) || !entries.every(entry => isObject(entry) && typeof entry.tool === 'string' && entry.tool)) {
    throw new InputError(`${role}: ${file}: неизвестный формат записи (ожидался массив {tool, arguments, result})`);
  }
  return entries;
}

export async function main(argv = process.argv.slice(2)) {
  try {
    const positional = [];
    let out = null;
    for (let index = 0; index < argv.length; index += 1) {
      if (argv[index] === '--out') {
        if (argv[index + 1] === undefined) throw new InputError('--out требует значение');
        out = argv[++index];
      } else if (argv[index].startsWith('--')) throw new InputError(`неизвестный аргумент: ${argv[index]}`);
      else positional.push(argv[index]);
    }
    if (positional.length !== 2) throw new InputError('использование: node evals/report/differential.mjs <simulated> <live> [--out <json>]');
    const result = compareTraces(await loadTrace(positional[0], 'simulated'), await loadTrace(positional[1], 'live'));
    const output = `${JSON.stringify(result, null, 2)}\n`;
    if (out) {
      await mkdir(path.dirname(path.resolve(out)), { recursive: true });
      await writeFile(out, output);
    }
    process.stdout.write(output);
    return result.equal ? 0 : 1;
  } catch (error) {
    if (!(error instanceof InputError)) throw error;
    console.error(error.message);
    return 2;
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.exitCode = await main();
}
