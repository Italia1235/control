import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtemp, readdir, readFile, realpath, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { delimiter, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const run = promisify(execFile);
const launcher = fileURLToPath(new URL('./listener-authoring-compile.java', import.meta.url));
const baselineArgs = fileURLToPath(new URL('../../build/sdd/LOCAL-024/baseline-classpath.args', import.meta.url));
const target = { jira: '10.3.24', scriptRunner: '9.47.0', hapi: '9.47.0', groovy: '4.0.29' };
const imports = 'ScriptRunner JiraImportCustomizer 9.47.0 built-ins (target has no Assets plugin)';

export function extractGroovyBlock(answer) {
  if (typeof answer !== 'string') return null;
  const marker = /^ {0,3}(`{3,}|~{3,})([^\r\n]*)(\r?\n|$)/gm;
  let opening, result = null;
  for (const match of answer.matchAll(marker)) {
    const [, fence, info] = match;
    if (!opening) {
      if (fence[0] === '`' && info.includes('`')) continue;
      opening = { fence, groovy: /^groovy(?:\s|$)/i.test(info.trim()), body: match.index + match[0].length };
    } else if (fence[0] === opening.fence[0] && fence.length >= opening.fence.length && !info.trim()) {
      if (opening.groovy) {
        if (result !== null) return null;
        result = answer.slice(opening.body, match.index);
      }
      opening = undefined;
    }
  }
  return opening?.groovy ? null : result;
}

const jarsIn = async dir => (await readdir(dir)).filter(name => name.endsWith('.jar')).sort().map(name => join(dir, name));

async function installedClasspath() {
  const stand = join(tmpdir(), 'control-local-023-stands', 'hapi');
  const jira = join(stand, `amps-standalone-jira-${target.jira}`, 'target', 'jira');
  const webapp = join(jira, 'webapp', 'WEB-INF');
  const felix = join(jira, 'home', 'plugins', '.osgi-plugins', 'felix', 'felix-cache');
  const bundles = (await readdir(felix)).filter(name => /^bundle\d+$/.test(name));
  const libDirs = [];
  for (const bundle of bundles) {
    const lib = join(felix, bundle, 'version0.0', 'bundle.jar-embedded', 'META-INF', 'lib');
    if (await stat(join(lib, `hapi-jira-common-${target.hapi}.jar`)).catch(missing => {
      if (missing.code !== 'ENOENT') throw missing;
    })) libDirs.push(lib);
  }
  if (libDirs.length !== 1) throw new Error(`Expected one installed ScriptRunner ${target.scriptRunner} embedded lib directory; found ${libDirs.length}.`);
  return [join(stand, `scriptrunner-${target.scriptRunner}.jar`), ...await jarsIn(libDirs[0]),
    join(webapp, 'classes'), ...await jarsIn(join(webapp, 'lib'))];
}

async function classpathFor(explicit, classpathArgs) {
  if (!explicit?.length) {
    try {
      return { entries: await installedClasspath(), source: 'LOCAL-023 exact-version stand files' };
    } catch (missing) {
      // A standalone classpath file is also supported on machines without the retained stand.
      if (missing.code !== 'ENOENT') throw missing;
      const args = await readFile(classpathArgs, 'utf8');
      const line = /^\uFEFF?-cp\r?\n"([^"\r\n]+)"\r?\n?$/.exec(args)?.[1];
      if (!line) throw new Error('Expected a Java argfile with -cp and one quoted classpath.');
      explicit = line.split(delimiter).filter(entry => entry.endsWith('.jar'));
    }
  }
  const entries = [];
  for (const input of explicit) {
    const path = resolve(input);
    if ((await stat(path)).isDirectory()) entries.push(...await jarsIn(path), path);
    else if (path.endsWith('.jar')) entries.push(path);
    else throw new Error(`Not a JAR or a classpath directory: ${path}`);
  }
  return { entries, source: 'supplied local classpath' };
}

function quotedArg(path) {
  return `"${path.replaceAll('\\', '\\\\').replaceAll('"', '\\"')}"`;
}

export async function compileCalibration({ classpathArgs = baselineArgs, targetClasspath, selected, records }) {
  const results = [];
  const environment = { target, imports, phase: 'CLASS_GENERATION', execution: false };
  let scratch;
  try {
    if (selected.length !== 4 || new Set(selected).size !== 4) throw new Error('Calibration requires exactly four distinct request IDs.');
    const jobs = [];
    for (const id of selected) {
      const matches = records.filter(record => record.id === id && record.attempt === 1);
      if (matches.length !== 1) throw new Error(`Expected one first answer for ${id}; found ${matches.length}.`);
      const block = extractGroovyBlock(matches[0].answer);
      const result = { id, attempt: 1, blockSha256: block === null ? null : createHash('sha256').update(block).digest('hex') };
      if (block === null || !block.trim()) {
        Object.assign(result, { status: 'FAIL', diagnostics: 'Expected one nonempty fenced Groovy block.' });
      } else {
        jobs.push({ block, result });
      }
      results.push(result);
    }
    const cp = await classpathFor(targetClasspath, classpathArgs);
    environment.classpathSource = cp.source;
    environment.classpath = [...new Set(await Promise.all(cp.entries.map(entry => realpath(entry))))];
    scratch = await mkdtemp(join(tmpdir(), 'listener-authoring-compile-'));
    const argfile = join(scratch, 'java.args');
    const sources = await Promise.all(jobs.map(async ({ block }, index) => {
      const path = join(scratch, `Listener${index + 1}.groovy`);
      await writeFile(path, block, 'utf8');
      return path;
    }));
    await writeFile(argfile, ['-Dfile.encoding=UTF-8', '-cp', quotedArg(environment.classpath.join(delimiter)), quotedArg(launcher), ...sources.map(quotedArg)].join('\n'));
    const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
    const env = { ...process.env };
    for (const variable of ['JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS']) delete env[variable];
    const { stdout, stderr } = await run(java, [`@${argfile}`], { cwd: scratch, env, timeout: 20_000, windowsHide: true });
    const lines = stdout.replace(/\r?\n$/, '').split(/\r?\n/);
    const versionLine = lines.shift()?.split('\t');
    if (versionLine?.length !== 6 || versionLine[0] !== 'TARGET' || versionLine[2] !== target.groovy
          || versionLine[3] !== target.scriptRunner || versionLine[4] !== target.jira || lines.length !== jobs.length) {
      throw new Error(`Invalid compiler response: ${stdout}\n${stderr}`);
    }
    environment.versions = { java: versionLine[1], groovy: versionLine[2], scriptRunner: versionLine[3], hapi: target.hapi, jira: versionLine[4] };
    environment.implicitImports = versionLine[5].split(',');
    for (const [index, { result }] of jobs.entries()) {
      const [status, payload] = lines[index].split('\t');
      if (!['PASS', 'FAIL', 'BLOCKED'].includes(status) || payload === undefined) throw new Error(`Invalid compiler result for ${result.id}.`);
      Object.assign(result, { status, diagnostics: Buffer.from(payload, 'base64').toString('utf8') });
    }
    const blocked = results.some(result => result.status === 'BLOCKED');
    return { status: blocked ? 'BLOCKED' : 'COMPLETE', environment, diagnostics: stderr, results };
  } catch (error) {
    return { status: 'BLOCKED', environment, diagnostics: error.stderr?.trim() || error.message,
      results: results.map(result => result.status ? result : { ...result, status: 'BLOCKED', diagnostics: 'No compiler result.' }) };
  } finally {
    if (scratch) await rm(scratch, { recursive: true, force: true });
  }
}
