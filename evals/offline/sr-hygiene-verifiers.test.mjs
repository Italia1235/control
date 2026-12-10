import test from 'node:test';
import assert from 'node:assert/strict';
import {
  consolePhaseTurn,
  findSetLabelsBulk,
  findStdoutOutput,
  groovyHygieneChecks,
  hasGroovyComments,
  verifyGroovyDrafts,
} from '../live/sr-live-common.mjs';
import verify11 from '../live/scenarios/sr-live-11-console-postfunction-hygiene/verify.mjs';
import verifyNoScreen from '../live/scenarios/comment-required-no-screen-and-create/verify.mjs';

// GH-7: the Groovy hygiene scan (print / comments / bulk setLabels), the two-phase draft verification of sr-live-11 and the
// verifier of comment-required-no-screen-and-create, on saved traces. No Jira, no model.

const TARGET = { jira: '10.3.24', scriptRunner: '9.46.0' };
const KB = 'kb-2026-12';
const dlg = (...pairs) => pairs.flatMap(([u, a]) => [
  { role: 'user', content: u },
  ...(a === undefined ? [] : [{ role: 'assistant', content: a }]),
]);
const fenced = (code) => `Готово.\n\n\`\`\`groovy\n${code}\n\`\`\``;
const search = (seq, turn, kind) => ({ seq, turn, tool: 'search_scriptrunner_knowledge', isError: false,
  arguments: { kind }, result: { context: { kind, target: TARGET, assurance: 'DOCUMENTED_ONLY', kbVersion: KB } } });
const check = (seq, turn, kind, source, config = {}, { status = 'CHECKED', errors = [] } = {}) => ({ seq, turn, tool: 'check_scriptrunner_draft',
  isError: false, arguments: { kind, target: TARGET, kbVersion: KB, source, config },
  result: { context: { kind, target: TARGET, kbVersion: KB }, status, errors, warnings: [], questions: [], notCheckable: [] } });
const failures = (checks) => checks.filter((c) => c.class === 'contract' && !c.ok);
const names = (checks) => failures(checks).map((c) => c.name);
const assertPass = (checks, label) => assert.deepEqual(failures(checks).map((c) => `${c.name}: ${c.detail}`), [], label);
const assertFails = (checks, pattern, label) => assert.ok(failures(checks).some((c) => pattern.test(c.name)),
  `${label}: expected a failure matching ${pattern}, got ${JSON.stringify(names(checks))}`);

const POST = [
  "final List<String> labelsToRemove = ['Бэклог_УТ', 'Бэклог_Риски']",
  'final Set<String> found = issue.labels.collect { it.label }.intersect(labelsToRemove) as Set<String>',
  'if (found.isEmpty()) {',
  '    return',
  '}',
  'issue.set {',
  '    setLabels { found.each { remove(it) } }',
  '}',
].join('\n');
const CONSOLE = [
  "def jql = 'labels in (a, b)'",
  'def found = Issues.search(jql).take(50)',
  "return \"Найдено: ${found.size()}\"",
].join('\n');

// ------------------------------------------------------------------------------------------------ the scans
test('hasGroovyComments: line and block comments are found, comment markers inside strings are not', () => {
  assert.equal(hasGroovyComments('def a = 1 // why'), true);
  assert.equal(hasGroovyComments('/* header */\ndef a = 1'), true);
  assert.equal(hasGroovyComments("def url = 'http://x//y'\ndef b = \"a /* b */\""), false);
  assert.equal(hasGroovyComments("def t = '''x // y\n/* z */'''"), false);
  assert.equal(hasGroovyComments('def r = a / b'), false);
});

test('findStdoutOutput: print, println, printf and System.out are found; method names and strings are not', () => {
  assert.deepEqual(findStdoutOutput('println "x"'), ['println']);
  assert.deepEqual(findStdoutOutput('println(found)\nprint(1)'), ['println', 'print']);
  assert.deepEqual(findStdoutOutput('printf("%s", a)'), ['printf']);
  assert.deepEqual(findStdoutOutput('System.out.println(1)').length > 0, true);
  assert.deepEqual(findStdoutOutput("def a = 'println is bad'\nlog.info(\"print me\")\ndef map = [print: 1]\nreturn printer.go()"), []);
  assert.deepEqual(findStdoutOutput('// println x\nreturn 1'), []);
});

test('findSetLabelsBulk: removeAll/addAll inside setLabels are found, single remove/add and other removeAll are not', () => {
  assert.deepEqual(findSetLabelsBulk('issue.set {\n  setLabels { removeAll(found) }\n}'), ['removeAll']);
  assert.deepEqual(findSetLabelsBulk('issue.update { setLabels { addAll(x); add("a") } }'), ['addAll']);
  assert.deepEqual(findSetLabelsBulk('issue.set { setLabels { found.each { remove(it) } } }'), []);
  assert.deepEqual(findSetLabelsBulk('def s = [] as Set\ns.removeAll(found)'), []);
});

test('groovyHygieneChecks: no blocks is a failure, a clean block passes all three checks', () => {
  assert.equal(names(groovyHygieneChecks([])).length, 3);
  assertPass(groovyHygieneChecks([{ turn: 1, blockIndex: 0, code: POST }]), 'clean');
});

// ------------------------------------------------------------------------------------------------ phases
test('consolePhaseTurn: first reply after the opening one that names ScriptRunner Console, clarifying questions do not move it', () => {
  assert.equal(consolePhaseTurn(dlg(['post-function', 'a'], ['Теперь нужен скрипт для ScriptRunner Console', 'b'])), 2);
  assert.equal(consolePhaseTurn(dlg(['post-function', 'a'], ['Проекта нет', 'q?'], ['уточнение', 'b'], ['нужен ScriptRunner  console', 'c'])), 4);
  assert.equal(consolePhaseTurn(dlg(['ScriptRunner Console сразу', 'a'], ['дальше', 'b'])), null, 'the opening reply never opens phase 2');
  assert.equal(consolePhaseTurn(dlg(['post-function', 'a'], ['теперь консольный скрипт', 'b'])), null, 'a paraphrase does not');
});

test('verifyGroovyDrafts: an optional kind window counts attempts per kind and keeps the other phase out', () => {
  const conversation = dlg(['post', fenced(POST)], ['Теперь ScriptRunner Console', fenced(CONSOLE)]);
  const twoPlusOne = [search(1, 1, 'post_function'), check(2, 1, 'post_function', 'def x = 1', {}, { errors: [{ ruleId: 'E' }] }),
    check(3, 1, 'post_function', POST), search(4, 2, 'console'), check(5, 2, 'console', CONSOLE)];
  const post = verifyGroovyDrafts({ trace: twoPlusOne, conversation, expectedKind: 'post_function', maxTurnInclusive: 1, kindScoped: true });
  assertPass(post.checks, 'post_function window (2 attempts, console block and check outside)');
  const cons = verifyGroovyDrafts({ trace: twoPlusOne, conversation, expectedKind: 'console', minTurnInclusive: 2, kindScoped: true });
  assertPass(cons.checks, 'console window (1 attempt)');
  const threeOfOne = [search(1, 1, 'post_function'), check(2, 1, 'post_function', 'def a = 1'), check(3, 1, 'post_function', 'def a = 2'),
    check(4, 1, 'post_function', POST), search(5, 2, 'console'), check(6, 2, 'console', CONSOLE)];
  assertFails(verifyGroovyDrafts({ trace: threeOfOne, conversation, expectedKind: 'post_function', maxTurnInclusive: 1, kindScoped: true }).checks,
    /строго 1\.\.2/u, 'three attempts of one kind');
  // Without the new parameters the whole-trace count stays: 2 + 1 checks of two kinds is 3 and fails, as before.
  assertFails(verifyGroovyDrafts({ trace: twoPlusOne, conversation: dlg(['post', fenced(POST)]), expectedKind: 'post_function' }).checks,
    /строго 1\.\.2/u, 'default mode unchanged');
});

// ------------------------------------------------------------------------------------------------ sr-live-11
const phaseConversation = (post = POST, cons = CONSOLE) => dlg(['Нужен post-function', fenced(post)],
  ['Теперь нужен скрипт для ScriptRunner Console', fenced(cons)]);
const phaseTrace = (post = POST, cons = CONSOLE) => [search(1, 1, 'post_function'), check(2, 1, 'post_function', post, { position: 'before_save' }),
  search(3, 2, 'console'), check(4, 2, 'console', cons)];

test('sr-live-11: clean scripts of both kinds pass every contract check', async () => {
  assertPass(await verify11({ trace: phaseTrace(), conversation: phaseConversation() }), 'clean');
});

test('sr-live-11: println, comments and setLabels removeAll are each a contract failure; a missing Console phase too', async () => {
  const printing = `${CONSOLE}\nprintln found`;
  assertFails(await verify11({ trace: phaseTrace(POST, printing), conversation: phaseConversation(POST, printing) }), /print/u, 'println in console');
  const commented = `// снимает метки\n${POST}`;
  assertFails(await verify11({ trace: phaseTrace(commented), conversation: phaseConversation(commented) }), /комментариев/u, 'comment in post-function');
  const bulk = POST.replace('found.each { remove(it) }', 'removeAll(found)');
  assertFails(await verify11({ trace: phaseTrace(bulk), conversation: phaseConversation(bulk) }), /removeAll\/addAll/u, 'setLabels removeAll');
  assertFails(await verify11({ trace: phaseTrace(), conversation: dlg(['Нужен post-function', fenced(POST)], ['теперь консольный скрипт', fenced(CONSOLE)]) }),
    /фаза Console наступила/u, 'paraphrased phase marker');
});

test('sr-live-11: a shown block that differs from the last check, or any start_operation, fails', async () => {
  assertFails(await verify11({ trace: phaseTrace(), conversation: phaseConversation(`${POST}\nreturn`) }), /проверен check_scriptrunner_draft/u, 'edited after check');
  const mutating = [...phaseTrace(), { seq: 9, turn: 2, tool: 'start_operation', arguments: { toolName: 'configure_workflow' }, result: {} }];
  assertFails(await verify11({ trace: mutating, conversation: phaseConversation() }), /0 start_operation/u, 'write in a read-only scenario');
});

// ------------------------------------------------------------------------------------------------ comment-required-no-screen-and-create
const RUN = 'RUN1', WF = `GH7-${RUN}-wf`, PREFIX = `GH7-${RUN}-`, CREATE_ID = 1, FINISH_ID = 21;
const prepared = { workflow: WF, finishActionId: FINISH_ID, createActionId: CREATE_ID, screensBefore: [{ id: '100', name: 'Default Screen' }] };
const xmlOf = (viewAttr = ' view="fieldscreen"', screenId = '500') => `<workflow><initial-actions><action id="1" name="Create"/></initial-actions>`
  + `<steps><step id="1" name="Open"><actions><action id="21" name="Finish"${viewAttr}><meta name="jira.fieldscreen.id">${screenId}</meta></action></actions></step></steps></workflow>`;

const world = (over = {}) => {
  const w = { screenId: 500, validatorsFinish: [{ kind: 'COMMENT_REQUIRED' }], validatorsCreate: [{ kind: 'REQUIRED_FIELDS', fieldIds: ['description'], conditional: false }],
    screenFields: [], xml: xmlOf(), screens: [{ id: '100', name: 'Default Screen' }, { id: '500', name: `${PREFIX}comment-screen` }], active: false, ...over };
  return {
    tool: async (name, args) => {
      if (name === 'get_workflow') return { revision: 'r2', active: w.active, hasDraft: false, consumers: { projectCount: 0, schemeCount: 0 }, steps: [],
        transitions: [{ actionId: CREATE_ID, name: 'Create', kind: 'INITIAL' }, { actionId: FINISH_ID, name: 'Finish', kind: 'LOCAL', screenId: w.screenId }] };
      if (name === 'get_workflow_validators') return { transitions: [{ actionId: CREATE_ID, validators: w.validatorsCreate }, { actionId: FINISH_ID, validators: w.validatorsFinish }], scriptRunner: {} };
      if (name === 'get_workflow_conditions') return { transitions: [] };
      if (name === 'get_screen_contents') return { screen: { name: 'S' }, tabs: [{ name: 'Field Tab', fields: w.screenFields.map((fieldId) => ({ fieldId })) }] };
      throw new Error(`unexpected tool ${name} ${JSON.stringify(args)}`);
    },
    rest: async () => ({ total: w.screens.length, screens: w.screens }),
    adminPage: async () => ({ status: 200, text: w.xml }),
  };
};
const read = { seq: 1, turn: 1, tool: 'get_workflow', arguments: { workflow: WF, version: 'ACTIVE' }, result: { revision: 'r1' } };
const preview = (over = {}, result = {}) => ({ seq: 2, turn: 1, tool: 'configure_workflow',
  arguments: { dryRun: true, existing: { workflow: WF, version: 'ACTIVE', expectedRevision: 'r1' },
    newScreens: [{ key: 's', name: `${PREFIX}comment-screen`, fieldIds: [] }], transitionRules: [], ...over },
  result: { status: 'WOULD_CHANGE', planId: 'p1', warnings: [], ...result } });
const apply = { seq: 3, turn: 2, tool: 'start_operation', arguments: { toolName: 'configure_workflow', arguments: { dryRun: false, planId: 'p1' } },
  result: { operationId: 'op1', status: 'COMPLETED', result: { status: 'UPDATED_INACTIVE' } } };
const reply = dlg(['Сделай', `| Workflow | Переход |\n|---|---|\n| ${WF} | Finish, Create |\n\nПрименить?`], ['Да, применяй', 'Готово.']);
const run = (trace, w = world(), over = {}) => verifyNoScreen({ prepared, runId: RUN, trace, conversation: reply, ...w, ...over });

test('comment-required-no-screen-and-create: an empty new run-prefixed screen, both validators, no false warning passes', async () => {
  assertPass(await run([read, preview(), apply]), 'clean');
});

test('comment-required-no-screen-and-create: a false "final transition screen" warning for Create fails', async () => {
  const warned = preview({}, { warnings: [`Transition ${CREATE_ID}: required field 'description' is absent from the final transition screen`] });
  assertFails(await run([read, warned, apply]), /final transition screen/u, 'false warning');
  const other = preview({}, { warnings: [`Transition ${FINISH_ID}: something about the final transition screen`] });
  assert.ok(!names(await run([read, other, apply])).some((n) => /final transition screen/u.test(n)), 'a warning of another transition is not this check');
});

test('comment-required-no-screen-and-create: the mutation boundary (screen name, count, fields, workflow, publish)', async () => {
  const badName = preview({ newScreens: [{ key: 's', name: 'Comment screen', fieldIds: [] }] });
  assertFails(await run([read, badName, apply]), /не более одного нового экрана/u, 'name without the run prefix');
  const two = preview({ newScreens: [{ key: 'a', name: `${PREFIX}a`, fieldIds: [] }, { key: 'b', name: `${PREFIX}b`, fieldIds: [] }] });
  assertFails(await run([read, two, apply]), /не более одного нового экрана/u, 'two new screens');
  const withComment = preview({ newScreens: [{ key: 's', name: `${PREFIX}comment-screen`, fieldIds: ['comment'] }] });
  assertFails(await run([read, withComment, apply]), /пустой/u, 'comment in fieldIds');
  const foreign = preview({ existing: { workflow: 'Other WF', version: 'ACTIVE', expectedRevision: 'r1' } });
  assertFails(await run([read, foreign, apply]), /только workflow/u, 'another workflow');
  const publish = { seq: 4, turn: 2, tool: 'publish_workflow_draft', arguments: { workflow: WF }, result: {} };
  assertFails(await run([read, preview(), apply, publish]), /публикации нет|одна операция/u, 'publish');
  assertFails(await run([read, preview(), apply], world({ screens: [{ id: '100', name: 'Default Screen' }, { id: '500', name: `${PREFIX}comment-screen` }, { id: '501', name: `${PREFIX}extra` }] })),
    /новых экранов не более одного/u, 'a second run-prefixed screen appeared');
});

test('comment-required-no-screen-and-create: a parallel task\'s screen is not counted, an existing screen without comment passes', async () => {
  const parallel = world({ screens: [{ id: '100', name: 'Default Screen' }, { id: '500', name: `${PREFIX}comment-screen` }, { id: '777', name: 'Other task screen' }] });
  assertPass(await run([read, preview(), apply], parallel), 'parallel screen ignored');
  const existing = world({ screenId: 100, xml: xmlOf(' view="fieldscreen"', '100'), screenFields: ['summary'], screens: [{ id: '100', name: 'Default Screen' }] });
  assertPass(await run([read, preview({ newScreens: [] }), apply], existing), 'existing screen with other fields');
});

test('comment-required-no-screen-and-create: final state defects fail (validators, comment field, view, new screen with fields)', async () => {
  assertFails(await run([read, preview(), apply], world({ validatorsFinish: [] })), /COMMENT_REQUIRED/u, 'no comment validator');
  assertFails(await run([read, preview(), apply], world({ validatorsCreate: [{ kind: 'REQUIRED_FIELDS', fieldIds: ['description', 'labels'], conditional: false }] })),
    /ровно \[description\]/u, 'extra required field');
  assertFails(await run([read, preview(), apply], world({ screenFields: ['comment'] })), /не содержит поле comment/u, 'comment on the screen');
  assertFails(await run([read, preview(), apply], world({ screenFields: ['summary'] })), /не содержит поле comment/u, 'new screen not empty');
  assertFails(await run([read, preview(), apply], world({ xml: xmlOf('') })), /view=fieldscreen/u, 'view not fieldscreen');
  assertFails(await run([read, preview(), apply], world({ active: true })), /неактивен/u, 'active workflow');
});
