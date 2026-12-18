package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.issue.customfields.CustomFieldType;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.workflow.api.dto.TransitionDefinition;
import ru.rasulov.workflow.api.dto.configure.*;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationNativeTest.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationFixture.RM;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationFixture.removalWorld;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationFixture.version;

/** Observable composite-planner contracts; all descriptors are parsed and round-tripped by Jira. */
public class WorkflowConfigurationPlannerTest {
    private static TransitionRule group(int id) {
        return new TransitionRule(null,id,null,null,null,null, null,null,new Conditions("AND",List.of(new Condition("group",new Parameters(null,"admins",null,null, null, null, null)))),null);
    }
    private static TransitionRule screen(int id,String target) {
        return new TransitionRule(null,id,new ScreenChoice("SET",target,null,null),null,null,null, null,null,null,null);
    }
    private static void failedWithoutWrites(WorkflowConfigurationFixture f,ConfigureWorkflowRequest request,String code) {
        ConfigureWorkflowResponse result=f.preview(request);
        assertEquals(result.getMessage(),code,result.getErrorCode());assertNull(result.getPlanId());assertTrue(f.nativeCalls.isEmpty());
    }
    private static ActionDescriptor action(WorkflowDescriptor descriptor,int id){return DescriptorFacts.locate(descriptor).get(id).action();}
    private static WorkflowConfigurationPlan plan(WorkflowConfigurationFixture f,ConfigureWorkflowRequest request){return f.planner.plan(request,f.journalFixture.currentActor.get());}

    @Test public void createPreviewIncludesUnconfiguredLocalGlobalAndInitialActionsAndSupportsUnrestrictedLocalKeys() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            String transitionKey="переход / "+"длинный".repeat(12),screenKey="экран / "+"ключ".repeat(30);
            WorkflowDefinition graph=new WorkflowDefinition("Preview","description",f.createGraph("Preview").getStatuses(),"Open",List.of(
                    new TransitionDefinition(transitionKey,"Start","Open",false,"In Progress",null,null),
                    new TransitionDefinition("back","Back",null,true,"Open",null,null)));
            ConfigureWorkflowRequest request=new ConfigureWorkflowRequest(true,graph,null,List.of(new NewScreen(screenKey,"Form",null,List.of())),List.of(
                    new TransitionRule(transitionKey,null,new ScreenChoice("SET",null,null,screenKey),null,null,null, null,null,null,null)),null);
            ConfigureWorkflowResponse preview=f.preview(request);assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());assertNotNull(preview.getPlanId());
            assertEquals(3,preview.getTransitions().size());
            assertTrue(preview.getTransitions().stream().anyMatch(t->"GLOBAL".equals(t.get("kind")) && "back".equals(t.get("transitionKey"))));
            assertTrue(preview.getTransitions().stream().anyMatch(t->"INITIAL".equals(t.get("kind"))));
            assertTrue(preview.getTransitions().stream().anyMatch(t->transitionKey.equals(t.get("transitionKey")) && screenKey.equals(t.get("screenKey"))));
            assertEquals("CREATED",f.apply(preview).getStatus());assertEquals(1,f.screenStore.size());
        }
    }
    @Test public void existingNameReturnsCanonicalExistsAndDescriptionWarningButRulesNeverSilentlyConfigureIt() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Canonical",false);
            WorkflowDefinition base=f.createGraph(" canonical ");
            WorkflowDefinition graph=new WorkflowDefinition(base.getName(),"different",base.getStatuses(),base.getInitialStatus(),base.getTransitions());
            ConfigureWorkflowResponse exists=f.preview(new ConfigureWorkflowRequest(true,graph,null,null,null,null));
            assertEquals(exists.getMessage(),"EXISTS",exists.getStatus());assertEquals("Canonical",exists.getWorkflow());assertNull(exists.getPlanId());
            assertTrue(exists.getWarnings().stream().anyMatch(w->w.contains("description") && w.contains("unchanged")));
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,graph,null,null,List.of(new TransitionRule("start",null,null,null,null,null, null,List.of(),null,null)),null),"NAME_CONFLICT");
        }
    }
    @Test public void omittedAndEmptyRuleArraysAreUnchangedWithoutRepairingUnrelatedBrokenCommentScreens() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ValidatorFixtures.commentWorkflow(),false);
            String original=DescriptorFacts.definition(f.main.get("Existing"));
            for(List<TransitionRule> rules:Arrays.asList(null,List.<TransitionRule>of(),List.of(new TransitionRule(null,13,new ScreenChoice("KEEP",null,null,null),null,null,null, null,List.of(),new Conditions("AND",List.of()),null)))) {
                ConfigureWorkflowResponse result=f.preview(f.existing("Existing","ACTIVE",rules));assertEquals(result.getMessage(),"UNCHANGED",result.getStatus());assertNull(result.getPlanId());
            }
            assertEquals(original,DescriptorFacts.definition(f.main.get("Existing")));assertTrue(f.nativeCalls.isEmpty());
        }
    }
    @Test public void versionPolicyRejectsActiveWithDraftAndMissingExplicitDraft() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",true);
            failedWithoutWrites(f,f.existing("Existing","DRAFT",List.of(fields(11,"description"))),"VERSION_CONFLICT");
            f.drafts.put("Existing",WorkflowConfigurationFixture.copy(f.main.get("Existing")));
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(fields(11,"description"))),"DRAFT_EXISTS");
        }
    }
    @Test public void requiredFieldsUnionAndConditionalCoverageNeverRewriteExistingValidators() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ValidatorFixtures.workflow(),false);
            ConfigureWorkflowResponse covered=f.preview(f.existing("Existing","ACTIVE",List.of(fields(23,"description","assignee"))));
            assertEquals("UNCHANGED",covered.getStatus());assertNull(covered.getPlanId());
            String before=DescriptorFacts.xml(ValidatorFixtures.validators(action(f.main.get("Existing"),22)).get(0));
            ConfigureWorkflowResponse result=f.apply(f.preview(f.existing("Existing","ACTIVE",List.of(fields(22,"assignee","description"),fields(24,"assignee")))));
            assertEquals(result.getMessage(),"UPDATED_INACTIVE",result.getStatus());
            assertEquals(before,DescriptorFacts.xml(ValidatorFixtures.validators(action(f.main.get("Existing"),22)).get(0)));
            assertEquals(3,ValidatorFixtures.validators(action(f.main.get("Existing"),22)).size());
            assertEquals(List.of("description"),RequiredFieldsDescriptor.scan(action(f.main.get("Existing"),22)).get(2).fieldIds());
            assertEquals(2,ValidatorFixtures.validators(action(f.main.get("Existing"),24)).size());
            assertFalse(RequiredFieldsDescriptor.scan(action(f.main.get("Existing"),24)).get(1).conditional());
        }
    }
    @Test public void requestedUnrecognizedTemplatesRefuseTheWholePlan() {
        for(boolean comment:List.of(false,true))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",comment?ValidatorFixtures.commentWorkflow():ValidatorFixtures.workflow(),false);
            TransitionRule rule=comment?new TransitionRule(null,19,null,null,null,null, null,List.of(new Validator("comment_required",null)),null,null):fields(25,"description");
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(rule)),"UNSUPPORTED_DESCRIPTOR");
        }
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ConditionFixtures.workflow(),false);
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(group(18))),"UNSUPPORTED_DESCRIPTOR");
        }
    }
    @Test public void conditionsRejectOrAndUnknownRootsButAppendAfterPreservedNestedBranches() {
        for(String root:List.of("OR","XOR"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ConditionFixtures.workflow(),false);
            f.mutateWorkflowSource("Existing",descriptor->action(descriptor,15).getRestriction().getConditionsDescriptor().setType(root));
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(group(15))),"UNSUPPORTED_DESCRIPTOR");
        }
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            WorkflowDescriptor descriptor=ConditionFixtures.workflow();ActionDescriptor target=action(descriptor,14);
            ConditionsDescriptor nested=(ConditionsDescriptor)target.getRestriction().getConditionsDescriptor().getConditions().get(1);
            // A matching condition inside OR must not count as an unconditional direct child.
            ((com.opensymphony.workflow.loader.ConditionDescriptor)nested.getConditions().get(0)).getArgs().put("group","admins");
            String preserved=DescriptorFacts.xml(nested);f.putWorkflow("Existing",descriptor,false);
            ConfigureWorkflowResponse saved=f.apply(f.preview(f.existing("Existing","ACTIVE",List.of(group(14)))));assertEquals(saved.getMessage(),"UPDATED_INACTIVE",saved.getStatus());
            ConditionsDescriptor root=action(f.main.get("Existing"),14).getRestriction().getConditionsDescriptor();
            assertEquals(3,root.getConditions().size());assertEquals(preserved,DescriptorFacts.xml((ConditionsDescriptor)root.getConditions().get(1)));
            assertEquals(ConditionDescriptors.Outcome.UNCHANGED,ConditionDescriptors.check(action(f.main.get("Existing"),14),ConditionDescriptors.Candidate.group("ADMINS")).outcome());
        }
    }
    @Test public void initialAcceptsRulesCommonOnlyAcceptsScreensAndDuplicateIdsRefuseBoth() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ConditionFixtures.workflow(),false);f.screen(77,"Form",List.of());
            ConfigureWorkflowResponse initial=f.apply(f.preview(f.existing("Existing","ACTIVE",List.of(group(1)))));assertEquals(initial.getMessage(),"UPDATED_INACTIVE",initial.getStatus());
            failedWithoutWritesAfterPreviousApply(f,f.existing("Existing","ACTIVE",List.of(screen(1,"77"))),"UNSUPPORTED_DESCRIPTOR");
            failedWithoutWritesAfterPreviousApply(f,f.existing("Existing","ACTIVE",List.of(group(41))),"UNSUPPORTED_DESCRIPTOR");
            ConfigureWorkflowResponse common=f.preview(f.existing("Existing","ACTIVE",List.of(screen(41,"77"))));assertNotNull(common.getMessage(),common.getPlanId());
            assertEquals(List.of(2),common.getTransitions().get(0).get("usingSteps"));assertTrue(common.getDiff().stream().anyMatch(d->d.contains("used by steps [2]")));
            assertEquals("UPDATED_INACTIVE",f.apply(common).getStatus());
        }
        for(boolean screen:List.of(false,true))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ConditionFixtures.workflow(),false);
            f.mutateWorkflowSource("Existing",descriptor->action(descriptor,13).setId(31));f.screen(77,"Form",List.of());
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(screen?screen(31,"77"):group(31))),"UNSUPPORTED_DESCRIPTOR");
        }
    }
    private static void failedWithoutWritesAfterPreviousApply(WorkflowConfigurationFixture f,ConfigureWorkflowRequest request,String code) {
        int calls=f.nativeCalls.size();ConfigureWorkflowResponse result=f.preview(request);assertEquals(code,result.getErrorCode());assertNull(result.getPlanId());assertEquals(calls,f.nativeCalls.size());
    }
    @Test public void screenChecksAreLimitedToChangedTransitionsAndReportExistingRestrictions() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ValidatorFixtures.commentWorkflow(),false);f.screen(77,"Empty",List.of());
            ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(screen(21,"77"))));assertNotNull(preview.getMessage(),preview.getPlanId());
            assertTrue(preview.getWarnings().stream().anyMatch(w->w.contains("assignee") && w.contains("absent")));
            assertEquals(2,((List<?>)preview.getTransitions().get(0).get("validators")).size());
            assertEquals("UPDATED_INACTIVE",f.apply(preview).getStatus());assertTrue(CommentRequiredDescriptor.screenUsable(action(f.main.get("Existing"),21),f.screens));
            assertFalse("Unrelated missing-screen validator is not repaired",CommentRequiredDescriptor.hasScreenView(action(f.main.get("Existing"),13)));
        }
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ValidatorFixtures.commentWorkflow(),false);
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(group(13))),"TRANSITION_SCREEN_MISSING");
        }
    }
    @Test public void screenValidationRejectsAmbiguousNamesUnusedAndDuplicateKeysAndDuplicateFields() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",false);f.screen(71,"Same",List.of());f.screen(72,"Same",List.of());
            failedWithoutWrites(f,f.existing("Existing","ACTIVE",List.of(new TransitionRule(null,11,new ScreenChoice("SET",null,"Same",null),null,null,null, null,null,null,null))),"AMBIGUOUS_SCREEN");
            ConfigureWorkflowRequest base=combined(f,"Invalid");
            for(List<NewScreen> screens:List.of(List.of(base.newScreens().get(0),new NewScreen("unused","Unused",null,List.of())),List.of(base.newScreens().get(0),base.newScreens().get(0)),List.of(new NewScreen("form","Form",null,List.of("description","description")))))
                failedWithoutWrites(f,new ConfigureWorkflowRequest(true,base.create(),null,screens,base.transitionRules(),null),"VALIDATION_ERROR");
        }
    }
    @Test public void screenNameOccupancyAndUnrelatedCatalogChangesDoNotInvalidateAPlan() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest request=combined(f,"Independent");WorkflowConfigurationPlan before=plan(f,request);ConfigureWorkflowResponse preview=f.preview(request);
            f.screen(99,"Workflow form",List.of("description"));f.status("999","Unrelated","done");f.orderable("unused","Unused");
            when(f.groups.getUsersInGroupCount(f.groups.getGroup("admins"))).thenReturn(8);
            WorkflowConfigurationPlan after=plan(f,request);assertEquals(before.fingerprint,after.fingerprint);
            assertTrue(after.response.getWarnings().stream().anyMatch(w->w.contains("separate new screen")));
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"CREATED",result.getStatus());assertEquals(2,f.screenStore.size());
        }
    }
    @Test public void createTemplateIsFingerprintDependencyButItsDraftIsNot() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest request=combined(f,"Template");WorkflowConfigurationPlan original=plan(f,request);
            f.drafts.put(JiraWorkflow.DEFAULT_WORKFLOW_NAME,WorkflowConfigurationFixture.copy(f.main.get(JiraWorkflow.DEFAULT_WORKFLOW_NAME)));
            assertEquals(original.fingerprint,plan(f,request).fingerprint);
            ConfigureWorkflowResponse preview=f.preview(request);f.main.get(JiraWorkflow.DEFAULT_WORKFLOW_NAME).getMetaAttributes().put("external","changed");
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
        }
    }
    @Test public void draftPreviewNeverMutatesTheNativeDescriptorReturnedByTheManager() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",true);WorkflowDescriptor nativeDraft=WorkflowConfigurationFixture.copy(f.main.get("Existing"));f.drafts.put("Existing",nativeDraft);
            JiraWorkflow main=mock(JiraWorkflow.class),draft=mock(JiraWorkflow.class);
            when(main.getName()).thenReturn("Existing");when(main.getDescriptor()).thenReturn(f.main.get("Existing"));
            when(draft.getName()).thenReturn("Existing");when(draft.getDescriptor()).thenReturn(nativeDraft);
            String revision=f.revision("Existing"),before=DescriptorFacts.definition(nativeDraft);
            when(f.inspector.snapshot("Existing")).thenReturn(new WorkflowInspector.Snapshot("Existing",main,draft,true,false,revision));
            ConfigureWorkflowResponse result=f.preview(f.existing("Existing","DRAFT",List.of(fields(11,"description"))));
            assertEquals(result.getMessage(),"WOULD_CHANGE",result.getStatus());assertNotNull(result.getPlanId());
            assertEquals(before,DescriptorFacts.definition(nativeDraft));assertTrue(f.nativeCalls.isEmpty());
        }
    }
    @Test @SuppressWarnings("unchecked") public void rulesPreserveConditionalResultsJoinsAndSplitsWithoutTreatingThemAsStructuralEdits() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            WorkflowDescriptor descriptor=ConditionFixtures.workflow();
            com.opensymphony.workflow.loader.DescriptorFactory factory=com.opensymphony.workflow.loader.DescriptorFactory.getFactory();
            com.opensymphony.workflow.loader.ConditionalResultDescriptor conditional=factory.createConditionalResultDescriptor();
            conditional.setStep(3);conditional.setOldStatus("Not Done");conditional.setStatus("Done");conditional.setParent(action(descriptor,10));
            ConditionsDescriptor conditions=factory.createConditionsDescriptor();conditions.setType("AND");conditions.setParent(conditional);
            com.opensymphony.workflow.loader.ConditionDescriptor permission=factory.createConditionDescriptor();permission.setType("class");permission.setParent(conditions);
            permission.getArgs().put("class.name","com.atlassian.jira.workflow.condition.PermissionCondition");permission.getArgs().put("permission","RESOLVE_ISSUES");
            conditions.getConditions().add(permission);conditional.getConditions().add(conditions);action(descriptor,10).getConditionalResults().add(conditional);
            com.opensymphony.workflow.loader.SplitDescriptor split=factory.createSplitDescriptor();split.setId(5);split.setParent(descriptor);
            com.opensymphony.workflow.loader.ResultDescriptor branch=factory.createResultDescriptor();branch.setStep(1);branch.setOldStatus("Not Done");branch.setStatus("Done");branch.setParent(split);split.getResults().add(branch);descriptor.getSplits().add(split);
            com.opensymphony.workflow.loader.ResultDescriptor intoSplit=factory.createResultDescriptor();intoSplit.setSplit(5);intoSplit.setOldStatus("Not Done");intoSplit.setParent(action(descriptor,13));action(descriptor,13).setUnconditionalResult(intoSplit);
            com.opensymphony.workflow.loader.JoinDescriptor join=factory.createJoinDescriptor();join.setId(6);join.setParent(descriptor);
            ConditionsDescriptor joinConditions=factory.createConditionsDescriptor();joinConditions.setType("AND");joinConditions.setParent(join);
            com.opensymphony.workflow.loader.ConditionDescriptor joinPermission=factory.createConditionDescriptor();joinPermission.setType("class");joinPermission.setParent(joinConditions);
            joinPermission.getArgs().put("class.name","com.atlassian.jira.workflow.condition.PermissionCondition");joinPermission.getArgs().put("permission","RESOLVE_ISSUES");
            joinConditions.getConditions().add(joinPermission);join.getConditions().add(joinConditions);
            com.opensymphony.workflow.loader.ResultDescriptor joined=factory.createResultDescriptor();joined.setStep(1);joined.setOldStatus("Not Done");joined.setStatus("Done");joined.setParent(join);join.setResult(joined);descriptor.getJoins().add(join);
            com.opensymphony.workflow.loader.ResultDescriptor intoJoin=factory.createResultDescriptor();intoJoin.setJoin(6);intoJoin.setOldStatus("Not Done");intoJoin.setParent(action(descriptor,12));action(descriptor,12).setUnconditionalResult(intoJoin);
            f.putWorkflow("Existing",descriptor,false);
            String conditionalBefore=DescriptorFacts.xml(DescriptorFacts.conditionalResults(action(f.main.get("Existing"),10)).get(0));
            String joinBefore=DescriptorFacts.xml((com.opensymphony.workflow.loader.JoinDescriptor)f.main.get("Existing").getJoins().get(0));
            String splitBefore=DescriptorFacts.xml((com.opensymphony.workflow.loader.SplitDescriptor)f.main.get("Existing").getSplits().get(0));
            ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(group(10),group(12),group(13))));assertNotNull(preview.getMessage(),preview.getPlanId());
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"UPDATED_INACTIVE",result.getStatus());
            WorkflowDescriptor saved=f.main.get("Existing");
            assertEquals(conditionalBefore,DescriptorFacts.xml(DescriptorFacts.conditionalResults(action(saved,10)).get(0)));
            assertEquals(joinBefore,DescriptorFacts.xml((com.opensymphony.workflow.loader.JoinDescriptor)saved.getJoins().get(0)));
            assertEquals(splitBefore,DescriptorFacts.xml((com.opensymphony.workflow.loader.SplitDescriptor)saved.getSplits().get(0)));
            assertEquals(6,action(saved,12).getUnconditionalResult().getJoin());assertEquals(5,action(saved,13).getUnconditionalResult().getSplit());
            for(int id:List.of(10,12,13))assertEquals(ConditionDescriptors.Outcome.UNCHANGED,ConditionDescriptors.check(action(saved,id),ConditionDescriptors.Candidate.group("admins")).outcome());
        }
    }
    @Test public void equivalentRequestedRulesNormalizeOnceAndRemainUnchangedAfterNativeSave() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest base=combined(f,"Idempotent");TransitionRule original=base.transitionRules().get(0);
            List<Validator> validators=new ArrayList<>(original.addValidators());validators.addAll(original.addValidators());
            List<Condition> conditions=new ArrayList<>(original.addConditions().rules());conditions.addAll(original.addConditions().rules());
            TransitionRule repeated=new TransitionRule("start",null,original.screen(),null,null,null, null,validators,new Conditions("AND",conditions),null);
            ConfigureWorkflowResponse saved=f.apply(f.preview(new ConfigureWorkflowRequest(true,base.create(),null,base.newScreens(),List.of(repeated),null)));
            assertEquals(saved.getMessage(),"CREATED",saved.getStatus());ActionDescriptor action=action(f.main.get("Idempotent"),11);
            assertEquals(2,RequiredFieldsDescriptor.scan(action).size());assertEquals(2,action.getRestriction().getConditionsDescriptor().getConditions().size());
            String before=DescriptorFacts.definition(f.main.get("Idempotent"));int calls=f.nativeCalls.size();
            ConfigureWorkflowResponse unchanged=f.preview(f.existing("Idempotent","ACTIVE",List.of(new TransitionRule(null,11,null,null,null,null, null,validators,new Conditions("AND",conditions),null))));
            assertEquals(unchanged.getMessage(),"UNCHANGED",unchanged.getStatus());assertNull(unchanged.getPlanId());assertEquals(calls,f.nativeCalls.size());assertEquals(before,DescriptorFacts.definition(f.main.get("Idempotent")));
            TransitionRule inverted=new TransitionRule(null,11,null,null,null,null, null,null,new Conditions("AND",List.of(new Condition("project_role",new Parameters(null,null,List.of("10000"),true, null, null, null)))),null);
            String oldCondition=DescriptorFacts.xml((ConditionsDescriptor)action.getRestriction().getConditionsDescriptor());
            ConfigureWorkflowResponse changed=f.apply(f.preview(f.existing("Idempotent","ACTIVE",List.of(inverted))));assertEquals(changed.getMessage(),"UPDATED_INACTIVE",changed.getStatus());
            ConditionsDescriptor root=action(f.main.get("Idempotent"),11).getRestriction().getConditionsDescriptor();assertEquals(3,root.getConditions().size());
            root.getConditions().remove(2);assertEquals(oldCondition,DescriptorFacts.xml(root));
        }
    }

    @Test public void nativeIssueUserConditionsSaveAndReadBackWithoutScriptRunnerAndAreIdempotent() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            when(f.gate.conditionStatus()).thenReturn(new ScriptRunnerStatus(false,false,null,false,"Not installed"));
            Parameters empty=new Parameters(null,null,null,null, null, null, null);
            Conditions requested=new Conditions("AND",List.of(new Condition("only_reporter",empty),new Condition("only_assignee",empty)));
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,f.createGraph("Issue users"),
                    null,null,List.of(new TransitionRule("start",null,null,null,null,null, null,null,requested,null)),null));
            assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());
            assertTrue(preview.getDiff().contains("ADD_CONDITION: 11 only_reporter"));
            assertTrue(preview.getDiff().contains("ADD_CONDITION: 11 only_assignee"));
            ConfigureWorkflowResponse saved=f.apply(preview);
            assertEquals(saved.getMessage(),"CREATED",saved.getStatus());

            ActionDescriptor action=action(f.main.get("Issue users"),11);
            ConditionNode root=ConditionDescriptors.read(action,id->null);
            assertEquals("AND",root.getOperator());
            assertEquals(List.of("ONLY_REPORTER","ONLY_ASSIGNEE"),root.getChildren().stream().map(ConditionNode::getKind).toList());
            List<?> conditions=action.getRestriction().getConditionsDescriptor().getConditions();
            assertEquals(List.of(
                    Map.of("class.name","com.atlassian.jira.workflow.condition.AllowOnlyReporter"),
                    Map.of("class.name","com.atlassian.jira.workflow.condition.AllowOnlyAssignee")),
                    conditions.stream().map(c->((ConditionDescriptor)c).getArgs()).toList());
            TransitionRule repeat=new TransitionRule(null,11,null,null,null,null, null,null,requested,null);
            ConfigureWorkflowResponse unchanged=f.preview(f.existing("Issue users","ACTIVE",List.of(repeat)));
            assertEquals(unchanged.getMessage(),"UNCHANGED",unchanged.getStatus());
            assertNull(unchanged.getPlanId());

            f.mutateWorkflowSource("Issue users",descriptor->{
                Object first=action(descriptor,11).getRestriction().getConditionsDescriptor().getConditions().get(0);
                ((ConditionDescriptor)first).getArgs().put("unexpected","value");
            });
            failedWithoutWritesAfterPreviousApply(f,f.existing("Issue users","ACTIVE",List.of(repeat)),"UNSUPPORTED_DESCRIPTOR");
        }
    }

    @Test public void hideAndScriptRunnerUserConditionsSurviveSaveAndReadBackWithTheirNativeArguments() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            for(String key:List.of("JIRAUSER10000","alice")) {
                ApplicationUser user=mock(ApplicationUser.class);
                when(user.getKey()).thenReturn(key);
                when(f.users.getUserByKey(key)).thenReturn(user);
            }
            String fieldId="customfield_10100";
            CustomField field=mock(CustomField.class);
            CustomFieldType<?,?> type=mock(CustomFieldType.class);
            when(type.getKey()).thenReturn("com.atlassian.servicedesk:sd-request-participants");
            when(field.getCustomFieldType()).thenReturn(type);
            when(field.getId()).thenReturn(fieldId);
            when(f.fields.getField(fieldId)).thenReturn(field);
            List<String> keys=List.of("JIRAUSER10000","alice"),fields=List.of("assignee",fieldId);
            Condition hide=new Condition("hide_transition",new Parameters(null,null,null,null,null, null, null));
            Condition users=new Condition("users",new Parameters(null,null,null,true,keys, null, null));
            Condition userFields=new Condition("user_in_fields",new Parameters(fields,null,null,false,null, null, null));
            Conditions rules=new Conditions("AND",List.of(hide,users,userFields));
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,f.createGraph("User conditions"),
                    null,null,List.of(new TransitionRule("start",null,null,null,null,null, null,null,rules,null)),null));
            assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());
            assertTrue(preview.getDiff().contains("ADD_CONDITION: 11 hide_transition"));
            ConfigureWorkflowResponse saved=f.apply(preview);
            assertEquals(saved.getMessage(),"CREATED",saved.getStatus());
            ActionDescriptor action=action(f.main.get("User conditions"),11);
            List<ConditionNode> nodes=ConditionDescriptors.read(action,id->null).getChildren();
            assertEquals(List.of("HIDE_TRANSITION","USERS","USER_IN_FIELDS"),nodes.stream().map(ConditionNode::getKind).toList());
            assertEquals(keys,nodes.get(1).getUserKeys());assertEquals(Boolean.TRUE,nodes.get(1).getInverted());
            assertEquals(fields,nodes.get(2).getFieldIds());assertEquals(Boolean.FALSE,nodes.get(2).getInverted());
            List<?> stored=action.getRestriction().getConditionsDescriptor().getConditions();
            assertEquals(Map.of("class.name","com.atlassian.jira.workflow.condition.AlwaysFalseCondition"),
                    ((ConditionDescriptor)stored.get(0)).getArgs());
            Map<?,?> usersArgs=((ConditionDescriptor)stored.get(1)).getArgs();
            assertEquals("com.onresolve.scriptrunner.canned.jira.workflow.conditions.UserCondition",usersArgs.get("canned-script"));
            assertEquals("JIRAUSER10000|||alice",usersArgs.get("FIELD_USER_IDS"));
            assertEquals("on",usersArgs.get("FIELD_INVERT_CONDITION"));
            Map<?,?> fieldsArgs=((ConditionDescriptor)stored.get(2)).getArgs();
            assertEquals("com.onresolve.scriptrunner.canned.jira.workflow.conditions.UserInFieldCondition",fieldsArgs.get("canned-script"));
            assertEquals("assignee|||customfield_10100",fieldsArgs.get("FIELD_USER_IN_FIELDS"));
            assertEquals("",fieldsArgs.get("FIELD_USERS_NOT_IN"));

            Condition reordered=new Condition("users",new Parameters(null,null,null,true,List.of("alice","JIRAUSER10000"), null, null));
            TransitionRule repeat=new TransitionRule(null,11,null,null,null,null, null,null,new Conditions("AND",List.of(hide,reordered,userFields)),null);
            ConfigureWorkflowResponse unchanged=f.preview(f.existing("User conditions","ACTIVE",List.of(repeat)));
            assertEquals(unchanged.getMessage(),"UNCHANGED",unchanged.getStatus());
        }
    }

    @Test public void previewWarnsAboutAnonymousAccessOnlyForInvertedUserConditions() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ApplicationUser user=mock(ApplicationUser.class);
            when(user.getKey()).thenReturn("alice");
            when(f.users.getUserByKey("alice")).thenReturn(user);
            for(String template:List.of("users","user_in_fields")) {
                for(boolean invert:List.of(false,true)) {
                    Parameters params="users".equals(template)
                            ? new Parameters(null,null,null,invert,List.of("alice"), null, null)
                            : new Parameters(List.of("assignee"),null,null,invert,null, null, null);
                    Conditions rules=new Conditions("AND",List.of(new Condition(template,params)));
                    ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,f.createGraph("Anonymous access"),
                            null,null,List.of(new TransitionRule("start",null,null,null,null,null, null,null,rules,null)),null));
                    assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());
                    List<String> warnings=preview.getWarnings().stream().filter(w->w.contains("anonymous users")).toList();
                    assertEquals(template,warnings.size(),invert?1:0);
                    if(invert) {
                        String warning=warnings.get(0);
                        assertTrue(warning,warning.contains("Start") && warning.contains(template)
                                && warning.contains("if Jira permissions otherwise allow"));
                    }
                }
            }
        }
    }

    @Test public void hideDoesNotRequireScriptRunnerButCannotBeAddedToCreate() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            when(f.gate.conditionStatus()).thenReturn(new ScriptRunnerStatus(false,false,null,false,"Not installed"));
            String name="Native hide";
            f.putWorkflow(name,ConditionFixtures.workflow(),false);
            Conditions hide=new Conditions("AND",List.of(new Condition("hide_transition",new Parameters(null,null,null,null,null, null, null))));
            failedWithoutWrites(f,f.existing(name,"ACTIVE",List.of(new TransitionRule(null,1,null,null,null,null, null,null,hide,null))),"UNSUPPORTED_DESCRIPTOR");
            ConfigureWorkflowResponse result=f.apply(f.preview(f.existing(name,"ACTIVE",List.of(new TransitionRule(null,13,null,null,null,null, null,null,hide,null)))));
            assertEquals(result.getMessage(),"UPDATED_INACTIVE",result.getStatus());
        }
    }
    @Test public void ownDuplicateScreenDoesNotInvalidateAnExistingScreenNameLookupOrModifyTheExistingScreen() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            WorkflowDefinition graph=new WorkflowDefinition("Existing","",f.createGraph("Existing").getStatuses(),"Open",List.of(
                    new TransitionDefinition("start","Start","Open",false,"In Progress",null,null),
                    new TransitionDefinition("back","Back",null,true,"Open",null,null)));
            WorkflowConfigurationPlan source=plan(f,new ConfigureWorkflowRequest(true,graph,null,null,null,null));assertNotNull(source.response.getMessage(),source.fingerprint);f.putWorkflow("Existing",source.descriptor,false);
            f.screen(77,"Form",List.of("description"));Object before=WorkflowConfigurationPlanner.screenFacts(f.screenStore.get(77L));
            ConfigureWorkflowRequest existing=f.existing("Existing","ACTIVE",List.of(
                    new TransitionRule(null,11,new ScreenChoice("SET",null,"Form",null),null,null,null, null,null,null,null),
                    new TransitionRule(null,21,new ScreenChoice("SET",null,null,"new"),null,null,null, null,null,null,null)));
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,null,existing.existing(),List.of(new NewScreen("new","Form",null,List.of("assignee"))),existing.transitionRules(),null));
            assertNotNull(preview.getMessage(),preview.getPlanId());assertTrue(preview.getWarnings().stream().anyMatch(w->w.contains("separate new screen")));
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"UPDATED_INACTIVE",result.getStatus());assertEquals(2,f.screenStore.size());
            assertEquals(before,WorkflowConfigurationPlanner.screenFacts(f.screenStore.get(77L)));assertEquals("77",DescriptorFacts.meta(action(f.main.get("Existing"),11)).get(DescriptorFacts.SCREEN_META));
            assertFalse("77".equals(DescriptorFacts.meta(action(f.main.get("Existing"),21)).get(DescriptorFacts.SCREEN_META)));
        }
    }
    @Test public void initialRequiredFieldsSkipsFalseFinalScreenWarningAndChecksCreatePlacement() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            f.putWorkflow("Existing",ValidatorFixtures.workflow(),false);
            ConfigureWorkflowResponse clean=f.preview(f.existing("Existing","ACTIVE",List.of(fields(1,"description"))));
            assertEquals(clean.getMessage(),"WOULD_CHANGE",clean.getStatus());
            assertFalse("INITIAL Create transition must not emit absent-from-final-transition-screen warning: "+clean.getWarnings(),
                    clean.getWarnings().stream().anyMatch(w->w.contains("absent from the final transition screen")));
            verify(f.placement).facts(any(),anyList(),eq(true));
            verify(f.placement).warnings(any(),isNull(),anyList(),isNull(),eq(true));
            verify(f.placement,never()).warnings(any(),any(),anyList(),any(),eq(false));

            when(f.placement.warnings(any(),isNull(),anyList(),isNull(),eq(true)))
                    .thenReturn(List.of("Field 'Description' (description) is not on the CREATE screen of: PPU / Task."));
            ConfigureWorkflowResponse missingOnCreate=f.preview(f.existing("Existing","ACTIVE",List.of(fields(1,"description"))));
            assertEquals(missingOnCreate.getMessage(),"WOULD_CHANGE",missingOnCreate.getStatus());
            assertTrue(missingOnCreate.getWarnings().stream().anyMatch(w->w.contains("CREATE screen of: PPU / Task")));
            assertFalse(missingOnCreate.getWarnings().stream().anyMatch(w->w.contains("absent from the final transition screen")));
        }
    }
    @Test public void initialRequiredFieldsOnNewUnassignedWorkflowWarnsThatCreateScreensWereNotChecked() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest createRequest=new ConfigureWorkflowRequest(true,f.createGraph("Fresh"),null,null,null,null);
            WorkflowConfigurationPlan created=plan(f,createRequest);
            assertNotNull(created.graph);
            DescriptorFacts.Located initial=DescriptorFacts.locate(created.descriptor).get(1);
            assertEquals(DescriptorFacts.Kind.INITIAL,initial.kind());
            RequiredFieldsDescriptor.Change change=RequiredFieldsDescriptor.plan(initial.action(),List.of("description"));
            RequiredFieldsDescriptor.apply(initial.action(),change,"fn-create-desc");

            List<String> warnings=new ArrayList<>();
            f.planner.checkFinalScreen(created,initial,warnings);

            assertTrue(warnings.toString(),warnings.stream().anyMatch(
                    w->w.contains("not assigned") && w.contains("CREATE") && w.contains("description")));
            assertFalse(warnings.toString(),warnings.stream().anyMatch(
                    w->w.contains("absent from the final transition screen")));
            verifyNoInteractions(f.placement);
        }
    }

    // ---- GH-3: removal of transition validators and required fields -------------------------------------------------
    private static final String CUSTOM_CANNED="com.onresolve.scriptrunner.canned.jira.workflow.validators.CustomScriptValidator";
    static String fp(WorkflowConfigurationFixture f,String mode,int action,int position){return f.validator(RM,version(mode),action,position).getFingerprint();}
    static TransitionRule removing(int id,List<RemoveValidator> validators,String... fieldIds) {
        return new TransitionRule(null,id,null,validators,fieldIds.length==0?null:Arrays.asList(fieldIds),null, null,null,null,null);
    }
    private static List<String> lines(ConfigureWorkflowResponse r,String prefix){return r.getDiff().stream().filter(d->d.startsWith(prefix)).toList();}
    private static ConfigureWorkflowResponse previewRemoval(WorkflowConfigurationFixture f,String mode,TransitionRule... rules) {
        ConfigureWorkflowResponse r=f.preview(f.existing(RM,version(mode),List.of(rules)));
        assertEquals(r.getMessage(),"WOULD_CHANGE",r.getStatus());assertNotNull(r.getPlanId());assertTrue(f.nativeCalls.isEmpty());return r;
    }
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> remainingValidators(ConfigureWorkflowResponse r,int actionId) {
        return (List<Map<String,Object>>)r.getTransitions().stream().filter(t->Integer.valueOf(actionId).equals(t.get("actionId"))).findFirst().orElseThrow().get("validators");
    }

    @Test public void everyKindOfValidatorIsRemovedByItsFingerprintAndPreviewedWithRedactedDetailsAndAWeakeningWarning() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=removalWorld(mode)) {
            String v=version(mode),fp1=fp(f,mode,21,1),fp2=fp(f,mode,21,2),fp3=fp(f,mode,21,3);
            ConfigureWorkflowResponse r=previewRemoval(f,mode,removing(21,List.of(f.remove(RM,v,21,3),f.remove(RM,v,21,1),f.remove(RM,v,21,2))));
            assertEquals(mode,List.of(
                    "REMOVE_VALIDATOR: 21 position 1 REQUIRED_FIELDS fingerprint "+fp1+" fields [customfield_SP, customfield_X]",
                    "REMOVE_VALIDATOR: 21 position 2 COMMENT_REQUIRED fingerprint "+fp2,
                    "REMOVE_VALIDATOR: 21 position 3 OTHER fingerprint "+fp3+" className "+RequiredFieldsDescriptor.CLASS_NAME
                            +" cannedScript "+CUSTOM_CANNED+" note \"Budget check; password=[REDACTED]\""),lines(r,"REMOVE_VALIDATOR"));
            String everything=r.getDiff()+" "+r.getWarnings()+" "+r.getMessage();
            assertFalse(everything,everything.contains("hunter2") || everything.contains("TOP-SECRET-SCRIPT"));
            List<String> weakens=r.getWarnings().stream().filter(w->w.contains("weakens")).toList();
            assertEquals(r.getWarnings().toString(),1,weakens.size());assertTrue(weakens.get(0),weakens.get(0).contains("21"));
            assertEquals(weakens.get(0),!mode.equals("inactive"),weakens.get(0).contains("publish_workflow_draft"));
            assertTrue(remainingValidators(r,21).isEmpty());
        }
    }
    @Test public void removedConditionalRequiredFieldsAndFingerprintsOfRemovalsAreReportedPerKind() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            ConfigureWorkflowResponse r=previewRemoval(f,"inactive",removing(24,List.of(f.remove(RM,"ACTIVE",24,1))));
            assertEquals(List.of("REMOVE_VALIDATOR: 24 position 1 REQUIRED_FIELDS fingerprint "+fp(f,"inactive",24,1)+" fields [customfield_SP] conditional"),lines(r,"REMOVE_VALIDATOR"));
        }
    }
    @Test public void partialFieldRemovalUpdatesTheValidatorAndRemovingEveryFieldRemovesItEvenForFieldsJiraNoLongerHas() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            String fp=fp(f,"inactive",22,1);
            ConfigureWorkflowResponse partial=previewRemoval(f,"inactive",removing(22,null,"customfield_SP"));
            assertEquals(List.of("UPDATE_VALIDATOR_FIELDS: 22 position 1 REQUIRED_FIELDS fingerprint "+fp+" fields [customfield_SP, customfield_X] -> [customfield_X]"),lines(partial,"UPDATE_VALIDATOR_FIELDS"));
            assertTrue(lines(partial,"REMOVE_VALIDATOR").isEmpty());
            assertTrue(partial.getWarnings().toString(),partial.getWarnings().stream().anyMatch(w->w.contains("weakens") && w.contains("22")));
            assertEquals(List.of(List.of("customfield_X")),remainingValidators(partial,22).stream().map(x->x.get("fieldIds")).toList());
            for(String[] all:new String[][]{{"customfield_X","customfield_SP"},{"customfield_SP","customfield_X"}}) {
                ConfigureWorkflowResponse total=previewRemoval(f,"inactive",removing(22,null,all));
                assertEquals(List.of("REMOVE_VALIDATOR: 22 position 1 REQUIRED_FIELDS fingerprint "+fp+" fields [customfield_SP, customfield_X] (all of its fields were removed by removeRequiredFields)"),lines(total,"REMOVE_VALIDATOR"));
                assertTrue(remainingValidators(total,22).isEmpty());
            }
            assertNull("Jira has no such field",f.fields.getField("customfield_gone"));
            ConfigureWorkflowResponse gone=previewRemoval(f,"inactive",removing(27,null,"customfield_gone"));
            assertEquals(1,lines(gone,"REMOVE_VALIDATOR").size());
        }
    }
    @Test public void aFieldIsRemovedFromEveryUnconditionalValidatorThatHoldsIt() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            ConfigureWorkflowResponse r=previewRemoval(f,"inactive",removing(23,null,"customfield_SP"));
            assertEquals(List.of("REMOVE_VALIDATOR: 23 position 1 REQUIRED_FIELDS fingerprint "+fp(f,"inactive",23,1)+" fields [customfield_SP] (all of its fields were removed by removeRequiredFields)"),lines(r,"REMOVE_VALIDATOR"));
            assertEquals(List.of("UPDATE_VALIDATOR_FIELDS: 23 position 2 REQUIRED_FIELDS fingerprint "+fp(f,"inactive",23,2)+" fields [customfield_X, customfield_SP] -> [customfield_X]"),lines(r,"UPDATE_VALIDATOR_FIELDS"));
            assertEquals(List.of(List.of("customfield_X")),remainingValidators(r,23).stream().map(x->x.get("fieldIds")).toList());
        }
    }
    @Test public void conditionalAndUnrecognizedFieldRequiredValidatorsAreRemovedOnlyExplicitly() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(24,null,"customfield_SP"))),"UNSUPPORTED_DESCRIPTOR");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(26,null,"customfield_SP"))),"UNSUPPORTED_DESCRIPTOR");
            ConfigureWorkflowResponse conditional=previewRemoval(f,"inactive",removing(24,List.of(f.remove(RM,"ACTIVE",24,1))));
            assertTrue(remainingValidators(conditional,24).isEmpty());
            assertEquals("a FieldRequired validator in a form that was not captured is reported as OTHER",
                    ru.rasulov.workflow.api.dto.edit.WorkflowValidatorsView.OTHER,f.validator(RM,"ACTIVE",26,1).getKind());
            ConfigureWorkflowResponse odd=previewRemoval(f,"inactive",removing(26,List.of(f.remove(RM,"ACTIVE",26,1)),"customfield_SP"));
            assertEquals(2,lines(odd,"REMOVE_VALIDATOR").size());
            assertTrue(lines(odd,"REMOVE_VALIDATOR").get(0).startsWith("REMOVE_VALIDATOR: 26 position 1 OTHER fingerprint "));
            assertTrue(lines(odd,"REMOVE_VALIDATOR").get(1).endsWith("(all of its fields were removed by removeRequiredFields)"));
            assertTrue(remainingValidators(odd,26).isEmpty());
        }
    }
    @Test public void aFieldLeftInAConditionalValidatorAndRemainingOtherValidatorsAreNamedInWarnings() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            ConfigureWorkflowResponse r=previewRemoval(f,"inactive",removing(25,null,"customfield_SP"));
            assertEquals(1,lines(r,"REMOVE_VALIDATOR").size());
            assertEquals("the conditional validator keeps its field",List.of("customfield_SP","customfield_Y"),remainingValidators(r,25).get(0).get("fieldIds"));
            assertTrue(r.getWarnings().toString(),r.getWarnings().stream().anyMatch(w->w.contains("customfield_SP") && w.contains("position 2") && w.contains("conditional")));
            assertTrue(r.getWarnings().toString(),r.getWarnings().stream().anyMatch(w->w.contains("25") && w.contains("1") && w.contains("not analyzed")));
            ConfigureWorkflowResponse none=previewRemoval(f,"inactive",removing(22,null,"customfield_SP"));
            assertTrue(none.getWarnings().toString(),none.getWarnings().stream().noneMatch(w->w.contains("not analyzed")));
        }
    }
    @Test public void aWrongFingerprintRefusesWithoutRevealingTheActualOneAndNeverSearchesNeighbours() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            String actual=fp(f,"inactive",21,1),neighbour=fp(f,"inactive",21,2),twin=fp(f,"inactive",30,1);
            assertEquals("the validators of 22 and 30 are identical",fp(f,"inactive",22,1),twin);
            for(RemoveValidator wrong:List.of(new RemoveValidator(1,neighbour),new RemoveValidator(2,twin),new RemoveValidator(1,"0".repeat(64)))) {
                ConfigureWorkflowResponse r=f.preview(f.existing(RM,"ACTIVE",List.of(removing(21,List.of(wrong)))));
                assertEquals(r.getMessage(),"VALIDATION_ERROR",r.getErrorCode());assertNull(r.getPlanId());assertTrue(f.nativeCalls.isEmpty());
                assertTrue(r.getMessage(),r.getMessage().contains("21") && r.getMessage().contains("position "+wrong.position()) && r.getMessage().contains("get_workflow_validators"));
                for(int position=1;position<=3;position++) assertFalse(r.getMessage(),r.getMessage().contains(fp(f,"inactive",21,position)));
            }
            assertEquals(actual,fp(f,"inactive",21,1));
        }
    }
    @Test public void malformedAddressesAndRepeatedPositionsRefuseWithoutAPlan() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            String before=DescriptorFacts.definition(f.main.get(RM)),good=fp(f,"inactive",21,1);
            List<List<RemoveValidator>> bad=List.of(
                    List.of(new RemoveValidator(0,good)),List.of(new RemoveValidator(4,good)),List.of(new RemoveValidator(-1,good)),List.of(new RemoveValidator(null,good)),
                    List.of(new RemoveValidator(1,good),new RemoveValidator(1,good)),
                    List.of(new RemoveValidator(1,null)),List.of(new RemoveValidator(1,"abc")),List.of(new RemoveValidator(1,good.toUpperCase())),
                    List.of(new RemoveValidator(1,good.substring(1))),List.of(new RemoveValidator(1,good+"0")),Arrays.asList((RemoveValidator)null));
            for(List<RemoveValidator> removals:bad) failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(21,removals))),"VALIDATION_ERROR");
            assertEquals(before,DescriptorFacts.definition(f.main.get(RM)));
        }
    }
    @Test public void removalIsRefusedOnCommonAndDuplicatedTransitionsAndOnNewOnesWithoutAReadValidatorList() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            RemoveValidator any=new RemoveValidator(1,"0".repeat(64));
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(41,List.of(f.remove(RM,"ACTIVE",41,1))))),"UNSUPPORTED_DESCRIPTOR");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(41,null,"customfield_SP"))),"UNSUPPORTED_DESCRIPTOR");
            ru.rasulov.workflow.api.dto.edit.WorkflowChange added=new ru.rasulov.workflow.api.dto.edit.WorkflowChange("ADD_TRANSITION",null,null,null,null,"Return",null,EditFixtures.from(2),1,null,null,new ru.rasulov.workflow.api.dto.TransitionResolution("CLEAR",null),"ret",null);
            for(TransitionRule rule:List.of(new TransitionRule("ret",null,null,List.of(any),null,null, null,null,null,null),new TransitionRule("ret",null,null,null,List.of("customfield_SP"),null, null,null,null,null)))
                failedWithoutWrites(f,new ConfigureWorkflowRequest(true,null,new Existing(RM,"ACTIVE",f.revision(RM),List.of(added)),null,List.of(rule),null),"VALIDATION_ERROR");
            ConfigureWorkflowRequest created=new ConfigureWorkflowRequest(true,f.createGraph("Fresh"),null,null,List.of(new TransitionRule("start",null,null,List.of(any),null,null, null,null,null,null)),null);
            failedWithoutWrites(f,created,"VALIDATION_ERROR");
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,f.createGraph("Fresh"),null,null,List.of(new TransitionRule("start",null,null,null,List.of("customfield_SP"),null, null,null,null,null)),null),"VALIDATION_ERROR");
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,null,new Existing(RM,"ACTIVE","stale-revision",null),null,List.of(removing(21,List.of(any))),null),"VERSION_CONFLICT");
        }
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            f.mutateWorkflowSource(RM,descriptor->action(descriptor,27).setId(31));
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(31,List.of(new RemoveValidator(1,"0".repeat(64)))))),"UNSUPPORTED_DESCRIPTOR");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(31,null,"customfield_SP"))),"UNSUPPORTED_DESCRIPTOR");
        }
    }
    @Test public void fieldRemovalRefusesMissingBlankRepeatedAndConflictingFieldsWithoutAPlan() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            f.orderable("customfield_SP","Story Points");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(22,null,"customfield_nope"))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(11,null,"customfield_SP"))),"VALIDATION_ERROR");
            for(String bad:List.of(""," "," customfield_SP"))
                failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(22,null,bad))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(22,null,"customfield_SP","customfield_SP"))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(removing(28,List.of(f.remove(RM,"ACTIVE",28,1)),"customfield_SP"))),"VALIDATION_ERROR");
            TransitionRule conflict=new TransitionRule(null,22,null,null,List.of("customfield_SP"),null, null,
                    List.of(new Validator("required_fields",new Parameters(List.of("customfield_SP"),null,null,null,null, null, null))),null,null);
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(conflict)),"VALIDATION_ERROR");
        }
    }
    @Test public void emptyRemovalArraysChangeNothing() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            ConfigureWorkflowResponse r=f.preview(f.existing(RM,"ACTIVE",List.of(new TransitionRule(null,21,null,List.of(),List.of(),null, null,null,null,null))));
            assertEquals(r.getMessage(),"UNCHANGED",r.getStatus());assertNull(r.getPlanId());
        }
    }
    @Test public void aRuleWithOnlyRemovalsIsNotBlockedByAnOldDefectOfTheRemainingRulesButAddingIsChecked() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            // 29 keeps a comment_required validator on a transition without any screen: a defect that existed before the request.
            ConfigureWorkflowResponse removed=previewRemoval(f,"inactive",removing(29,null,"customfield_SP"));
            assertTrue(removed.getWarnings().toString(),removed.getWarnings().stream().noneMatch(w->w.contains("comment_required")));
            f.orderable("description","Description");
            TransitionRule adding=new TransitionRule(null,29,null,null,List.of("customfield_SP"),null, null,
                    List.of(new Validator("required_fields",new Parameters(List.of("description"),null,null,null,null, null, null))),null,null);
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(adding)),"TRANSITION_SCREEN_MISSING");
        }
    }
    @Test public void removingNeedsNoScriptRunnerButAddingStillDoes() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            RemoveValidator address=f.remove(RM,"ACTIVE",22,1);
            when(f.gate.status()).thenReturn(new ScriptRunnerStatus(false,false,null,false,"ScriptRunner is disabled"));
            previewRemoval(f,"inactive",removing(22,List.of(address)));
            previewRemoval(f,"inactive",removing(22,null,"customfield_SP"));
            TransitionRule replacing=new TransitionRule(null,22,null,List.of(address),null,null, null,List.of(new Validator("comment_required",null)),null,null);
            failedWithoutWrites(f,f.existing(RM,"ACTIVE",List.of(replacing)),"SCRIPTRUNNER_UNAVAILABLE");
        }
    }
    @Test public void removalIsPreviewedBeforeTheAdditionsAndTheFinalStateIsWhatAddingSees() {
        try(WorkflowConfigurationFixture f=removalWorld("inactive")) {
            RemoveValidator address=f.remove(RM,"ACTIVE",28,1);
            TransitionRule replace=new TransitionRule(null,28,new ScreenChoice("SET","77",null,null),List.of(address),null,null, null,List.of(new Validator("comment_required",null)),null,null);
            ConfigureWorkflowResponse r=previewRemoval(f,"inactive",replace);
            int remove=-1,add=-1,screen=-1;
            for(int i=0;i<r.getDiff().size();i++) {
                String line=r.getDiff().get(i);
                if(line.startsWith("REMOVE_VALIDATOR: 28")) remove=i;
                else if(line.startsWith("ADD_VALIDATOR: 28 comment_required")) add=i;
                else if(line.contains("28") && line.contains("screen")) screen=i;
            }
            assertTrue(r.getDiff().toString(),remove>=0 && add>remove && screen>remove);
            assertEquals(List.of("OTHER","comment_required"),remainingValidators(r,28).stream().map(x->x.get("kind")).toList());
        }
    }

    // ---- GH-4: removal of transition conditions ---------------------------------------------------------------------
    private static final String CW=WorkflowConfigurationFixture.CW;
    static TransitionRule dropping(int id,RemoveCondition... removals) {
        return new TransitionRule(null,id,null,null,null,Arrays.asList(removals), null,null,null,null);
    }
    static TransitionRule swapping(int id,List<RemoveCondition> removals,Condition... added) {
        return new TransitionRule(null,id,null,null,null,removals, null,null,new Conditions("AND",List.of(added)),null);
    }
    private static Condition adminsGroup(){return new Condition("group",new Parameters(null,"admins",null,null,null, null, null));}
    private static String cfp(WorkflowConfigurationFixture f,String mode,int action,int... path){return f.conditionNode(CW,version(mode),action,path).getFingerprint();}
    private static ConfigureWorkflowResponse previewConditions(WorkflowConfigurationFixture f,String mode,TransitionRule... rules) {
        ConfigureWorkflowResponse r=f.preview(f.existing(CW,version(mode),List.of(rules)));
        assertEquals(r.getMessage(),"WOULD_CHANGE",r.getStatus());assertNotNull(r.getPlanId());assertTrue(f.nativeCalls.isEmpty());return r;
    }
    private static ConditionNode conditionsOf(ConfigureWorkflowResponse r,int actionId) {
        return (ConditionNode)r.getTransitions().stream().filter(t->Integer.valueOf(actionId).equals(t.get("actionId"))).findFirst().orElseThrow().get("conditions");
    }
    private static List<String> warningsWith(ConfigureWorkflowResponse r,String word){return r.getWarnings().stream().filter(w->w.contains(word)).toList();}

    @Test public void aGroupRemovedFromAnAndRootIsPreviewedWithItsEffectAWideningWarningAndTheFinalTreeInEveryMode() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld(mode)) {
            String v=version(mode),fp=cfp(f,mode,21,1);
            ConfigureWorkflowResponse r=previewConditions(f,mode,dropping(21,f.removeCondition(CW,v,21,1)));
            assertEquals(mode,List.of("REMOVE_CONDITION: 21 path [1] GROUP fingerprint "+fp+" effect WIDENS group Team-A"),lines(r,"REMOVE_CONDITION"));
            assertTrue(r.getDiff().toString(),lines(r,"CLEAR_CONDITIONS").isEmpty() && lines(r,"REMOVE_EMPTY_CONDITION_GROUP").isEmpty() && lines(r,"NORMALIZE_CONDITION_GROUP").isEmpty());
            List<String> widens=warningsWith(r,"widens");
            assertEquals(r.getWarnings().toString(),1,widens.size());assertTrue(widens.get(0),widens.get(0).contains("21"));
            assertEquals(widens.get(0),!mode.equals("inactive"),widens.get(0).contains("publish_workflow_draft"));
            assertTrue(r.getWarnings().toString(),warningsWith(r,"narrows").isEmpty() && warningsWith(r,"no conditions left").isEmpty());
            ConditionNode root=conditionsOf(r,21);
            assertEquals("AND",root.getOperator());assertEquals(1,root.getChildren().size());
            assertEquals("PROJECT_ROLE",root.getChildren().get(0).getKind());assertEquals(List.of(1),root.getChildren().get(0).getPath());
        }
    }
    @Test public void removingEveryConditionClearsTheRestrictionAndWarnsThatTheTransitionIsOpen() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld(mode)) {
            String v=version(mode);
            ConfigureWorkflowResponse r=previewConditions(f,mode,dropping(21,f.removeCondition(CW,v,21,1),f.removeCondition(CW,v,21,2)));
            assertEquals(mode,List.of("REMOVE_CONDITION: 21 path [1] GROUP fingerprint "+cfp(f,mode,21,1)+" effect REMOVES_ALL group Team-A",
                    "REMOVE_CONDITION: 21 path [2] PROJECT_ROLE fingerprint "+cfp(f,mode,21,2)+" effect REMOVES_ALL roleIds [10002]"),lines(r,"REMOVE_CONDITION"));
            assertEquals(List.of("CLEAR_CONDITIONS: 21"),lines(r,"CLEAR_CONDITIONS"));
            assertNull(conditionsOf(r,21));
            List<String> open=warningsWith(r,"no conditions left");
            assertEquals(r.getWarnings().toString(),1,open.size());assertTrue(open.get(0),open.get(0).contains("21") && open.get(0).contains("Transition Issues"));
            assertEquals(open.get(0),!mode.equals("inactive"),open.get(0).contains("publish_workflow_draft"));
            assertTrue(r.getWarnings().toString(),warningsWith(r,"widens").isEmpty());
        }
    }
    @Test public void initialAndGlobalTransitionsLoseTheirConditionsToo() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",dropping(1,f.removeCondition(CW,"ACTIVE",1,1)),dropping(32,f.removeCondition(CW,"ACTIVE",32,2)));
            assertEquals(List.of("REMOVE_CONDITION: 1 path [1] GROUP fingerprint "+cfp(f,"inactive",1,1)+" effect WIDENS group Init-A",
                    "REMOVE_CONDITION: 32 path [2] OTHER fingerprint "+cfp(f,"inactive",32,2)+" effect WIDENS className com.atlassian.jira.workflow.condition.PermissionCondition"),lines(r,"REMOVE_CONDITION"));
            List<String> widens=warningsWith(r,"widens");
            assertEquals(r.getWarnings().toString(),1,widens.size());assertTrue(widens.get(0),widens.get(0).contains("1") && widens.get(0).contains("32"));
        }
    }
    @Test public void leavesOfAnOrGroupNarrowAndALeafThatEmptiesItsGroupWidensItsAndParent() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",dropping(14,f.removeCondition(CW,"ACTIVE",14,2,1)));
            assertEquals(List.of("REMOVE_CONDITION: 14 path [2, 1] GROUP fingerprint "+cfp(f,"inactive",14,2,1)+" effect NARROWS group Inner"),lines(r,"REMOVE_CONDITION"));
            assertEquals(List.of("NORMALIZE_CONDITION_GROUP: 14 path [2] OR -> AND"),lines(r,"NORMALIZE_CONDITION_GROUP"));
            assertTrue(lines(r,"REMOVE_EMPTY_CONDITION_GROUP").isEmpty());
            assertEquals(1,warningsWith(r,"narrows").size());assertTrue(warningsWith(r,"widens").isEmpty());
            ConditionNode group=conditionsOf(r,14).getChildren().get(1);
            assertEquals("AND",group.getOperator());assertEquals(1,group.getChildren().size());assertEquals("PROJECT_ROLE",group.getChildren().get(0).getKind());

            ConfigureWorkflowResponse both=previewConditions(f,"inactive",dropping(14,f.removeCondition(CW,"ACTIVE",14,2,1),f.removeCondition(CW,"ACTIVE",14,2,2)));
            assertEquals(List.of("REMOVE_CONDITION: 14 path [2, 1] GROUP fingerprint "+cfp(f,"inactive",14,2,1)+" effect WIDENS group Inner",
                    "REMOVE_CONDITION: 14 path [2, 2] PROJECT_ROLE fingerprint "+cfp(f,"inactive",14,2,2)+" effect WIDENS roleIds [10100] inverted"),lines(both,"REMOVE_CONDITION"));
            assertEquals(List.of("REMOVE_EMPTY_CONDITION_GROUP: 14 path [2] OR"),lines(both,"REMOVE_EMPTY_CONDITION_GROUP"));
            assertTrue(lines(both,"NORMALIZE_CONDITION_GROUP").isEmpty() && lines(both,"CLEAR_CONDITIONS").isEmpty());
            assertEquals(1,warningsWith(both,"widens").size());assertTrue(warningsWith(both,"narrows").isEmpty());
            assertEquals(List.of("OTHER"),conditionsOf(both,14).getChildren().stream().map(ConditionNode::getKind).toList());

            ConfigureWorkflowResponse whole=previewConditions(f,"inactive",dropping(14,f.removeCondition(CW,"ACTIVE",14,2)));
            assertEquals(List.of("REMOVE_CONDITION: 14 path [2] COMPOUND fingerprint "+cfp(f,"inactive",14,2)+" effect WIDENS operator OR children 2"),lines(whole,"REMOVE_CONDITION"));
            assertEquals(1,conditionsOf(whole,14).getChildren().size());

            ConfigureWorkflowResponse deep=previewConditions(f,"inactive",dropping(19,f.removeCondition(CW,"ACTIVE",19,1,2)));
            assertEquals(List.of("REMOVE_CONDITION: 19 path [1, 2] PROJECT_ROLE fingerprint "+cfp(f,"inactive",19,1,2)+" effect WIDENS roleIds [10002]"),lines(deep,"REMOVE_CONDITION"));
            assertTrue(deep.getDiff().toString(),lines(deep,"NORMALIZE_CONDITION_GROUP").isEmpty());
        }
    }
    @Test public void aGroupEmptiedInAnOrRootNarrowsAndAnOrRootLeftWithOneChildIsNormalized() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",dropping(15,f.removeCondition(CW,"ACTIVE",15,2)));
            assertTrue(r.getDiff().toString(),lines(r,"REMOVE_CONDITION").get(0).contains("effect NARROWS"));
            assertEquals(List.of("NORMALIZE_CONDITION_GROUP: 15 path [] OR -> AND"),lines(r,"NORMALIZE_CONDITION_GROUP"));
            assertEquals(1,warningsWith(r,"narrows").size());
            assertEquals("AND",conditionsOf(r,15).getOperator());
            ConfigureWorkflowResponse nested=previewConditions(f,"inactive",dropping(33,f.removeCondition(CW,"ACTIVE",33,2,1),f.removeCondition(CW,"ACTIVE",33,2,2)));
            assertEquals(List.of("REMOVE_EMPTY_CONDITION_GROUP: 33 path [2] AND"),lines(nested,"REMOVE_EMPTY_CONDITION_GROUP"));
            assertEquals(List.of("NORMALIZE_CONDITION_GROUP: 33 path [] OR -> AND"),lines(nested,"NORMALIZE_CONDITION_GROUP"));
            assertTrue(lines(nested,"REMOVE_CONDITION").stream().allMatch(l->l.contains("effect NARROWS")));
        }
    }
    @Test public void everyKindIsDescribedWithoutRawArgumentsOrScriptText() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            RemoveCondition[] all=new RemoveCondition[6];
            for(int i=0;i<6;i++) all[i]=f.removeCondition(CW,"ACTIVE",30,i+1);
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",dropping(30,all));
            List<String> expected=new ArrayList<>();
            String[] kind={"ONLY_REPORTER","ONLY_ASSIGNEE","HIDE_TRANSITION","USERS","USER_IN_FIELDS","PROJECT_ROLE"};
            String[] detail={"","",""," userKeys [alice, bob]"," fieldIds [assignee, customfield_10200] inverted"," roleIds [10100] inverted"};
            for(int i=0;i<6;i++) expected.add("REMOVE_CONDITION: 30 path ["+(i+1)+"] "+kind[i]+" fingerprint "+cfp(f,"inactive",30,i+1)+" effect REMOVES_ALL"+detail[i]);
            assertEquals(expected,lines(r,"REMOVE_CONDITION"));
            assertEquals(List.of("CLEAR_CONDITIONS: 30"),lines(r,"CLEAR_CONDITIONS"));

            ConfigureWorkflowResponse script=previewConditions(f,"inactive",dropping(22,f.removeCondition(CW,"ACTIVE",22,1)));
            assertEquals(List.of("REMOVE_CONDITION: 22 path [1] OTHER fingerprint "+cfp(f,"inactive",22,1)+" effect WIDENS className "+ConditionDescriptors.ROLE_CLASS
                    +" cannedScript com.onresolve.scriptrunner.canned.jira.workflow.conditions.CustomScriptCondition note \"Budget check; password=[REDACTED]\""),lines(script,"REMOVE_CONDITION"));
            ConfigureWorkflowResponse odd=previewConditions(f,"inactive",dropping(28,f.removeCondition(CW,"ACTIVE",28,1)));
            assertEquals(List.of("REMOVE_CONDITION: 28 path [1] OTHER fingerprint "+cfp(f,"inactive",28,1)+" effect WIDENS className "+ConditionDescriptors.GROUP_CLASS),lines(odd,"REMOVE_CONDITION"));
            String everything=script.getDiff()+" "+script.getWarnings()+" "+script.getMessage()+" "+odd.getDiff()+" "+odd.getWarnings()+" "+odd.getMessage()+" "+r.getDiff();
            for(String secret:List.of("hunter2","TOP-SECRET-SCRIPT","TOP-SECRET-ARG")) assertFalse(secret,everything.contains(secret));
        }
    }
    @Test public void removingNeedsNoScriptRunnerButAddingAScriptRunnerConditionStillDoes() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            RemoveCondition address=f.removeCondition(CW,"ACTIVE",22,1);
            ScriptRunnerStatus off=new ScriptRunnerStatus(false,false,null,false,"ScriptRunner is disabled");
            when(f.gate.status()).thenReturn(off);when(f.gate.conditionStatus()).thenReturn(off);
            previewConditions(f,"inactive",dropping(22,address));
            Condition role=new Condition("project_role",new Parameters(null,null,List.of("Developers"),null,null, null, null));
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(swapping(22,List.of(address),role))),"SCRIPTRUNNER_UNAVAILABLE");
            previewConditions(f,"inactive",swapping(22,List.of(address),adminsGroup()));
        }
    }
    @Test public void aRemovedConditionIsReplacedByOnePlanAndTheDiffKeepsRemovalBeforeAdding() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            Condition role=new Condition("project_role",new Parameters(null,null,List.of("Developers"),null,null, null, null));
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",swapping(21,List.of(f.removeCondition(CW,"ACTIVE",21,1),f.removeCondition(CW,"ACTIVE",21,2)),role));
            int remove=-1,clear=-1,add=-1;
            for(int i=0;i<r.getDiff().size();i++) {
                String line=r.getDiff().get(i);
                if(line.startsWith("REMOVE_CONDITION: 21")) remove=i;
                else if(line.equals("CLEAR_CONDITIONS: 21")) clear=i;
                else if(line.startsWith("ADD_CONDITION: 21")) add=i;
            }
            assertTrue(r.getDiff().toString(),remove>=0 && clear>remove && add>clear);
            List<String> replaced=warningsWith(r,"replaced");
            assertEquals(r.getWarnings().toString(),1,replaced.size());assertTrue(replaced.get(0),replaced.get(0).contains("21"));
            assertTrue(r.getWarnings().toString(),warningsWith(r,"no conditions left").isEmpty());
            ConditionNode root=conditionsOf(r,21);
            assertEquals("AND",root.getOperator());assertEquals(List.of("PROJECT_ROLE"),root.getChildren().stream().map(ConditionNode::getKind).toList());
        }
    }
    @Test public void conditionsAreAddedToTheRootThatRemainsAfterTheRemoval() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(new TransitionRule(null,15,null,null,null,null, null,null,new Conditions("AND",List.of(adminsGroup())),null))),"UNSUPPORTED_DESCRIPTOR");
            ConfigureWorkflowResponse all=previewConditions(f,"inactive",swapping(15,List.of(f.removeCondition(CW,"ACTIVE",15,1),f.removeCondition(CW,"ACTIVE",15,2)),adminsGroup()));
            ConditionNode fresh=conditionsOf(all,15);
            assertEquals("AND",fresh.getOperator());assertEquals(List.of("GROUP"),fresh.getChildren().stream().map(ConditionNode::getKind).toList());
            assertFalse(lines(all,"CLEAR_CONDITIONS").isEmpty());
            ConfigureWorkflowResponse one=previewConditions(f,"inactive",swapping(15,List.of(f.removeCondition(CW,"ACTIVE",15,2)),adminsGroup()));
            assertEquals(List.of("NORMALIZE_CONDITION_GROUP: 15 path [] OR -> AND"),lines(one,"NORMALIZE_CONDITION_GROUP"));
            ConditionNode kept=conditionsOf(one,15);
            assertEquals("AND",kept.getOperator());assertEquals(List.of("Team-A","admins"),kept.getChildren().stream().map(ConditionNode::getGroup).toList());
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(swapping(24,List.of(f.removeCondition(CW,"ACTIVE",24,3)),adminsGroup()))),"UNSUPPORTED_DESCRIPTOR");
        }
    }
    @Test public void conditionRemovalIsPreviewedAfterValidatorRemovalAndBeforeAdding() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            TransitionRule rule=new TransitionRule(null,21,null,List.of(f.remove(CW,"ACTIVE",21,1)),null,List.of(f.removeCondition(CW,"ACTIVE",21,1)), null,null,new Conditions("AND",List.of(adminsGroup())),null);
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",rule);
            int validator=-1,condition=-1,add=-1;
            for(int i=0;i<r.getDiff().size();i++) {
                String line=r.getDiff().get(i);
                if(line.startsWith("REMOVE_VALIDATOR: 21")) validator=i;
                else if(line.startsWith("REMOVE_CONDITION: 21")) condition=i;
                else if(line.startsWith("ADD_CONDITION: 21")) add=i;
            }
            assertTrue(r.getDiff().toString(),validator>=0 && condition>validator && add>condition);
            assertEquals(1,warningsWith(r,"weakens").size());assertEquals(1,warningsWith(r,"widens").size());
        }
    }
    @Test public void oneWarningPerKindNamesEveryAffectedTransition() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            ConfigureWorkflowResponse r=previewConditions(f,"inactive",dropping(21,f.removeCondition(CW,"ACTIVE",21,1)),dropping(19,f.removeCondition(CW,"ACTIVE",19,1,2)),
                    dropping(24,f.removeCondition(CW,"ACTIVE",24,3)),dropping(15,f.removeCondition(CW,"ACTIVE",15,1)));
            List<String> widens=warningsWith(r,"widens"),narrows=warningsWith(r,"narrows");
            assertEquals(r.getWarnings().toString(),1,widens.size());assertEquals(r.getWarnings().toString(),1,narrows.size());
            assertTrue(widens.get(0),widens.get(0).contains("21") && widens.get(0).contains("19") && !widens.get(0).contains("24"));
            assertTrue(narrows.get(0),narrows.get(0).contains("24") && narrows.get(0).contains("15"));
        }
    }
    @Test public void anAddressThatIsNotTheOneThatWasReadIsRefusedWithoutAPlanAndWithoutRevealingTheActualFingerprint() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            String before=DescriptorFacts.definition(f.main.get(CW)),actual=cfp(f,"inactive",21,1),neighbour=cfp(f,"inactive",21,2),group=cfp(f,"inactive",14,2),twin=cfp(f,"inactive",15,1);
            assertEquals("the group of 21 and of 15 is the same condition",actual,twin);
            List<List<RemoveCondition>> bad=List.of(
                    List.of(new RemoveCondition(List.of(1),neighbour)),List.of(new RemoveCondition(List.of(2),actual)),List.of(new RemoveCondition(List.of(1),"0".repeat(64))),
                    List.of(new RemoveCondition(List.of(0),actual)),List.of(new RemoveCondition(List.of(-1),actual)),List.of(new RemoveCondition(List.of(99),actual)),
                    List.of(new RemoveCondition(List.of(1,1),actual)),List.of(new RemoveCondition(List.of(),actual)),List.of(new RemoveCondition(null,actual)),
                    List.of(new RemoveCondition(Arrays.asList((Integer)null),actual)),
                    List.of(new RemoveCondition(List.of(1),null)),List.of(new RemoveCondition(List.of(1),"abc")),List.of(new RemoveCondition(List.of(1),actual.toUpperCase())),
                    List.of(new RemoveCondition(List.of(1),actual.substring(1))),List.of(new RemoveCondition(List.of(1),actual+"0")),Arrays.asList((RemoveCondition)null),
                    List.of(new RemoveCondition(List.of(1),actual),new RemoveCondition(List.of(1),actual)));
            for(List<RemoveCondition> removals:bad) failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(21,removals.toArray(new RemoveCondition[0])))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(14,new RemoveCondition(List.of(2,1),group)))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(27,new RemoveCondition(List.of(1),actual)))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(14,f.removeCondition(CW,"ACTIVE",14,2),f.removeCondition(CW,"ACTIVE",14,2,1)))),"VALIDATION_ERROR");
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(14,f.removeCondition(CW,"ACTIVE",14,2,1),f.removeCondition(CW,"ACTIVE",14,2)))),"VALIDATION_ERROR");
            for(RemoveCondition wrong:List.of(new RemoveCondition(List.of(1),neighbour),new RemoveCondition(List.of(1),group),new RemoveCondition(List.of(1),"0".repeat(64)))) {
                ConfigureWorkflowResponse r=f.preview(f.existing(CW,"ACTIVE",List.of(dropping(21,wrong))));
                assertEquals(r.getMessage(),"VALIDATION_ERROR",r.getErrorCode());assertNull(r.getPlanId());
                assertTrue(r.getMessage(),r.getMessage().contains("21") && r.getMessage().contains("[1]") && r.getMessage().contains("get_workflow_conditions"));
                for(String shown:List.of(actual,neighbour,group)) assertFalse(r.getMessage(),r.getMessage().contains(shown));
            }
            assertEquals(before,DescriptorFacts.definition(f.main.get(CW)));
        }
    }
    @Test public void removalIsRefusedOnCommonAndDuplicatedTransitionsAndOnNewOnesWithoutAReadTree() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            RemoveCondition any=new RemoveCondition(List.of(1),"0".repeat(64));
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(41,f.removeCondition(CW,"ACTIVE",41,1)))),"UNSUPPORTED_DESCRIPTOR");
            ru.rasulov.workflow.api.dto.edit.WorkflowChange added=new ru.rasulov.workflow.api.dto.edit.WorkflowChange("ADD_TRANSITION",null,null,null,null,"Return",null,EditFixtures.from(2),1,null,null,new ru.rasulov.workflow.api.dto.TransitionResolution("CLEAR",null),"ret",null);
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,null,new Existing(CW,"ACTIVE",f.revision(CW),List.of(added)),null,List.of(new TransitionRule("ret",null,null,null,null,List.of(any), null,null,null,null)),null),"VALIDATION_ERROR");
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,f.createGraph("Fresh"),null,null,List.of(new TransitionRule("start",null,null,null,null,List.of(any), null,null,null,null)),null),"VALIDATION_ERROR");
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,null,new Existing(CW,"ACTIVE","stale-revision",null),null,List.of(dropping(21,any)),null),"VERSION_CONFLICT");
            ConfigureWorkflowResponse empty=f.preview(f.existing(CW,"ACTIVE",List.of(new TransitionRule(null,21,null,null,null,List.of(), null,null,null,null))));
            assertEquals("an empty removeConditions array is a no-op: "+empty.getMessage(),"UNCHANGED",empty.getStatus());assertNull(empty.getPlanId());
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            f.mutateWorkflowSource(CW,descriptor->action(descriptor,27).setId(32));
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(dropping(32,new RemoveCondition(List.of(1),"0".repeat(64))))),"UNSUPPORTED_DESCRIPTOR");
        }
    }
    // ---- GH-5: removal of post-functions ----------------------------------------------------------------------------------
    @Test public void postFunctionRemovalIsPreviewedAfterValidatorAndConditionRemovalAndBeforeAdding() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            PostFunctionDescriptors.apply(action(f.main.get(CW),21),PostFunctionDescriptors.Candidate.reporter());
            TransitionRule rule=new TransitionRule(null,21,null,List.of(f.remove(CW,"ACTIVE",21,1)),null,List.of(f.removeCondition(CW,"ACTIVE",21,1)),
                    List.of(f.removePostFunction(CW,"ACTIVE",21,2)),null,new Conditions("AND",List.of(adminsGroup())),List.of(new PostFunction("assign_to_current_user",null)));
            ConfigureWorkflowResponse r=f.preview(f.existing(CW,"ACTIVE",List.of(rule)));
            assertEquals(r.getMessage(),"WOULD_CHANGE",r.getStatus());
            int validator=-1,condition=-1,removed=-1,addCondition=-1,addFunction=-1;
            for(int i=0;i<r.getDiff().size();i++) {
                String line=r.getDiff().get(i);
                if(line.startsWith("REMOVE_VALIDATOR: 21")) validator=i;
                else if(line.startsWith("REMOVE_CONDITION: 21")) condition=i;
                else if(line.startsWith("REMOVE_POST_FUNCTION: 21 position 2 ASSIGN_TO_REPORTER")) removed=i;
                else if(line.startsWith("ADD_CONDITION: 21")) addCondition=i;
                else if(line.startsWith("ADD_POST_FUNCTION: 21 assign_to_current_user")) addFunction=i;
            }
            assertTrue(r.getDiff().toString(),validator>=0 && condition>validator && removed>condition && addCondition>removed && addFunction>addCondition);
            assertEquals(r.getWarnings().toString(),1,warningsWith(r,"Removing post-functions").size());
            assertEquals("UPDATED_INACTIVE",f.apply(r).getStatus());
            assertEquals(List.of(PostFunctionFixtures.STATUS_CLASS,PostFunctionDescriptors.CURRENT_USER_CLASS,PostFunctionFixtures.HISTORY_CLASS,PostFunctionFixtures.REINDEX_CLASS),
                    PostFunctionFixtures.classes(action(f.main.get(CW),21)));
        }
    }
    @Test public void postFunctionRemovalIsRefusedOnCommonDuplicatedNewAndCreateTransitionsAndWhenAddressedByKey() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            RemovePostFunction any=new RemovePostFunction(1,"0".repeat(64));
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(new TransitionRule(null,41,null,null,null,null,List.of(f.removePostFunction(CW,"ACTIVE",41,1)),null,null,null))),"UNSUPPORTED_DESCRIPTOR");
            ru.rasulov.workflow.api.dto.edit.WorkflowChange added=new ru.rasulov.workflow.api.dto.edit.WorkflowChange("ADD_TRANSITION",null,null,null,null,"Return",null,EditFixtures.from(2),1,null,null,new ru.rasulov.workflow.api.dto.TransitionResolution("CLEAR",null),"ret",null);
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,null,new Existing(CW,"ACTIVE",f.revision(CW),List.of(added)),null,List.of(new TransitionRule("ret",null,null,null,null,null,List.of(any),null,null,null)),null),"VALIDATION_ERROR");
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,f.createGraph("Fresh"),null,null,List.of(new TransitionRule("start",null,null,null,null,null,List.of(any),null,null,null)),null),"VALIDATION_ERROR");
            failedWithoutWrites(f,new ConfigureWorkflowRequest(true,null,new Existing(CW,"ACTIVE","stale-revision",null),null,List.of(new TransitionRule(null,21,null,null,null,null,List.of(any),null,null,null)),null),"VERSION_CONFLICT");
            ConfigureWorkflowResponse empty=f.preview(f.existing(CW,"ACTIVE",List.of(new TransitionRule(null,21,null,null,null,null,List.of(),null,null,null))));
            assertEquals("an empty removePostFunctions array is a no-op: "+empty.getMessage(),"UNCHANGED",empty.getStatus());assertNull(empty.getPlanId());
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            f.mutateWorkflowSource(CW,descriptor->action(descriptor,27).setId(32));
            failedWithoutWrites(f,f.existing(CW,"ACTIVE",List.of(new TransitionRule(null,32,null,null,null,null,List.of(new RemovePostFunction(1,"0".repeat(64))),null,null,null))),"UNSUPPORTED_DESCRIPTOR");
        }
    }

    // ---- GH-58: the previous_status condition ----------------------------------------------------------------------
    private static final String PS=WorkflowConfigurationFixture.PS;
    private static Condition previous(String statusId,String mode,Boolean invert){return new Condition("previous_status",new Parameters(null,null,null,invert,null,statusId,mode));}
    private static TransitionRule adding(int id,Condition... added){
        return new TransitionRule(null,id,null,null,null,null, null,null,new Conditions("AND",List.of(added)),null);
    }
    private static ConfigureWorkflowResponse previewPrevious(WorkflowConfigurationFixture f,String mode,TransitionRule... rules) {
        ConfigureWorkflowResponse r=f.preview(f.existing(PS,version(mode),List.of(rules)));
        assertEquals(r.getMessage(),"WOULD_CHANGE",r.getStatus());assertNotNull(r.getPlanId());assertTrue(f.nativeCalls.isEmpty());return r;
    }
    private static final String ENDING="An issue without status changes counts as never having been in it. If Jira cannot read the issue history, the transition is unavailable even when inverted.";

    @Test public void aPreviousStatusConditionIsPreviewedInEveryModeWithItsStatusModeNegationAndItsDependenceOnTheControlPlugin() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld(mode)) {
            for(String m:List.of("IMMEDIATELY_PREVIOUS","ANY_PREVIOUS"))for(boolean invert:List.of(false,true)) {
                String label=mode+" "+m+" "+invert;
                ConfigureWorkflowResponse r=previewPrevious(f,mode,adding(21,previous("1",m,invert)));
                assertEquals(label,mode.equals("inactive")?"ACTIVE":"DRAFT",r.getTargetVersion());
                assertEquals(label,List.of("ADD_CONDITION: 21 previous_status statusId 1 'Open' mode "+m+(invert?" inverted":"")),lines(r,"ADD_CONDITION"));
                List<String> transition=warningsWith(r,"Transition 'Flat' (21)");
                assertEquals(label+r.getWarnings(),1,transition.size());
                String fragment=m.equals("IMMEDIATELY_PREVIOUS")?"the issue came into its current status directly from 'Open' (1)"
                        :"the issue has left status 'Open' (1) at least once before (staying in it now does not count)";
                assertEquals(label,"Transition 'Flat' (21): available only when "+(invert?"NOT: ":"")+fragment+". "+ENDING,transition.get(0));
                List<String> plugin=warningsWith(r,"previous_status is evaluated by the Control plugin");
                assertEquals(label,1,plugin.size());
                assertTrue(plugin.get(0),plugin.get(0).contains("while Control is disabled or uninstalled, Jira cannot evaluate it and this condition may not be satisfied; the result for the transition is determined by the group operators of the tree."));
                assertEquals(plugin.get(0),!mode.equals("inactive"),plugin.get(0).contains("publish_workflow_draft"));
                assertTrue(label+r.getWarnings(),warningsWith(r,"is not a step of this workflow version").isEmpty());
                assertNotNull(label,r.getConsumers());
                ConditionNode root=conditionsOf(r,21);
                assertEquals(label,List.of("GROUP","PROJECT_ROLE","PREVIOUS_STATUS"),root.getChildren().stream().map(ConditionNode::getKind).toList());
                ConditionNode node=root.getChildren().get(2);
                assertEquals(label,List.of("1","Open",m,invert),List.of(node.getStatusId(),node.getStatusName(),node.getMode(),node.getInverted()));
                assertEquals(label,List.of(3),node.getPath());
            }
        }
    }
    private static TreeNode treeRow(int parent,String kind,String operator,String template,Parameters parameters){return new TreeNode(parent,kind,operator,null,template,parameters);}
    private static TransitionRule tree(int id,TreeNode... rows){return new TransitionRule(null,id,null,null,null,null,null,null,null,null,new ConditionTree(List.of(rows)));}
    @Test public void aPreviousStatusLeafInATreeIsDescribedByItsPathAndNeverAsTheRequirementOfTheWholeTransition() {
        for(String operator:List.of("OR","AND"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            TreeNode root=treeRow(0,"GROUP",operator,null,null);
            TreeNode assignee=treeRow(1,"LEAF",null,"only_assignee",new Parameters(null,null,null,null,null,null,null));
            TreeNode previous=treeRow(1,"LEAF",null,"previous_status",new Parameters(null,null,null,null,null,"1","ANY_PREVIOUS"));
            ConfigureWorkflowResponse r=previewPrevious(f,"inactive",tree(22,root,assignee,previous));
            List<String> leaf=warningsWith(r,"the previous_status condition at path [2]");
            assertEquals(operator+r.getWarnings(),1,leaf.size());
            assertTrue(leaf.get(0),leaf.get(0).contains("(22)"));
            assertTrue(leaf.get(0),leaf.get(0).contains("is satisfied only when the issue has left status 'Open' (1) at least once before")
                    && leaf.get(0).contains("The result for the transition is determined by the group operators of the tree")
                    && leaf.get(0).contains("this condition may not be satisfied even when inverted"));
            assertTrue(operator+r.getWarnings(),warningsWith(r,"): available only when").isEmpty());
            assertTrue(operator+r.getWarnings(),warningsWith(r,"the transition is unavailable even when inverted").isEmpty());
            List<String> plugin=warningsWith(r,"previous_status is evaluated by the Control plugin");
            assertEquals(1,plugin.size());
            assertTrue(plugin.get(0),plugin.get(0).contains("this condition may not be satisfied; the result for the transition is determined by the group operators of the tree"));
        }
    }
    private static void assertNoClaimThatAGroupOrTheTransitionFails(String text) {
        for(String claim:List.of("fails","not proceed","transition is unavailable","transition is then unavailable","makes the transition unavailable","unavailable for everyone","unavailable only when"))
            assertFalse(claim+" in "+text,text.contains(claim));
    }
    @Test public void aPreviousStatusLeafSaysOnlyWhatHoldsForItselfWhateverTheGroupsAroundIt() {
        TreeNode assignee=treeRow(1,"LEAF",null,"only_assignee",new Parameters(null,null,null,null,null,null,null));
        for(String shape:List.of("or-over-and","and-over-or"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            ConfigureWorkflowResponse r;String path;
            if(shape.equals("or-over-and")) {
                path="path [2, 1]";
                r=previewPrevious(f,"inactive",tree(22,treeRow(0,"GROUP","OR",null,null),assignee,treeRow(1,"GROUP","AND",null,null),
                        treeRow(3,"LEAF",null,"previous_status",new Parameters(null,null,null,null,null,"1","ANY_PREVIOUS")),
                        treeRow(3,"LEAF",null,"only_reporter",new Parameters(null,null,null,null,null,null,null))));
            } else {
                path="path [1, 1]";
                r=previewPrevious(f,"inactive",tree(22,treeRow(0,"GROUP","AND",null,null),treeRow(1,"GROUP","OR",null,null),
                        treeRow(2,"LEAF",null,"previous_status",new Parameters(null,null,null,null,null,"1","ANY_PREVIOUS")),
                        treeRow(2,"LEAF",null,"only_assignee",new Parameters(null,null,null,null,null,null,null)),
                        treeRow(1,"LEAF",null,"only_reporter",new Parameters(null,null,null,null,null,null,null))));
            }
            String everything=String.join("\n",r.getWarnings())+"\n"+r.getTransitions().get(0).get("conditionSemantics");
            List<String> leaf=warningsWith(r,"the previous_status condition at "+path);
            assertEquals(shape+r.getWarnings(),1,leaf.size());
            assertTrue(leaf.get(0),leaf.get(0).contains("this condition may not be satisfied even when inverted")
                    && leaf.get(0).contains("The result for the transition is determined by the group operators of the tree"));
            assertNoClaimThatAGroupOrTheTransitionFails(everything);
        }
    }
    @Test public void aPreviousStatusConditionIsAddedToATransitionWithoutConditionsAndAStatusOutsideTheVersionIsOnlyWarnedAbout() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            ConfigureWorkflowResponse r=previewPrevious(f,"inactive",adding(22,previous("2","ANY_PREVIOUS",null)));
            assertEquals(List.of("ADD_CONDITION: 22 previous_status statusId 2 'In Progress' mode ANY_PREVIOUS"),lines(r,"ADD_CONDITION"));
            List<String> outside=warningsWith(r,"is not a step of this workflow version");
            assertEquals(r.getWarnings().toString(),List.of("Status 'In Progress' (2) is not a step of this workflow version; the history is checked by status ID anyway (for example, issues migrated from another workflow)."),outside);
            ConditionNode root=conditionsOf(r,22);
            assertEquals("AND",root.getOperator());assertEquals(List.of("PREVIOUS_STATUS"),root.getChildren().stream().map(ConditionNode::getKind).toList());
            assertEquals(Boolean.FALSE,root.getChildren().get(0).getInverted());
            verify(f.gate,never()).conditionStatus();verify(f.gate,never()).status();
        }
    }
    @Test public void aPreviousStatusConditionIsRefusedBeforeAnyWriteWhenItsRequestOrTargetCannotTakeIt() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            String before=DescriptorFacts.definition(f.main.get(PS));
            Object[][] cases={
                {adding(21,previous("abc","ANY_PREVIOUS",null)),"VALIDATION_ERROR"},
                {adding(21,previous("","ANY_PREVIOUS",null)),"VALIDATION_ERROR"},
                {adding(21,previous("1234567890123456789","ANY_PREVIOUS",null)),"VALIDATION_ERROR"},
                {adding(21,previous(null,"ANY_PREVIOUS",null)),"VALIDATION_ERROR"},
                {adding(21,previous("1",null,null)),"VALIDATION_ERROR"},
                {adding(21,previous("1","LAST",null)),"VALIDATION_ERROR"},
                {adding(21,previous("1","any_previous",null)),"VALIDATION_ERROR"},
                {adding(21,new Condition("previous_status",new Parameters(null,"admins",null,null,null,"1","ANY_PREVIOUS"))),"VALIDATION_ERROR"},
                {adding(21,new Condition("previous_status",new Parameters(null,null,List.of("Developers"),null,null,"1","ANY_PREVIOUS"))),"VALIDATION_ERROR"},
                {adding(21,new Condition("previous_status",new Parameters(null,null,null,null,List.of("alice"),"1","ANY_PREVIOUS"))),"VALIDATION_ERROR"},
                {adding(21,new Condition("previous_status",new Parameters(List.of("assignee"),null,null,null,null,"1","ANY_PREVIOUS"))),"VALIDATION_ERROR"},
                {adding(21,previous("999","ANY_PREVIOUS",null)),"UNKNOWN_STATUS"},
                {adding(1,previous("1","ANY_PREVIOUS",null)),"UNSUPPORTED_DESCRIPTOR"},
                {adding(24,previous("1","ANY_PREVIOUS",null)),"UNSUPPORTED_DESCRIPTOR"},
                {adding(25,previous("1","ANY_PREVIOUS",null)),"UNSUPPORTED_DESCRIPTOR"},
                {adding(26,previous("1","ANY_PREVIOUS",true)),"VALIDATION_ERROR"},
                {adding(23,previous("1","IMMEDIATELY_PREVIOUS",true)),"VALIDATION_ERROR"},
                {adding(21,previous("1","ANY_PREVIOUS",false),previous("1","ANY_PREVIOUS",true)),"VALIDATION_ERROR"},
                {adding(21,previous("1","ANY_PREVIOUS",true),previous("1","ANY_PREVIOUS",false)),"VALIDATION_ERROR"},
                {adding(21,new Condition("group",new Parameters(null,"admins",null,null,null,"1",null))),"VALIDATION_ERROR"},
                {adding(21,new Condition("group",new Parameters(null,"admins",null,null,null,null,"ANY_PREVIOUS"))),"VALIDATION_ERROR"},
                {adding(21,new Condition("project_role",new Parameters(null,null,List.of("Developers"),null,null,"1",null))),"VALIDATION_ERROR"},
                {adding(21,new Condition("only_reporter",new Parameters(null,null,null,null,null,null,"ANY_PREVIOUS"))),"VALIDATION_ERROR"},
                {adding(21,new Condition("users",new Parameters(null,null,null,null,List.of("alice"),"1",null))),"VALIDATION_ERROR"},
                {adding(21,new Condition("user_in_fields",new Parameters(List.of("assignee"),null,null,null,null,null,"ANY_PREVIOUS"))),"VALIDATION_ERROR"},
            };
            for(Object[] c:cases) {
                failedWithoutWrites(f,f.existing(PS,"ACTIVE",List.of((TransitionRule)c[0])),(String)c[1]);
                assertEquals(before,DescriptorFacts.definition(f.main.get(PS)));
            }
            for(Validator validator:List.of(new Validator("required_fields",new Parameters(List.of("description"),null,null,null,null,"1",null)),
                    new Validator("required_fields",new Parameters(List.of("description"),null,null,null,null,null,"ANY_PREVIOUS")),
                    new Validator("comment_required",new Parameters(null,null,null,null,null,"1","ANY_PREVIOUS")))) {
                failedWithoutWrites(f,f.existing(PS,"ACTIVE",List.of(new TransitionRule(null,21,null,null,null,null, null,List.of(validator),null,null))),"VALIDATION_ERROR");
            }
        }
    }
    @Test public void theOppositeInversionIsRefusedAgainstTheOtherConditionsOfTheTransitionOnlyWhenStatusAndModeAreTheSame() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            ConfigureWorkflowResponse other=previewPrevious(f,"inactive",adding(26,previous("1","IMMEDIATELY_PREVIOUS",true)));
            assertEquals(List.of("PREVIOUS_STATUS","PREVIOUS_STATUS"),conditionsOf(other,26).getChildren().stream().map(ConditionNode::getKind).toList());
            ConfigureWorkflowResponse status=previewPrevious(f,"inactive",adding(26,previous("2","ANY_PREVIOUS",true)));
            assertNotNull(status.getPlanId());
            ConfigureWorkflowResponse same=f.preview(f.existing(PS,"ACTIVE",List.of(adding(26,previous("1","ANY_PREVIOUS",false)))));
            assertEquals(same.getMessage(),"UNCHANGED",same.getStatus());assertNull(same.getPlanId());
            assertTrue(same.getDiff().toString(),lines(same,"ADD_CONDITION").isEmpty());
        }
    }
    @Test public void aRemovedPreviousStatusConditionIsPreviewedWithItsStatusAndModeInEveryModeAndNeighboursStay() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld(mode)) {
            String v=version(mode),fp=f.conditionNode(PS,v,23,2).getFingerprint();
            ConfigureWorkflowResponse r=previewPrevious(f,mode,dropping(23,f.removeCondition(PS,v,23,2)));
            assertEquals(mode,List.of("REMOVE_CONDITION: 23 path [2] PREVIOUS_STATUS fingerprint "+fp+" effect WIDENS statusId 1 mode IMMEDIATELY_PREVIOUS"),lines(r,"REMOVE_CONDITION"));
            assertEquals(1,warningsWith(r,"widens").size());
            ConditionNode root=conditionsOf(r,23);
            assertEquals(List.of("GROUP","PROJECT_ROLE"),root.getChildren().stream().map(ConditionNode::getKind).toList());
        }
    }
}
