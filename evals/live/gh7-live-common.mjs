import {
  createFreshWorkflow,
  createSetupTracker,
  preflightNoWorkflowCollision,
  preflightResolution,
  preflightStatuses,
} from './sr-live-common.mjs';

// Shared fixture of the GH-7 live scenarios: ONE fresh inactive workflow GH7-<run>-wf on the existing global statuses
// Open / In Progress / Done, assigned to no project. Everything else a scenario creates carries the same prefix.

export const gh7Prefix = (runId) => `GH7-${runId}-`;
export const gh7WorkflowName = (runId) => `${gh7Prefix(runId)}wf`;

export async function createGh7Workflow({ runId, tool, probe, apply, adminPage }) {
  const name = gh7WorkflowName(runId);
  const statuses = await preflightStatuses(tool, ['Open', 'In Progress', 'Done']);
  const resolution = await preflightResolution(tool);
  await preflightNoWorkflowCollision(probe, name);
  const tracker = createSetupTracker();
  return createFreshWorkflow({ apply, tool, adminPage, tracker }, { name, statuses, resolution });
}

/** Every Jira screen as [{ id, name }] in listing order. */
export async function listScreens(rest) {
  const found = [];
  for (let startAt = 0; ; startAt += 100) {
    const page = await rest('GET', `/rest/api/2/screens?startAt=${startAt}&maxResults=100`);
    found.push(...page.screens.map((s) => ({ id: String(s.id), name: s.name })));
    if (startAt + page.screens.length >= page.total || page.screens.length === 0) return found;
  }
}
