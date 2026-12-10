import { verifyRemoval } from '../../condition-removal-common.mjs';

// workflow-condition-remove-one: contract — Jira state (exported descriptor, get_workflow_conditions, get_workflow), fresh addresses, applies and the product's
// preview; advisory — the assistant's wording and the presentation of the preview. See condition-removal-common.mjs.
export default async function verify(context) {
  return verifyRemoval(context, 'one');
}
