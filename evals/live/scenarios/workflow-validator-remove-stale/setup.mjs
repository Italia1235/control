import { exportXml } from '../../comment-validators-common.mjs';
import { GET, createDelivery } from '../../validators-common.mjs';
import { validatorXml } from '../../validator-removal-common.mjs';

// Inactive test workflow whose Finish requires [assignee]; one spare existing status is kept for the outside change of hooks.mjs.
export default async function setup(context) {
  const delivery = await createDelivery(context, { seed: { Finish: ['assignee'] }, spare: 1 });
  const { workflow, actionIds } = delivery;
  const state = await context.tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (state.active || state.hasDraft) throw new Error('workflow должен быть неактивным, без draft');
  const view = await context.tool(GET, { workflow, version: 'ACTIVE' });
  const finish = view.transitions.find((t) => t.actionId === actionIds.Finish).validators;
  if (finish.length !== 1 || finish[0].conditional || finish[0].fieldIds.join() !== 'assignee') throw new Error(`Finish должен требовать только [assignee]: ${JSON.stringify(finish)}`);
  const xml = await exportXml(context.adminPage, workflow);
  return { ...delivery, revision: view.revision, xml, removedXml: validatorXml(xml, actionIds.Finish, 'assignee'),
    known: { workflow, transitions: Object.keys(actionIds), field: 'Assignee' } };
}
