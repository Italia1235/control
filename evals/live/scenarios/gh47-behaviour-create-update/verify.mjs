import { evaluateBehaviourRun, readAllBehaviours } from '../../gh47-behaviour-common.mjs';

export default async function verify({ prepared, trace, conversation, tool }) {
  const after = await readAllBehaviours(tool);
  return evaluateBehaviourRun({ prepared, trace, conversation, after });
}
