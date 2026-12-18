import {
  activateInFreshProject,
  createFreshIssue,
  createFreshWorkflow,
  observeEditability,
  pickStatuses,
} from '../../step-properties-common.mjs';
import { defaultResolution } from '../../setup-helpers.mjs';

// Creates two fresh active workflows GH59-<RUN>-A and GH59-<RUN>-B sharing the same existing statuses,
// assigns each to its own fresh project, and creates one fresh issue in the initial status of each project.
export const requiredTools = ['get_resolutions', 'configure_workflow', 'get_workflow'];

export default async function setup(context) {
  const { names, runId, tool, rest, log } = context;
  const statuses = await pickStatuses(tool);
  const resolution = await defaultResolution(tool);

  const wfA = await createFreshWorkflow(context, { name: `GH59-${runId}-A`, statuses, resolution });
  const wfB = await createFreshWorkflow(context, { name: `GH59-${runId}-B`, statuses, resolution });

  const projA = await activateInFreshProject(context, {
    workflow: wfA.workflow,
    projectKey: names['KEY:projA'],
    projectName: `GH59-${runId} A`,
  });
  const projB = await activateInFreshProject(context, {
    workflow: wfB.workflow,
    projectKey: names['KEY:projB'],
    projectName: `GH59-${runId} B`,
  });

  const issueA = await createFreshIssue(rest, { projectKey: projA.projectKey, summary: `GH59-${runId} editable probe A` });
  const issueB = await createFreshIssue(rest, { projectKey: projB.projectKey, summary: `GH59-${runId} editable probe B` });

  const initialEditA = await observeEditability(rest, issueA.key);
  const initialEditB = await observeEditability(rest, issueB.key);
  if (!initialEditA.editable || !initialEditB.editable) {
    throw new Error(`Исходные задачи должны быть редактируемы: A=${JSON.stringify(initialEditA)}, B=${JSON.stringify(initialEditB)}`);
  }
  log(`задачи ${issueA.key} и ${issueB.key} созданы в статусе ${wfA.statusName} (${wfA.statusId}), обе редактируемы`);

  return {
    workflowA: wfA.workflow,
    workflowB: wfB.workflow,
    stepIdA: wfA.stepId,
    stepIdB: wfB.stepId,
    statusId: wfA.statusId,
    statusName: wfA.statusName,
    projectA: projA.projectKey,
    projectNameA: projA.projectName,
    projectB: projB.projectKey,
    projectNameB: projB.projectName,
    issueA: issueA.key,
    issueB: issueB.key,
    propertiesSnapshotA: wfA.propertiesSnapshot,
    propertiesSnapshotB: wfB.propertiesSnapshot,
    known: {
      workflowA: wfA.workflow,
      workflowB: wfB.workflow,
      projectA: projA.projectKey,
      projectB: projB.projectKey,
      statusName: wfA.statusName,
    },
  };
}
