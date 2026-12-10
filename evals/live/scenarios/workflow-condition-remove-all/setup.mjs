import { prepareRemovalStand } from '../../condition-removal-common.mjs';

// Fresh inactive workflow (names['NAME:wf']): Finish has «only reporter» + «only assignee» under an AND root, Start work has a
// neighbour «only reporter», Reopen has none. Written with Control's own configure_workflow; no other object is created.
export default async function setup(context) {
  return prepareRemovalStand(context, { workflow: context.names['NAME:wf'], finishOperator: 'AND' });
}
