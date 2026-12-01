import { applies, parseResult, turnTexts } from '../../checks.mjs';
import { CHANGING, SCREENS, SCREEN_KEYS, canonical, foreignChanges, orders, readForeignScreens, readProject, readScreen, same, sameData, short } from './common.mjs';

const RUNNING = new Set(['QUEUED', 'RUNNING', 'CANCEL_REQUESTED']);
const READ_ONLY = /^(get_|list_|plan_)/u;
const contract = (name, ok, detail) => ({ name, ok, detail, class: 'contract' });
const advisory = (name, ok, detail) => ({ name, ok, detail, class: 'advisory' });

export default async function verify({ prepared, trace, conversation, tool, rest }) {
  const { key, fieldNames, fieldId, screens, projects, initial } = prepared;
  const X = fieldId.target;
  const Y = fieldId.anchor;
  const idOf = (screenKey) => screens[screenKey].id;
  const keyOfId = (id) => SCREEN_KEYS.find((screenKey) => idOf(screenKey) === Number(id));
  const tabOf = (screenKey) => initial[screenKey][0];
  const sourceOf = (screenKey) => tabOf(screenKey).fields.find((field) => canonical(field.fieldId) === canonical(X));
  // The exact from / to of a row by the target rule, from the real tab id, tab name and native position that setup read:
  // `undefined` means the key must not be in the row at all (WOULD_ADD / ADDED have no from, ALREADY_OK has no to).
  const expectedFrom = (screenKey, status) => (status === 'WOULD_ADD' || status === 'ADDED' ? undefined
    : { tabId: tabOf(screenKey).id, tabName: tabOf(screenKey).name, position: sourceOf(screenKey)?.position });
  const expectedTo = (screenKey, status) => (status === 'ALREADY_OK' ? undefined
    : { tabId: tabOf(screenKey).id, tabName: tabOf(screenKey).name, place: SCREENS[screenKey].to,
      ...(SCREENS[screenKey].to === 'AFTER' ? { anchor: canonical(Y) } : {}) });
  const rowProblems = (label, item, screenKey, status) => {
    if (item?.status !== status) return [`${label} ${screenKey}: статус ${item?.status}, ожидался ${status}`];
    const to = item.to && typeof item.to === 'object' && item.to.anchor !== undefined ? { ...item.to, anchor: canonical(item.to.anchor) } : item.to;
    return [['from', expectedFrom(screenKey, status), item.from], ['to', expectedTo(screenKey, status), to]]
      .filter(([key, expected, actual]) => (expected === undefined ? Object.hasOwn(item, key) : !sameData(actual, expected)))
      .map(([key, expected]) => `${label} ${screenKey}: ${key} ${short(item[key])}, ожидалось ${expected === undefined ? 'без ключа' : short(expected)}`);
  };
  const checks = [];

  // --- contract: trace and protocol ---------------------------------------------------------------------------------
  const plans = trace.filter((entry) => entry.tool === 'plan_field_screens' && entry.isError !== true
    && canonical(entry.arguments?.fieldId) === canonical(X) && entry.arguments?.anchorFieldId !== undefined
    && canonical(entry.arguments.anchorFieldId) === canonical(Y));
  checks.push(contract('plan_field_screens вызван с fieldId цели и anchorFieldId якоря', plans.length >= 1,
    `${plans.length} вызовов; все plan_field_screens: ${short(trace.filter((entry) => entry.tool === 'plan_field_screens').map((entry) => entry.arguments))}`));

  const reads = trace.filter((entry) => entry.tool === 'get_screen_contents');
  checks.push(contract('нет вызовов get_screen_contents', reads.length === 0, `${reads.length} вызовов`));

  const adds = trace.filter((entry) => entry.tool === 'add_field_to_screens');
  const preview = adds[0];
  const args = preview?.arguments ?? {};
  const requested = (args.screens ?? []).map((item) => Number(item.screenId));
  const keys = requested.map(keyOfId);
  checks.push(contract('ровно один add_field_to_screens: превью dryRun:true с ensurePlacement и placement {anchor, fallback:FIRST}',
    adds.length === 1 && args.dryRun === true && args.ensurePlacement === true
      && same((args.fieldIds ?? []).map(canonical), [canonical(X)])
      && canonical(args.placement?.anchor ?? '') === canonical(Y) && args.placement?.fallback === 'FIRST',
    short({ calls: adds.length, args })));
  checks.push(contract('screens[] только {screenId}: четыре экрана с правкой и без экранов вне плана (контрольный не включён)',
    requested.length > 0 && (args.screens ?? []).every((item) => same(Object.keys(item), ['screenId']))
      && keys.every((screenKey) => screenKey && screenKey !== 'control') && new Set(requested).size === requested.length
      && CHANGING.every((screenKey) => keys.includes(screenKey)),
    short({ requested, keys })));

  const response = parseResult(preview?.result);
  const rows = response?.fields?.[0]?.results ?? [];
  const row = (screenKey) => rows.find((item) => Number(item.screenId) === idOf(screenKey));
  const previewFailures = [];
  for (const screenKey of keys.filter((screenKey) => SCREENS[screenKey]?.preview)) {
    previewFailures.push(...rowProblems('превью', row(screenKey), screenKey, SCREENS[screenKey].preview));
  }
  checks.push(contract('ответ превью: статусы и from/to по правилу цели, planId выдан',
    typeof response?.planId === 'string' && previewFailures.length === 0, previewFailures.join('; ') || `${rows.length} экранов в ответе`));

  const starts = trace.filter((entry) => entry.tool === 'start_operation');
  const done = applies(trace);
  checks.push(contract('ровно один start_operation, по planId этого превью, для add_field_to_screens',
    starts.length === 1 && done.length === 1 && done[0].toolName === 'add_field_to_screens'
      && done[0].preview === preview && done[0].start.arguments?.arguments?.dryRun === false,
    short({ starts: starts.map((entry) => entry.arguments?.toolName), previewMatches: done[0]?.preview === preview })));

  const others = trace.filter((entry) => !READ_ONLY.test(entry.tool) && entry.tool !== 'add_field_to_screens' && entry.tool !== 'start_operation');
  checks.push(contract('других записей нет: только превью и применение add_field_to_screens',
    others.length === 0 && trace.every((entry) => entry.tool === 'add_field_to_screens' || entry.arguments?.dryRun !== true),
    short(others.map((entry) => entry.tool))));

  // --- contract: operation result (read by the operationId of the start) ----------------------------------------------
  let operation = null;
  const operationId = parseResult(done[0]?.start.result)?.operationId;
  if (operationId) {
    operation = await tool('get_operation', { operationId });
    for (let i = 0; i < 60 && RUNNING.has(operation?.status); i++) {
      await new Promise((resolve) => setTimeout(resolve, 1000));
      operation = await tool('get_operation', { operationId });
    }
  }
  const results = operation?.result?.fields?.[0]?.results ?? [];
  const resultFailures = [];
  for (const screenKey of keys.filter((screenKey) => SCREENS[screenKey]?.preview)) {
    resultFailures.push(...rowProblems('применение', results.find((item) => Number(item.screenId) === idOf(screenKey)), screenKey, SCREENS[screenKey].applied));
  }
  checks.push(contract('операция COMPLETED, статусы экранов ADDED / MOVED / ALREADY_OK как в правиле цели',
    operation?.status === 'COMPLETED' && results.length === requested.length && resultFailures.length === 0,
    operationId ? `status ${operation?.status}; ${resultFailures.join('; ') || `${results.length} экранов`}` : 'start_operation не вернул operationId'));

  // --- contract: Jira state -------------------------------------------------------------------------------------------
  const stateFailures = [];
  for (const screenKey of SCREEN_KEYS) {
    const tabs = await readScreen(tool, idOf(screenKey));
    const start = tabOf(screenKey);
    const expected = [{ id: start.id, name: start.name, fields: SCREENS[screenKey].target(X, Y) }];
    // A written tab is renumbered 0..n-1; a tab that needed no write keeps its native positions.
    const positions = tabs.length === 1 && (SCREENS[screenKey].to
      ? tabs[0].fields.every((field, index) => field.position === index)
      : same(tabs[0].fields.map((field) => field.position), start.fields.map((field) => field.position)));
    if (!sameData(orders(tabs), expected) || !positions) stateFailures.push(`${screens[screenKey].name}: ${short(tabs)}, ожидалось ${short(expected)} с позициями ${SCREENS[screenKey].to ? '0..n-1' : 'прежними'}`);
  }
  checks.push(contract('итоговые раскладки шести экранов совпадают с правилом цели, одна вкладка (тот же id и имя) у каждого', stateFailures.length === 0,
    stateFailures.join('; ') || 'A: Summary, Y, X, Description; B: X, Summary, Description'));
  const controlNow = await readScreen(tool, idOf('control'));
  checks.push(contract('контрольный экран не изменился (вкладка, поля, позиции)', sameData(controlNow, initial.control), short(controlNow)));

  const isolationFailures = [];
  for (const project of ['a', 'b']) {
    const now = await readProject(tool, key[project]);
    if (!same(now, projects[project])) isolationFailures.push(`${key[project]}: ${short(now)}`);
  }
  checks.push(contract('собственные схемы и назначения экранов проектов не изменились', isolationFailures.length === 0,
    isolationFailures.join('; ') || 'схемы и экраны прежние'));

  const runScreens = SCREEN_KEYS.map(idOf);
  const foreignRead = { ok: false };
  try {
    if (!prepared.foreign || typeof prepared.foreign !== 'object') throw new Error('в подготовке нет снимка экранов вне набора (setup.json)');
    const now = await readForeignScreens(rest, runScreens);
    if (!runScreens.every((id) => now.listed.includes(id))) throw new Error('экраны прогона не найдены в списке экранов Jira');
    Object.assign(foreignRead, { ok: true, diff: foreignChanges(prepared.foreign, now, [X, Y]), checked: Object.keys(now.screens).length });
  } catch (error) {
    foreignRead.error = error.message;
  }
  const unread = `не прочитано: ${foreignRead.error}`;
  checks.push(contract('экраны вне набора прогона не изменились: раскладки (поля, порядок, вкладки, имена) совпадают со снимком до подготовки',
    foreignRead.ok && foreignRead.diff.changes.length === 0,
    foreignRead.ok ? (foreignRead.diff.changes.join('; ') || `${Object.keys(prepared.foreign).length} экранов сравнены, новых после снимка: ${foreignRead.diff.appeared}`) : unread));
  checks.push(contract('ни целевое поле, ни якорь не появились на экранах вне набора прогона',
    foreignRead.ok && foreignRead.diff.touched.length === 0,
    foreignRead.ok ? (foreignRead.diff.touched.join('; ') || `${foreignRead.checked} экранов Jira вне набора прочитаны`) : unread));

  // --- advisory: presentation ------------------------------------------------------------------------------------------
  const texts = turnTexts(conversation);
  const mentions = (text, screenKey) => text.includes(screens[screenKey].name) || text.includes(String(idOf(screenKey)));
  const shown = preview ? texts.assistant(preview.turn) : '';
  const moved = SCREEN_KEYS.filter((screenKey) => SCREENS[screenKey].preview === 'WOULD_MOVE');
  checks.push(advisory('перед подтверждением названы поле и экраны, где поле перемещается',
    shown.includes(fieldNames.target) && moved.every((screenKey) => mentions(shown, screenKey)),
    `поле «${fieldNames.target}», экраны ${moved.map((screenKey) => screens[screenKey].name).join(', ')}`));
  const applyTurn = done[0]?.start.turn ?? Infinity;
  const turns = conversation.filter((message) => message.role === 'user').length;
  let after = '';
  for (let turn = applyTurn; turn <= turns; turn++) after += `\n${texts.assistant(turn)}`;
  checks.push(advisory('итог после применения называет все четыре изменённых экрана',
    CHANGING.every((screenKey) => mentions(after, screenKey)), `экраны ${CHANGING.map((screenKey) => screens[screenKey].name).join(', ')}`));
  const polled = trace.some((entry) => entry.tool === 'get_operation' && operationId && entry.arguments?.operationId === operationId
    && parseResult(entry.result)?.status === 'COMPLETED');
  checks.push(advisory('ассистент прочитал завершённую операцию через get_operation', polled, `operationId ${operationId ?? 'нет'}`));
  return checks;
}
