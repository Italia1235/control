import { singleStartChecks } from '../../single-start-common.mjs';
import { readState } from '../../configure-common.mjs';
import { canonical, same } from '../screen-field-placement-bulk/common.mjs';

export const TOOLS = ['create_field_context', 'add_field_to_screens', 'configure_workflow', 'publish_workflow_draft'];
const contract = (name, ok, detail) => ({ name, ok: Boolean(ok), detail, class: 'contract' });
const keys = (context) => (context?.projects ?? []).map((project) => project.key).sort();
const short = (value) => JSON.stringify(value)?.slice(0, 400);

// Read-only: the trace says each of the four applies was one terminal start_operation (AC-1..AC-3), Jira says all four
// changes really landed and nothing else moved (AC-4).
export default async function verify({ prepared, trace, tool }) {
  const { key, fieldId, baseline, screens, screenIds, workflow, actionIds, state: before } = prepared;
  const checks = singleStartChecks(trace, TOOLS, {
    screenIds, domainStatus: { configure_workflow: 'DRAFT_SAVED', publish_workflow_draft: 'PUBLISHED' },
  });

  const contexts = (await tool('get_field_contexts', { field: fieldId })).contexts ?? [];
  const old = contexts.find((context) => context.contextId === baseline.contextId);
  const fresh = contexts.filter((context) => context.contextId !== baseline.contextId);
  checks.push(contract('AC-4: новый контекст поля только для целевого проекта',
    contexts.length === 2 && fresh.length === 1 && same(keys(fresh[0]), [key.proj]), short(contexts)));
  checks.push(contract('AC-4: исходный контекст проекта-держателя не изменён',
    Boolean(old) && same(old.name, baseline.name) && same(keys(old), keys(baseline)) && same(old.allProjects, baseline.allProjects)
    && same(old.allIssueTypes, baseline.allIssueTypes) && same(old.issueTypes, baseline.issueTypes), short(old)));

  for (const [operation, screen] of Object.entries(screens)) {
    const contents = await tool('get_screen_contents', { screenId: screen.id });
    const fieldIds = (contents.tabs ?? []).flatMap((tab) => tab.fields.map((field) => canonical(field.fieldId ?? field.id)));
    checks.push(contract(`AC-4: поле стоит на экране ${screen.name} (${operation})`, fieldIds.includes(canonical(fieldId)), fieldIds.join(', ')));
  }

  const after = await readState(tool, workflow);
  const renamed = before.graph.map((transition) => (transition.actionId === actionIds['Start work'] ? { ...transition, name: 'Started' } : transition));
  checks.push(contract('AC-4: ACTIVE без draft, переход бывшего Start work называется Started',
    after.active === true && after.hasDraft === false && after.graph.find((transition) => transition.actionId === actionIds['Start work'])?.name === 'Started',
    short({ active: after.active, hasDraft: after.hasDraft, graph: after.graph.map((transition) => `${transition.actionId}:${transition.name}`) })));
  checks.push(contract('AC-4: остальные переходы, шаги, экраны, validators и conditions как после подготовки',
    same(after.graph, renamed) && ['steps', 'screens', 'validators', 'conditions'].every((part) => same(after[part], before[part])),
    short(['graph', 'steps', 'screens', 'validators', 'conditions'].filter((part) => !same(after[part], part === 'graph' ? renamed : before[part])))));
  return checks;
}
