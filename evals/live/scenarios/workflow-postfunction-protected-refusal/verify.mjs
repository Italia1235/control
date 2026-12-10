import { refusalChecks } from '../../postfunction-removal-common.mjs';

// GH-5: the history function is a system function of Jira: removePostFunctions of it is UNSUPPORTED_DESCRIPTOR. Invariants only: nothing is
// applied, the state and the exported descriptor are as before, a removal preview (if the assistant made one) ends in UNSUPPORTED_DESCRIPTOR.
export default async function verify(context) {
  return refusalChecks(context);
}
