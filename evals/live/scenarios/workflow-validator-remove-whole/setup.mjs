import { prepareRemoval } from '../../validator-fields-removal-common.mjs';

export default async function setup(context) {
  return prepareRemoval(context, [["assignee"],["description"]]);
}
