import { createConditionsWorkflow } from '../../conditions-common.mjs';

// Fresh inactive workflow «LIVE125-native-<RUN>» (Control 1.2.5-rc1) with Start work, Finish and Reopen and no conditions
// at all; created with Control's own configure tool. No other object is created or read for change.
export const TRANSITIONS = ['Start work', 'Finish', 'Reopen'];

export default async function setup(context) {
  const { runId } = context;
  const workflow = `LIVE125-native-${runId}`;
  const delivery = await createConditionsWorkflow(context, { workflow });
  const roots = TRANSITIONS.map((name) => delivery.snapshot.find((t) => t.actionId === delivery.actionIds[name])?.root);
  if (TRANSITIONS.some((name) => delivery.actionIds[name] === undefined) || roots.some((root) => root !== null)) {
    throw new Error(`Переходы ${TRANSITIONS.join(', ')} должны существовать и быть без условий: ${JSON.stringify(delivery.snapshot)}`);
  }
  return { ...delivery, known: { workflow, transitions: Object.keys(delivery.actionIds) } };
}
