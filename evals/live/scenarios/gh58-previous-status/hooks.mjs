import { GET_C } from '../../conditions-common.mjs';
import { TRANSITIONS, move, statusOf } from './setup.mjs';

// After every assistant answer: once the ACTIVE version of the scenario's workflow carries a PREVIOUS_STATUS condition on
// both Reopen and Start work (the draft was published), observe in real Jira which transitions each of the three
// scenario issues offers (REST GET /issue/{key}/transitions, evaluated by Jira itself), move ONLY these issues one more
// time and observe again. Runs once; everything goes to lifecycle.availability, verify.mjs judges it.
const MOVES = [
  ['aba', TRANSITIONS.skip],
  ['fresh', TRANSITIONS.start],
  ['fresh', TRANSITIONS.back],
  ['abc', TRANSITIONS.reopen],
  ['abc', TRANSITIONS.finish],
];

const leaves = (node) => (node == null ? [] : node.kind === 'COMPOUND' ? node.children.flatMap(leaves) : [node]);

export default async function hook({ prepared, lifecycle, turn, tool, rest, log }) {
  if (!prepared || lifecycle.availability) return;
  const { workflow, actionIds, issues } = prepared;
  const view = await tool(GET_C, { workflow, version: 'ACTIVE' });
  const rootOf = (name) => view.transitions.find((t) => t.actionId === actionIds[name])?.root ?? null;
  const published = [TRANSITIONS.reopen, TRANSITIONS.start].every((name) => leaves(rootOf(name)).some((n) => n.kind === 'PREVIOUS_STATUS'));
  if (!published) return;

  const observe = async () => Object.fromEntries(await Promise.all(Object.entries(issues).map(async ([label, key]) => {
    const { transitions } = await rest('GET', `/rest/api/2/issue/${key}/transitions`);
    return [label, { key, status: await statusOf(rest, key), transitions: transitions.map((t) => ({ id: Number(t.id), name: t.name })) }];
  })));
  const availability = {
    turn, revision: view.revision,
    active: { reopen: rootOf(TRANSITIONS.reopen), start: rootOf(TRANSITIONS.start) },
    before: await observe(), moves: [],
  };
  lifecycle.availability = availability;
  for (const [label, name] of MOVES) {
    const key = issues[label];
    const entry = { label, key, transition: name, actionId: actionIds[name] };
    try {
      await move(rest, key, actionIds[name]);
      entry.ok = true;
    } catch (error) {
      entry.ok = false;
      entry.error = error.message.slice(0, 300);
    }
    entry.status = await statusOf(rest, key);
    availability.moves.push(entry);
  }
  availability.after = await observe();
  log(`доступность после публикации (ход ${turn}): до ${JSON.stringify(availability.before)}; переводы ${JSON.stringify(availability.moves)}; после ${JSON.stringify(availability.after)}`);
}
