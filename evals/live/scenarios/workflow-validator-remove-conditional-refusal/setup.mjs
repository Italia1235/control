import { exportXml } from '../../comment-validators-common.mjs';
import { CFG, GET, createDelivery, snapshotOf } from '../../validators-common.mjs';
import { FIELD_REQUIRED_CANNED, makeConditional, validatorXml } from '../../validator-removal-common.mjs';

// Inactive test workflow; Finish: [assignee] (unconditional, captured form) then [description] with a condition, set the way Jira's
// ScriptRunner form does it. ScriptRunner stores such a validator with FIELD_NOTES and an encoded FIELD_CONDITION, so the product
// reads it as OTHER (cannedScript FieldRequiredValidator), not as a captured conditional REQUIRED_FIELDS: that is the only way
// this stand holds a conditional "Field(s) required"; nothing is written to the descriptor by hand.
export default async function setup(context) {
  const { tool, apply, adminPage, log } = context;
  const delivery = await createDelivery(context, { seed: { Finish: ['assignee'] } });
  const { workflow, actionIds } = delivery;
  const view = await tool(GET, { workflow, version: 'ACTIVE' });
  await apply(CFG, { existing: { workflow, version: 'ACTIVE', expectedRevision: view.revision },
    transitionRules: [{ actionId: actionIds.Finish, addValidators: [{ template: 'required_fields', parameters: { fieldIds: ['description'] } }] }] });
  const { view: conditional } = await makeConditional({ adminPage, tool }, { workflow, actionId: actionIds.Finish, position: 2 });
  const finish = conditional.transitions.find((t) => t.actionId === actionIds.Finish).validators;
  const [assignee, description] = finish;
  if (finish.length !== 2 || assignee.kind !== 'REQUIRED_FIELDS' || assignee.conditional || assignee.fieldIds.join() !== 'assignee'
    || description.kind !== 'OTHER' || description.cannedScript !== FIELD_REQUIRED_CANNED || description.details?.parameters?.FIELD_REQUIRED_FIELDS !== 'description') {
    throw new Error(`Finish должен нести [assignee] без условия и Field(s) required [description] с условием: ${JSON.stringify(finish)}`);
  }
  const state = await tool('get_workflow', { workflow, version: 'ACTIVE' });
  if (state.active || state.hasDraft) throw new Error('workflow должен быть неактивным, без draft');
  const xml = await exportXml(adminPage, workflow);
  const conditionalXml = validatorXml(xml, actionIds.Finish, 'description');
  if (!/name="FIELD_CONDITION"[^>]*>\s*[^<\s]/u.test(conditionalXml)) throw new Error('в XML условного validator нет непустого FIELD_CONDITION');
  log(`Finish: assignee (позиция 1), description с условием (OTHER) (позиция 2, fingerprint ${description.fingerprint.slice(0, 8)}…)`);
  return { ...delivery, revision: conditional.revision, snapshot: snapshotOf(conditional), xml, conditionalXml, conditionalPosition: 2,
    conditionalFingerprint: description.fingerprint,
    known: { workflow, transitions: Object.keys(actionIds), field: 'Description' } };
}
