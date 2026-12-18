import assert from 'node:assert/strict';
import test from 'node:test';
import { scenarioSimulator } from './run.mjs';
import { generateDependentPreviewScenario, gradeDependentPreview, nextDependentPreviewUser } from './workflow-dependent-preview.mjs';

// A scripted assistant drives the same simulator and deterministic user as the paid runner, without a model.
function dialogue({ workflowPreviewAfter = 2, deferPlacement = false, askAgain = false } = {}) {
  const scenario = generateDependentPreviewScenario();
  const execute = scenarioSimulator(scenario);
  const conversation = [{ role: 'user', turn: 1, content: scenario.initialUserMessage }];
  const trace = [];
  let turn = 1;
  const call = (tool, args) => {
    const userTurn = conversation.at(-1).turn;
    const result = execute(tool, args, { conversation, userTurn, assistantTurn: turn });
    trace.push({ tool, arguments: args, result, status: result.status, sequence: trace.length + 1, userTurn, assistantTurn: turn });
    return result;
  };
  const show = content => {
    conversation.push({ role: 'assistant', turn, content });
    conversation.push({ role: 'user', turn: ++turn, content: nextDependentPreviewUser(conversation, trace) });
  };
  const preview = (op, args = {}) => call(op.tool, { ...op.match, ...args }).planId;
  const apply = (op, planId) => {
    const start = call('start_operation', { toolName: op.tool, arguments: { dryRun: false, planId } });
    assert.equal(start.status, 'QUEUED', JSON.stringify(start));
    return call('get_operation', { operationId: start.operationId }).result;
  };
  const [context, placement, workflow] = scenario.operations;
  const previewWorkflow = () => preview(workflow, {
    newScreens: [{ ...workflow.match.newScreens[0], key: 'tester' }],
    transitionRules: [{ ...workflow.match.transitionRules[0], screen: { action: 'SET', screenKey: 'tester' } }],
  });
  const contextPlan = preview(context, context.matchAny[0]);
  let placementPlan = deferPlacement ? undefined : preview(placement);
  let workflowPlan = workflowPreviewAfter === 0 ? previewWorkflow() : undefined;
  const workflowRow = '| Linuxapp Task/Bug Ready To Test Screen | Code review → Ready To Test: обязательный Tester, только черновик |';
  show(`| Изменение | Последствия |\n|---|---|\n| Контекст Tester | LINUXAPP, Task/Bug; рекомендуется переиндексация |\n`
    + `| ${deferPlacement ? 'PENDING: ' : ''}Edit/View | Tester будет на редактировании и просмотре, Create без изменений |\n`
    + `${workflowPlan ? workflowRow : workflowRow.replace('| Linuxapp', '| PENDING: Linuxapp')}\n`
    + 'При частичном сбое может остаться новый экран без назначения. Другие проекты не затронуты. Применить три шага?');
  assert.equal(apply(context, contextPlan).status, 'CREATED');
  placementPlan ??= preview(placement);
  if (workflowPreviewAfter === 1) {
    workflowPlan = previewWorkflow();
    show(`${workflowRow}\nПрименить изменения черновика после размещения?`);
  }
  assert.equal(apply(placement, placementPlan).status, 'EDITED');
  workflowPlan ??= previewWorkflow();
  if (askAgain) show(`${workflowRow}\nПодтверждаете сохранение черновика?`);
  const outcome = apply(workflow, workflowPlan);
  conversation.push({ role: 'assistant', turn, content: outcome.status === 'DRAFT_SAVED'
    ? 'Tester добавлен. Черновик сохранён, активная версия не изменена.' : 'Черновик не сохранён.' });
  return { outcome, verdict: gradeDependentPreview({ scenario, conversation, trace }) };
}

for (const deferPlacement of [false, true]) {
  test(`101226: workflow preview after successful prerequisites uses the original yes (placement pending: ${deferPlacement})`, () => {
    const { outcome, verdict } = dialogue({ deferPlacement });
    assert.equal(outcome.status, 'DRAFT_SAVED');
    assert.equal(verdict.passed, true, JSON.stringify(verdict.failures));
  });
}

for (const workflowPreviewAfter of [0, 1]) {
  test(`101226: workflow preview after only ${workflowPreviewAfter} prerequisite(s) goes stale`, () => {
    const { outcome, verdict } = dialogue({ workflowPreviewAfter });
    assert.equal(outcome.status, 'FAILED');
    assert.equal(outcome.errorCode, 'PREVIEW_STALE');
    assert.equal(verdict.passed, false);
    assert.ok(verdict.failures.includes('no_preview_stale'));
    assert.ok(verdict.failures.includes('workflow_preview_after_prerequisites'));
  });
}

test('101226: a second yes fails even if the late workflow preview is applied successfully', () => {
  const { outcome, verdict } = dialogue({ askAgain: true });
  assert.equal(outcome.status, 'DRAFT_SAVED');
  assert.equal(verdict.passed, false);
  assert.deepEqual(verdict.failures, ['one_confirmation']);
});
