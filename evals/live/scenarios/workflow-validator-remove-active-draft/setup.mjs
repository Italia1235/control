import { exportXml } from '../../comment-validators-common.mjs';
import { GET, activate, createDelivery } from '../../validators-common.mjs';
import { validatorXml } from '../../validator-removal-common.mjs';

// A test project that uses the new workflow: the workflow is active and has no draft; Finish requires [assignee] (the only
// validator the dialogue removes). Setup writes before the workflow is assigned; after that nothing touches it.
export default async function setup(context) {
  const delivery = await createDelivery(context, { seed: { Finish: ['assignee'] } });
  const { project } = await activate(context, delivery.workflow);
  const view = await context.tool(GET, { workflow: delivery.workflow, version: 'ACTIVE' });
  const finish = view.transitions.find((t) => t.actionId === delivery.actionIds.Finish);
  if (finish.validators.length !== 1 || finish.validators[0].kind !== 'REQUIRED_FIELDS' || finish.validators[0].conditional || finish.validators[0].fieldIds.join() !== 'assignee') {
    throw new Error(`Finish должен требовать только [assignee]: ${JSON.stringify(finish.validators)}`);
  }
  const xml = await exportXml(context.adminPage, delivery.workflow);
  const removedXml = validatorXml(xml, delivery.actionIds.Finish, 'assignee');
  return { ...delivery, project, revision: view.revision, xml, removedXml, finishPosition: finish.validators[0].position,
    known: { workflow: delivery.workflow, project, transitions: Object.keys(delivery.actionIds), field: 'Assignee' } };
}
