import { verifyConditionTree } from '../../condition-tree-common.mjs';

export default async function verify(context) {
  return verifyConditionTree(context);
}
