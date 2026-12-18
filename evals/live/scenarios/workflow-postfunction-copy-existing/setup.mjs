import { GET_P } from '../../postfunctions-common.mjs';
import { exportXml } from '../../comment-validators-common.mjs';
import { pickStatuses } from '../../validators-common.mjs';
import { SOURCE_FIELD, SR_CLASS, TARGETS, copyWorkflowXml } from '../../postfunction-copy-common.mjs';

// Fresh INACTIVE workflow «GH37-<RUN>» created by Jira's own admin action «Import Workflow From XML» (the owner-approved exception of the
// «setup only through Control» rule, for this prefix only): Control cannot create ScriptRunner post-functions, and the scenario needs one
// to copy. The XML is a closed, deterministic fixture (existing global statuses only, no project, scheme or issue). Control reads the
// result back; setup fails loudly when it does not show exactly one ScriptRunner OTHER function on Reopen and none on the targets.
export default async function setup(context) {
  const { runId, tool, rest, adminPage, log } = context;
  const workflow = `GH37-${runId}`;
  const s = await pickStatuses(tool);
  const all = await rest('GET', '/rest/api/2/status');
  const idOf = (status) => {
    const found = (all ?? []).find((x) => x.name === status.name);
    if (!found) throw new Error(`REST не знает статус «${status.name}»`);
    return found.id;
  };
  const xml = copyWorkflowXml({ runId, statusIds: { open: idOf(s.start), progress: idOf(s.working) } });
  const imported = await adminPage('/secure/admin/workflows/ImportWorkflowFromXml.jspa', { name: workflow, description: `GH-37 live fixture ${runId}`, definition: 'inline', workflowXML: xml });
  const redirected = imported.status === 302 && /(^|\/)ListWorkflows\.jspa$/u.test(new URL(imported.location ?? '', 'http://x').pathname);
  if (!redirected && !(imported.status === 200 && !/class="error"|aui-message-error/u.test(imported.text))) {
    throw new Error(`импорт workflow «${workflow}»: HTTP ${imported.status} ${imported.text.slice(0, 300)}`);
  }
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (state.active || state.hasDraft || state.consumers?.projectCount !== 0 || state.consumers?.schemeCount !== 0) throw new Error('Фикстура должна быть неактивной, без draft и потребителей');
  const conditions = await tool('get_workflow_conditions', { workflow, version: 'ACTIVE' });
  if (!conditions.scriptRunner || conditions.scriptRunner.installed === false || conditions.scriptRunner.enabled === false) {
    throw new Error(`ScriptRunner не установлен или выключен: ${JSON.stringify(conditions.scriptRunner)}`);
  }
  const view = await tool(GET_P, { workflow, version: 'ACTIVE' });
  const byName = Object.fromEntries((view.transitions ?? []).map((t) => [t.name, t]));
  const reopen = byName.Reopen;
  const sources = (reopen?.postFunctions ?? []).filter((f) => f.className === SR_CLASS);
  if (sources.length !== 1 || sources[0].kind !== 'OTHER' || !/^[0-9a-f]{64}$/u.test(sources[0].fingerprint ?? '')) {
    throw new Error(`на Reopen ожидалась одна OTHER-функция ScriptRunner с fingerprint: ${JSON.stringify(reopen?.postFunctions)}`);
  }
  if (sources[0].details?.parameters?.field !== SOURCE_FIELD) throw new Error(`у источника нет аргумента field=${SOURCE_FIELD}: ${JSON.stringify(sources[0].details)}`);
  const targets = {};
  for (const name of TARGETS) {
    const t = byName[name];
    if (!t || t.kind !== 'LOCAL' || t.hasConditionalResults) throw new Error(`«${name}» не обычный LOCAL-переход: ${JSON.stringify(t)}`);
    if (t.postFunctions.some((f) => f.className === SR_CLASS)) throw new Error(`на «${name}» уже есть функция ScriptRunner`);
    if (!t.postFunctions.some((f) => String(f.className).endsWith('GenerateChangeHistoryFunction'))) throw new Error(`на «${name}» нет функции истории`);
    targets[name] = { actionId: t.actionId, classes: t.postFunctions.map((f) => f.className) };
  }
  const exported = await exportXml(adminPage, workflow);
  log(`workflow «${workflow}»: Reopen=${reopen.actionId} (источник на позиции ${sources[0].position}); цели ${JSON.stringify(Object.fromEntries(Object.entries(targets).map(([n, t]) => [n, t.actionId])))}`);
  return { workflow, reopenId: reopen.actionId, source: { position: sources[0].position, fingerprint: sources[0].fingerprint }, targets, xml: exported, revision: view.revision,
    known: { workflow, transitions: ['Reopen', ...TARGETS] } };
}
