package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.bc.ServiceOutcome;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.util.SimpleErrorCollection;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import org.junit.Test;
import ru.rasulov.common.impl.undo.JournalOperation;
import ru.rasulov.workflow.api.dto.StatusDefinition;
import ru.rasulov.workflow.api.dto.TransitionDefinition;
import ru.rasulov.workflow.api.dto.configure.*;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Native boundary and composite-plan behavior; Jira managers mutate a real descriptor store rather than echo input. */
public class WorkflowConfigurationNativeTest {
    static ConfigureWorkflowRequest combined(WorkflowConfigurationFixture f,String name) {
        return new ConfigureWorkflowRequest(true,f.createGraph(name),null,
                List.of(new NewScreen("form","Workflow form",null,List.of("description","assignee"))),
                List.of(new TransitionRule("start",null,new ScreenChoice("SET",null,null,"form"),null,null,null, null,
                        List.of(new Validator("comment_required",null),new Validator("required_fields",new Parameters(List.of("description"),null,null,null, null, null, null))),
                        new Conditions("AND",List.of(new Condition("group",new Parameters(null,"admins",null,null, null, null, null)),
                                new Condition("project_role",new Parameters(null,null,List.of("Developers"),false, null, null, null)))),null)),null);
    }
    static TransitionRule fields(int id,String... fields) { return new TransitionRule(null,id,null,null,null,null, null,List.of(new Validator("required_fields",new Parameters(Arrays.asList(fields),null,null,null, null, null, null))),null,null); }
    static void existingGraph(WorkflowConfigurationFixture f,String name,boolean active) {
        WorkflowConfigurationPlan plan=f.planner.plan(new ConfigureWorkflowRequest(true,f.createGraph(name),null,null,null,null),f.journalFixture.currentActor.get());
        assertEquals("WOULD_CREATE",plan.response.getStatus());f.putWorkflow(name,plan.descriptor,active);
    }
    @SuppressWarnings("unchecked") static List<Map<String,Object>> steps(ConfigureWorkflowResponse result){return (List<Map<String,Object>>)result.getExecution().get("steps");}
    static Map<String,Object> step(ConfigureWorkflowResponse result,String key){return steps(result).stream().filter(s->key.equals(s.get("key"))).findFirst().orElseThrow();}
    private static void allUntouchedAfter(ConfigureWorkflowResponse result,String key) {
        boolean after=false;for(Map<String,Object> item:steps(result)) {if(after)assertEquals(item.toString(),"NOT_ATTEMPTED",item.get("writeStatus"));if(key.equals(item.get("key")))after=true;}
        assertTrue("Expected receipt key "+key,after);
    }
    @Test public void oneCreatePlanWritesBothRulesAndOneScreenAndReadsEveryNativeStepBack() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(combined(f,"Configured"));
            assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());assertNotNull(preview.getPlanId());assertTrue(f.nativeCalls.isEmpty());
            ConfigureWorkflowResponse saved=f.apply(preview);
            assertEquals(saved.getMessage(),"CREATED",saved.getStatus());assertEquals("SUCCESS",saved.getOutcome());assertEquals("ACTIVE",saved.getTargetVersion());
            ActionDescriptor action=DescriptorFacts.locate(f.main.get("Configured")).get(11).action();
            List<RequiredFieldsDescriptor.Entry> validators=RequiredFieldsDescriptor.scan(action);
            assertEquals(2,validators.size());assertTrue(validators.get(0).commentRequired());assertEquals(List.of("description"),validators.get(1).fieldIds());
            assertEquals("fieldscreen",action.getView());assertEquals(1,f.screenStore.size());
            assertNotNull(f.screens.getFieldScreen(Long.valueOf(DescriptorFacts.meta(action).get(DescriptorFacts.SCREEN_META))));
            assertEquals(DescriptorFacts.meta(action).get(DescriptorFacts.SCREEN_META),saved.getTransitions().stream().filter(t->Integer.valueOf(11).equals(t.get("actionId"))).findFirst().orElseThrow().get("screenId"));
            assertEquals("AND",action.getRestriction().getConditionsDescriptor().getType());assertEquals(2,action.getRestriction().getConditionsDescriptor().getConditions().size());
            assertEquals(List.of("screen","tab","field","field","workflow-copy","workflow-save"),f.nativeCalls);
            for(Map<String,Object> item:steps(saved)){assertEquals(item.toString(),"APPLIED",item.get("writeStatus"));assertEquals(item.toString(),"MATCH",item.get("verification"));}
        }
    }
    @Test public void nativeCopyAndSaveStampsDoNotBlockTheConfirmedGraphAndRules() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            assertFalse(f.main.get(JiraWorkflow.DEFAULT_WORKFLOW_NAME).getMetaAttributes().containsKey("jira.updated.date"));
            ConfigureWorkflowResponse result=f.apply(f.preview(combined(f,"NativeStamps")));
            assertEquals(result.getMessage(),"CREATED",result.getStatus());
            assertEquals("MATCH",step(result,"workflow-copy").get("verification"));
            assertEquals("MATCH",step(result,"workflow-save").get("verification"));
            WorkflowDescriptor saved=f.main.get("NativeStamps");
            assertEquals("admin",saved.getMetaAttributes().get("jira.update.author.key"));
            assertNotNull(saved.getMetaAttributes().get("jira.updated.date"));
            ActionDescriptor action=DescriptorFacts.locate(saved).get(11).action();
            assertEquals("Start",action.getName());assertEquals(2,RequiredFieldsDescriptor.scan(action).size());
            assertEquals("fieldscreen",action.getView());assertEquals(2,action.getRestriction().getConditionsDescriptor().getConditions().size());
            assertEquals(1,Collections.frequency(f.nativeCalls,"workflow-copy"));
            assertEquals(1,Collections.frequency(f.nativeCalls,"workflow-save"));
        }
    }
    @Test public void nonStampMetadataChangedDuringNativeCopyStillStopsBeforeGraphSave() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(combined(f,"ChangedCopy"));
            f.afterNative=key->{if(key.equals("workflow-copy"))f.main.get("ChangedCopy").getMetaAttributes().put("external","changed");};
            ConfigureWorkflowResponse result=f.apply(preview);
            assertEquals("PARTIAL",result.getStatus());
            assertEquals("APPLIED",step(result,"workflow-copy").get("writeStatus"));
            assertEquals("MISMATCH",step(result,"workflow-copy").get("verification"));
            assertEquals("NOT_ATTEMPTED",step(result,"workflow-save").get("writeStatus"));
            assertFalse(f.nativeCalls.contains("workflow-save"));
        }
    }
    @Test public void sharedScreenKeyCreatesOneScreenForLocalAndGlobalTransition() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            WorkflowDefinition graph=new WorkflowDefinition("Shared","",f.createGraph("Shared").getStatuses(),"Open",List.of(
                    new TransitionDefinition("start","Start","Open",false,"In Progress",null,null),
                    new TransitionDefinition("again","Again",null,true,"Open",null,null)));
            ScreenChoice choice=new ScreenChoice("SET",null,null,"one");
            ConfigureWorkflowRequest request=new ConfigureWorkflowRequest(true,graph,null,List.of(new NewScreen("one","Shared form","",List.of("description"))),List.of(
                    new TransitionRule("start",null,choice,null,null,null, null,List.of(),null,null),new TransitionRule("again",null,choice,null,null,null, null,List.of(),null,null)),null);
            ConfigureWorkflowResponse result=f.apply(f.preview(request));assertEquals(result.getMessage(),"CREATED",result.getStatus());assertEquals(1,f.screenStore.size());
            Map<Integer,DescriptorFacts.Located> actions=DescriptorFacts.locate(f.main.get("Shared"));
            assertEquals(DescriptorFacts.meta(actions.get(11).action()).get(DescriptorFacts.SCREEN_META),DescriptorFacts.meta(actions.get(21).action()).get(DescriptorFacts.SCREEN_META));
            assertEquals(1,Collections.frequency(f.nativeCalls,"screen"));
        }
    }
    @Test public void inactiveAndBothDraftModesSaveTheSameFinalDescriptorAndReportActualTargetVersion() {
        for(String mode:List.of("inactive","new-draft","existing-draft"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",!mode.equals("inactive"));
            if(mode.equals("existing-draft"))f.drafts.put("Existing",WorkflowConfigurationFixture.copy(f.main.get("Existing")));
            String original=DescriptorFacts.definition(f.main.get("Existing"));
            ConfigureWorkflowResponse preview=f.preview(f.existing("Existing",mode.equals("existing-draft")?"DRAFT":"ACTIVE",List.of(fields(11,"description"))));
            ConfigureWorkflowResponse result=f.apply(preview);
            assertEquals(result.getMessage(),mode.equals("inactive")?"UPDATED_INACTIVE":"DRAFT_SAVED",result.getStatus());assertEquals(mode.equals("inactive")?"ACTIVE":"DRAFT",result.getTargetVersion());
            WorkflowDescriptor saved=(mode.equals("inactive")?f.main:f.drafts).get("Existing");
            assertEquals(List.of("description"),RequiredFieldsDescriptor.scan(DescriptorFacts.locate(saved).get(11).action()).get(0).fieldIds());
            if(!mode.equals("inactive"))assertEquals(original,DescriptorFacts.definition(f.main.get("Existing")));
            assertEquals(mode.equals("new-draft")?1:0,Collections.frequency(f.nativeCalls,"draft"));
        }
    }
    @Test public void errorsInTheLastRuleCannotCreateEvenTheFirstStandaloneObject() {
        for(String bad:List.of("group","role","field","screen","plugin","version","comment"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest base=combined(f,"Invalid");TransitionRule good=base.transitionRules().get(0),last;
            switch(bad) {
                case "group" -> last=new TransitionRule("start",null,good.screen(),null,null,null, null,good.addValidators(),new Conditions("AND",List.of(new Condition("group",new Parameters(null,"missing",null,null, null, null, null)))),null);
                case "role" -> last=new TransitionRule("start",null,good.screen(),null,null,null, null,good.addValidators(),new Conditions("AND",List.of(new Condition("project_role",new Parameters(null,null,List.of("missing"),null, null, null, null)))),null);
                case "field" -> last=new TransitionRule("start",null,good.screen(),null,null,null, null,List.of(new Validator("required_fields",new Parameters(List.of("missing"),null,null,null, null, null, null))),good.addConditions(),null);
                case "screen" -> last=new TransitionRule("start",null,new ScreenChoice("SET","999",null,null),null,null,null, null,good.addValidators(),good.addConditions(),null);
                case "plugin" -> {ScriptRunnerStatus missing=new ScriptRunnerStatus(false,false,null,false,"missing");when(f.gate.status()).thenReturn(missing);when(f.gate.conditionStatus()).thenReturn(missing);last=good;}
                case "version" -> {ScriptRunnerStatus old=new ScriptRunnerStatus(true,true,"9.46.1",false,"unsupported");when(f.gate.status()).thenReturn(old);when(f.gate.conditionStatus()).thenReturn(old);last=good;}
                default -> last=new TransitionRule("start",null,null,null,null,null, null,List.of(new Validator("comment_required",null)),null,null);
            }
            ConfigureWorkflowRequest request=new ConfigureWorkflowRequest(true,base.create(),null,bad.equals("comment")?null:base.newScreens(),List.of(last),null);
            ConfigureWorkflowResponse result=f.preview(request);assertEquals(bad+": "+result.getMessage(),"FAILED",result.getStatus());assertNull(result.getPlanId());assertTrue(f.nativeCalls.isEmpty());assertTrue(f.screenStore.isEmpty());assertFalse(f.main.containsKey("Invalid"));
        }
    }
    @Test public void externalDependenciesChangingAfterPreviewAlwaysFailBeforeAnyNativeCall() {
        List<Consumer<WorkflowConfigurationFixture>> changes=List.of(
                f->f.orderable("description","Renamed description"),
                f->when(f.statusStore.get("1").getDescription()).thenReturn("changed"),
                f->when(f.groups.getUsersInGroupCount(f.groups.getGroup("admins"))).thenReturn(0),
                f->when(f.roles.getProjectRole(10000L).getName()).thenReturn("Renamed role"),
                f->{ScriptRunnerStatus changed=new ScriptRunnerStatus(true,true,"9.46.1",false,"changed");when(f.gate.status()).thenReturn(changed);when(f.gate.conditionStatus()).thenReturn(changed);},
                f->f.main.get(JiraWorkflow.DEFAULT_WORKFLOW_NAME).getMetaAttributes().put("external","changed template"),
                f->f.main.put("Changed",WorkflowConfigurationFixture.copy(f.main.get(JiraWorkflow.DEFAULT_WORKFLOW_NAME))));
        for(int i=0;i<changes.size();i++)try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(combined(f,"Changed"));assertNotNull(preview.getMessage(),preview.getPlanId());changes.get(i).accept(f);
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("dependency "+i+": "+result.getMessage(),"PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
        }
    }
    @Test public void sourceRevisionIncludesDraftAppearanceChangeAndDisappearance() {
        for(String mutation:List.of("appears","changes","disappears"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",true);
            if(!mutation.equals("appears"))f.drafts.put("Existing",WorkflowConfigurationFixture.copy(f.main.get("Existing")));
            ConfigureWorkflowResponse preview=f.preview(f.existing("Existing",mutation.equals("appears")?"ACTIVE":"DRAFT",List.of(fields(11,"description"))));assertNotNull(preview.getMessage(),preview.getPlanId());
            if(mutation.equals("disappears"))f.drafts.remove("Existing");
            else {f.drafts.put("Existing",WorkflowConfigurationFixture.copy(f.main.get("Existing")));f.drafts.get("Existing").getMetaAttributes().put("external","change");}
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
        }
    }
    @Test public void repeatedPlanningHasStableFingerprintIncludingAllRuleFunctionIds() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest request=combined(f,"Stable");WorkflowConfigurationPlan a=f.planner.plan(request,f.journalFixture.currentActor.get()),b=f.planner.plan(request,f.journalFixture.currentActor.get());
            assertNotNull(a.response.getMessage(),a.fingerprint);assertEquals(a.fingerprint,b.fingerprint);assertEquals(a.after,b.after);
        }
    }
    @Test public void eachNativeBoundaryStopsForwardOnlyAndRetainsEveryUntouchedStep() {
        for(String boundary:List.of("screen","tab","field","workflow-copy","workflow-save"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(combined(f,"Boundary"));
            f.beforeNative=key->{if(boundary.equals(key))throw new IllegalStateException("injected "+boundary);};
            ConfigureWorkflowResponse result=f.apply(preview);String receipt=boundary.equals("screen")?"screen:0":boundary.equals("tab")?"tab:0":boundary.equals("field")?"field:0:0":boundary;
            assertEquals(boundary+": "+result.getMessage(),boundary.equals("screen")?"UNKNOWN":"PARTIAL",result.getStatus());
            assertEquals("UNKNOWN",step(result,receipt).get("writeStatus"));assertEquals("NOT_CHECKED",step(result,receipt).get("verification"));allUntouchedAfter(result,receipt);assertRulesNotDeclaredSaved(result);
            assertEquals(boundary.equals("screen")?0:1,f.screenStore.size());assertTrue("No rollback",!f.screenStore.isEmpty() || boundary.equals("screen"));
            verify(f.screens,never()).removeFieldScreen(anyLong());
        }
    }
    @Test public void cancellationBetweenNativeStepsRetainsConfirmedWritesAndStopsForward() throws Exception {
        for (String boundary : List.of("screen", "tab", "field", "workflow-copy")) {
            try (WorkflowConfigurationFixture f = new WorkflowConfigurationFixture()) {
                ConfigureWorkflowResponse preview = f.preview(combined(f, "Cancelled"));
                f.afterNative = key -> {
                    if (boundary.equals(key)) {
                        try {
                            JournalOperation operation = f.journalFixture.entityManager.find(JournalOperation.class)[0];
                            f.journalFixture.journal.cancel(operation.getOperationKey(), "admin", false);
                        } catch (Exception e) { throw new IllegalStateException(e); }
                    }
                };

                ConfigureWorkflowResponse result = f.apply(preview);

                assertEquals(result.getMessage(), "CANCELLED", result.getErrorCode());
                assertEquals("PARTIAL", result.getStatus());
                String receipt = boundary.equals("screen") ? "screen:0" : boundary.equals("tab") ? "tab:0"
                        : boundary.equals("field") ? "field:0:0" : boundary;
                assertEquals("APPLIED", step(result, receipt).get("writeStatus"));
                assertEquals("MATCH", step(result, receipt).get("verification"));
                allUntouchedAfter(result, receipt);
                assertEquals(result.getExecution(), f.journalFixture.journal.getOperation(
                        f.journalFixture.entityManager.find(JournalOperation.class)[0].getOperationKey(), "admin").get("execution"));
                assertRulesNotDeclaredSaved(result);
                assertEquals(1, f.screenStore.size());
                verify(f.screens, never()).removeFieldScreen(anyLong());
                assertEquals(boundary.equals("workflow-copy"), f.main.containsKey("Cancelled"));
            }
        }
    }

    @Test public void exceptionAfterCopyKeepsUnknownWithoutRecoveringTheIdByName() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,f.createGraph("UnknownCopy"),null,null,null,null));
            f.afterNative=key->{if(key.equals("workflow-copy"))throw new IllegalStateException("lost native return");};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("UNKNOWN",result.getStatus());assertTrue(f.main.containsKey("UnknownCopy"));
            assertEquals("UNKNOWN",step(result,"workflow-copy").get("writeStatus"));assertFalse(step(result,"workflow-copy").containsKey("id"));assertEquals("NOT_ATTEMPTED",step(result,"workflow-save").get("writeStatus"));
        }
    }
    private static void assertRulesNotDeclaredSaved(ConfigureWorkflowResponse result) {
        assertTrue("Planned transitions must not look saved: "+result.getTransitions(),result.getTransitions().isEmpty());
        assertTrue("A planned diff must not look saved: "+result.getDiff(),result.getDiff().isEmpty());
        for(Map<String,Object> object:result.getObjects())assertTrue("Only receipt-backed objects remain: "+object,List.of("STATUS","SCREEN").contains(object.get("kind")));
        assertTrue(result.getMessage(),result.getMessage().contains("not confirmed as saved"));
    }
    @Test public void draftFailureAndSaveFailureDescribeTheDraftWithoutClaimingItsRulesWereSaved() {
        for(String boundary:List.of("draft","workflow-save"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",true);String original=DescriptorFacts.definition(f.main.get("Existing"));
            ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(fields(11,"description"))));
            f.afterNative=key->{if(key.equals(boundary))throw new IllegalStateException("lost return");};
            assertFalse("The preview described rules to be saved",preview.getTransitions().isEmpty());assertFalse(preview.getDiff().isEmpty());
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(boundary.equals("draft")?"UNKNOWN":"PARTIAL",result.getStatus());
            assertEquals("UNKNOWN",step(result,boundary).get("writeStatus"));assertEquals(original,DescriptorFacts.definition(f.main.get("Existing")));assertTrue(f.drafts.containsKey("Existing"));
            if(boundary.equals("draft"))assertEquals("NOT_ATTEMPTED",step(result,"workflow-save").get("writeStatus"));
            assertRulesNotDeclaredSaved(result);
        }
    }
    @Test public void provenStatusRefusalIsFailedButAnExceptionAfterStatusWriteIsUnknownAndNeverRetried() {
        for(boolean refusal:List.of(true,false))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            WorkflowDefinition graph=new WorkflowDefinition("NewStatus","",List.of(new StatusDefinition("Open",null,null),new StatusDefinition("Review","IN_PROGRESS","new status")),"Open",List.of(new TransitionDefinition("review","Review","Open",false,"Review",null,null)));
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,graph,null,null,null,null));assertNotNull(preview.getMessage(),preview.getPlanId());
            if(refusal) {ServiceOutcome<Status> invalid=mock(ServiceOutcome.class);when(invalid.isValid()).thenReturn(false);when(invalid.getErrorCollection()).thenReturn(new SimpleErrorCollection());doReturn(invalid).when(f.statusService).createStatus(any(),anyString(),anyString(),anyString(),any());}
            else f.afterNative=key->{if(key.equals("status"))throw new IllegalStateException("lost status return");};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(refusal?"FAILED":"UNKNOWN",result.getStatus());assertEquals(refusal?"FAILED":"UNKNOWN",step(result,"status:1").get("writeStatus"));
            assertFalse(step(result,"status:1").containsKey("id"));allUntouchedAfter(result,"status:1");verify(f.statusService,times(1)).createStatus(any(),anyString(),anyString(),anyString(),any());
        }
    }
    @Test public void successfulSaveWithoutReadBackIsAppliedUnavailableAndPartialNotSuccess() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",false);ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(fields(11,"description"))));
            f.afterNative=key->{if(key.equals("workflow-save"))when(f.manager.getWorkflow("Existing")).thenThrow(new IllegalStateException("read unavailable"));};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("PARTIAL",result.getStatus());assertEquals("APPLIED",step(result,"workflow-save").get("writeStatus"));assertEquals("UNAVAILABLE",step(result,"workflow-save").get("verification"));
        }
    }
    @Test public void mismatchingReadBackNeverClaimsSuccessAndDoesNotCompensate() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",false);ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(fields(11,"description"))));
            f.afterNative=key->{if(key.equals("workflow-save"))f.main.get("Existing").getMetaAttributes().put("external","different");};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("PARTIAL",result.getStatus());assertEquals("APPLIED",step(result,"workflow-save").get("writeStatus"));assertEquals("MISMATCH",step(result,"workflow-save").get("verification"));assertEquals(1,Collections.frequency(f.nativeCalls,"workflow-save"));
        }
    }
    @Test public void nativeIntentAndConfirmationAreDurableBeforeCallAndBeforeReadBack() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",false);ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(fields(11,"description"))));
            AtomicBoolean insideNative=new AtomicBoolean(),confirmedBeforeRead=new AtomicBoolean();
            f.beforeNative=key->{if(key.equals("workflow-save")){assertEquals("UNKNOWN",persistedStep(f,"workflow-save").get("writeStatus"));insideNative.set(true);}};
            f.afterNative=key->{if(key.equals("workflow-save"))when(f.manager.getWorkflow("Existing")).thenAnswer(c->{if(insideNative.get()){assertEquals("APPLIED",persistedStep(f,"workflow-save").get("writeStatus"));confirmedBeforeRead.set(true);}return workflow("Existing",f.main.get("Existing"));});};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"UPDATED_INACTIVE",result.getStatus());assertTrue(confirmedBeforeRead.get());
        }
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> persistedStep(WorkflowConfigurationFixture f,String key) {
        try {JournalOperation[] operations=f.journalFixture.entityManager.find(JournalOperation.class);assertEquals(1,operations.length);Map<String,Object> operation=f.journalFixture.journal.getOperation(operations[0].getOperationKey(),"admin");List<Map<String,Object>> items=(List<Map<String,Object>>)((Map<String,Object>)operation.get("execution")).get("steps");return items.stream().filter(s->key.equals(s.get("key"))).findFirst().orElseThrow();}catch(Exception e){throw new IllegalStateException(e);}
    }
    private static JiraWorkflow workflow(String name,WorkflowDescriptor descriptor){JiraWorkflow workflow=mock(JiraWorkflow.class);when(workflow.getName()).thenReturn(name);when(workflow.getDescriptor()).thenReturn(WorkflowConfigurationFixture.copy(descriptor));return workflow;}
    @Test public void allFourSharedLocksSerializeParallelAppliesAndSecondPlanBecomesStale() throws Exception {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",false);ConfigureWorkflowRequest request=f.existing("Existing","ACTIVE",List.of(fields(11,"description")));
            ConfigureWorkflowResponse first=f.preview(request),second=f.preview(request);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AtomicInteger saves=new AtomicInteger();
            f.beforeNative=key->{if(key.equals("workflow-save")){saves.incrementAndGet();entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("not released");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}}};
            ExecutorService clients=Executors.newFixedThreadPool(2);
            try {Future<ConfigureWorkflowResponse> one=clients.submit(()->f.apply(first));assertTrue(entered.await(10,TimeUnit.SECONDS));Future<ConfigureWorkflowResponse> two=clients.submit(()->f.apply(second));assertEquals(1,saves.get());release.countDown();assertEquals("UPDATED_INACTIVE",one.get(10,TimeUnit.SECONDS).getStatus());assertEquals("PREVIEW_STALE",two.get(10,TimeUnit.SECONDS).getErrorCode());assertEquals(1,saves.get());}
            finally{release.countDown();clients.shutdownNow();clients.awaitTermination(10,TimeUnit.SECONDS);}
            assertTrue(f.journalFixture.lockNames().containsAll(List.of("ru.rasulov.control.assign-workflow","ru.rasulov.control.create-custom-fields","ru.rasulov.control.create-standalone-screen","ru.rasulov.control.create-workflow")));
        }
    }
    @Test public void individualBoundsAndReceiptCapacityAreValidatedWithoutWrites() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            List<String> fifty=new ArrayList<>();for(int i=0;i<50;i++){String id="customfield_"+i;f.orderable(id,"Field "+i);fifty.add(id);}
            ConfigureWorkflowRequest request=new ConfigureWorkflowRequest(true,f.createGraph("Fifty"),null,List.of(new NewScreen("form","Fifty",null,fifty)),List.of(new TransitionRule("start",null,new ScreenChoice("SET",null,null,"form"),null,null,null, null,List.of(new Validator("required_fields",new Parameters(fifty,null,null,null, null, null, null))),null,null)),null);
            ConfigureWorkflowResponse boundary=f.preview(request);assertEquals(boundary.getMessage(),"WOULD_CREATE",boundary.getStatus());assertNotNull(boundary.getPlanId());
            List<String> over=new ArrayList<>(fifty);f.orderable("customfield_51","51");over.add("customfield_51");
            ConfigureWorkflowRequest excess=new ConfigureWorkflowRequest(true,request.create(),null,List.of(new NewScreen("form","Too many",null,over)),request.transitionRules(),null);
            assertEquals("VALIDATION_ERROR",f.preview(excess).getErrorCode());assertTrue(f.nativeCalls.isEmpty());
            WorkflowConfigurationPlan plan=f.planner.plan(request,f.journalFixture.currentActor.get());assertNotNull(plan.fingerprint);assertTrue(WorkflowSnapshotsBytes(plan.execution())<32*1024);
            plan.steps.clear();String escaped="\u0001".repeat(32*1024);plan.step(escaped,"SCREEN");try{plan.reserveReceiptSize();fail("receipt overflow");}catch(WorkflowConfigurationPlan.ConfigurationFailure expected){assertEquals("VALIDATION_ERROR",expected.code);}
        }
    }
    @Test public void maximumScreenLayoutExecutesAll522NativeBoundariesAndStoresLosslesslyBelow32KiB() throws Exception {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            List<String> fields=new ArrayList<>();for(int i=0;i<50;i++){String id="customfield_"+i;f.orderable(id,"Field "+i);fields.add(id);}
            List<TransitionDefinition> transitions=new ArrayList<>();List<NewScreen> screens=new ArrayList<>();List<TransitionRule> rules=new ArrayList<>();
            for(int i=0;i<10;i++){
                String key="s"+i;transitions.add(new TransitionDefinition(key,"Start "+i,"Open",false,"In Progress",null,null));
                screens.add(new NewScreen(key,"Form "+i,null,fields));rules.add(new TransitionRule(key,null,new ScreenChoice("SET",null,null,key),null,null,null, null,null,null,null));
            }
            WorkflowDefinition graph=new WorkflowDefinition("Maximum","all boundaries",f.createGraph("Maximum").getStatuses(),"Open",transitions);
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,graph,null,screens,rules,null));
            assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());assertNotNull(preview.getPlanId());assertTrue(f.nativeCalls.isEmpty());
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"CREATED",result.getStatus());
            assertEquals(522,f.nativeCalls.size());assertEquals(522,steps(result).size());assertEquals(10,f.screenStore.size());
            for(Map<String,Object> item:steps(result)){assertEquals("APPLIED",item.get("writeStatus"));assertEquals("MATCH",item.get("verification"));assertNotNull(item.get("id"));}
            assertTrue("The expanded receipt is not subject to the storage cap",WorkflowSnapshotsBytes(result.getExecution())>32*1024);
            String encoded=ru.rasulov.common.impl.undo.WorkflowReceiptCodec.write(result.getExecution());
            assertTrue(ru.rasulov.common.impl.undo.WorkflowReceiptCodec.bytes(encoded)<=32*1024);
            assertEquals(result.getExecution(),ru.rasulov.common.impl.undo.WorkflowReceiptCodec.read(encoded));
            JournalOperation operation=f.journalFixture.entityManager.find(JournalOperation.class)[0];
            assertEquals(result.getExecution(),f.journalFixture.journal.getOperation(operation.getOperationKey(),"admin").get("execution"));
        }
    }
    @Test public void longCyrillicKeysAtEveryMaximumNeverGrowTheEncodedReceiptAndStayReadableThroughObjects() throws Exception {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            List<String> fields=new ArrayList<>();for(int i=0;i<50;i++){String id="customfield_"+i;f.orderable(id,"Field "+i);fields.add(id);}
            List<StatusDefinition> statuses=new ArrayList<>();for(int i=0;i<30;i++)statuses.add(new StatusDefinition("Статус "+i,"TO_DO",null));
            List<TransitionDefinition> transitions=new ArrayList<>();List<NewScreen> screens=new ArrayList<>();List<TransitionRule> rules=new ArrayList<>();
            for(int i=0;i<100;i++){
                String key=("переход-"+i+"-").concat("ж".repeat(100));
                transitions.add(new TransitionDefinition(key,"Переход "+i,"Статус "+(i%30),false,"Статус "+((i%30+1+i/30)%30),null,null));
                if(i<10){
                    String screenKey=("экран-ревью-"+i+"-").concat("я".repeat(100));
                    screens.add(new NewScreen(screenKey,"Форма "+i,null,fields));rules.add(new TransitionRule(key,null,new ScreenChoice("SET",null,null,screenKey),null,null,null, null,null,null,null));
                }
            }
            WorkflowDefinition graph=new WorkflowDefinition("Максимум","all maximums",statuses,"Статус 0",transitions);
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,graph,null,screens,rules,null));
            assertEquals(preview.getMessage(),"WOULD_CREATE",preview.getStatus());assertNotNull(preview.getPlanId());assertTrue(f.nativeCalls.isEmpty());
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"CREATED",result.getStatus());
            assertEquals(30+520+2,steps(result).size());assertEquals(steps(result).size(),f.nativeCalls.size());assertEquals(10,f.screenStore.size());
            for(Map<String,Object> item:steps(result)){
                assertTrue(item.toString(),item.get("key").toString().matches("status:\\d+|screen:\\d+|tab:\\d+|field:\\d+:\\d+|workflow-copy|workflow-save"));
                assertEquals("APPLIED",item.get("writeStatus"));assertEquals("MATCH",item.get("verification"));
            }
            String encoded=ru.rasulov.common.impl.undo.WorkflowReceiptCodec.write(result.getExecution());
            assertTrue(ru.rasulov.common.impl.undo.WorkflowReceiptCodec.bytes(encoded)<=32*1024);
            assertEquals(result.getExecution(),ru.rasulov.common.impl.undo.WorkflowReceiptCodec.read(encoded));
            JournalOperation operation=f.journalFixture.entityManager.find(JournalOperation.class)[0];
            assertEquals(result.getExecution(),f.journalFixture.journal.getOperation(operation.getOperationKey(),"admin").get("execution"));
            // The ordinal in a step key is recoverable: the n-th requested screen is the object whose receiptKey is screen:n.
            int found=0;
            for(Map<String,Object> object:result.getObjects()) if("SCREEN".equals(object.get("kind"))) {
                assertEquals("screen:"+found,object.get("receiptKey"));assertEquals(screens.get(found).key(),object.get("key"));found++;
            }
            assertEquals(10,found);
        }
    }
    @Test public void returnedNativeWriteWithMissingOrThrowingIdIsDurablyAppliedUnavailableAndNeverContinues() {
        for(boolean throwing:List.of(false,true))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,f.createGraph("NoId"),null,null,null,null));
            f.afterNative=key->{if(key.equals("workflow-copy")) {
                if(throwing)when(f.delegator.findByCondition(eq("Workflow"),any(),any(),any())).thenThrow(new IllegalStateException("x".repeat(300)));
                else {org.ofbiz.core.entity.GenericValue row=mock(org.ofbiz.core.entity.GenericValue.class);when(row.getLong("id")).thenReturn(null);when(f.delegator.findByCondition(eq("Workflow"),any(),any(),any())).thenReturn(List.of(row));}
            }};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals(result.getMessage(),"PARTIAL",result.getStatus());
            Map<String,Object> copied=step(result,"workflow-copy");assertEquals("APPLIED",copied.get("writeStatus"));assertEquals("UNAVAILABLE",copied.get("verification"));assertFalse(copied.containsKey("id"));
            assertTrue(copied.get("error").toString().length()<=ru.rasulov.common.impl.undo.WorkflowReceiptCodec.ERROR_LENGTH);
            assertEquals(copied,persistedStep(f,"workflow-copy"));assertEquals("NOT_ATTEMPTED",step(result,"workflow-save").get("writeStatus"));
            assertTrue(f.main.containsKey("NoId"));assertEquals(List.of("workflow-copy"),f.nativeCalls);
        }
    }
    @Test public void copiedWorkflowReadBackIncludesTheConfirmedDescriptionAndStopsOnItsMismatch() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowResponse preview=f.preview(new ConfigureWorkflowRequest(true,f.createGraph("CopyDescription"),null,null,null,null));
            f.afterNative=key->{if(key.equals("workflow-copy"))f.main.get("CopyDescription").getMetaAttributes().put("jira.description","not the confirmed description");};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("PARTIAL",result.getStatus());assertEquals("APPLIED",step(result,"workflow-copy").get("writeStatus"));
            assertEquals("MISMATCH",step(result,"workflow-copy").get("verification"));assertEquals("NOT_ATTEMPTED",step(result,"workflow-save").get("writeStatus"));
        }
    }
    @Test public void mainChangesDuringOwnDraftCreationAreNeverAcceptedAsAnExpectedDependency() {
        try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            existingGraph(f,"Existing",true);ConfigureWorkflowResponse preview=f.preview(f.existing("Existing","ACTIVE",List.of(fields(11,"description"))));
            f.afterNative=key->{if(key.equals("draft"))f.main.get("Existing").getMetaAttributes().put("external","changed active main");};
            ConfigureWorkflowResponse result=f.apply(preview);assertEquals("PARTIAL",result.getStatus());assertEquals("PREVIEW_STALE",result.getErrorCode());
            assertEquals("APPLIED",step(result,"draft").get("writeStatus"));assertEquals("MATCH",step(result,"draft").get("verification"));
            assertEquals("NOT_ATTEMPTED",step(result,"workflow-save").get("writeStatus"));assertTrue(f.drafts.containsKey("Existing"));
            assertTrue(RequiredFieldsDescriptor.scan(DescriptorFacts.locate(f.drafts.get("Existing")).get(11).action()).isEmpty());
        }
    }
    @Test public void everyNativeObjectKindStopsWithAppliedUnavailableWhenItsReadBackCannotBeRead() {
        for(String boundary:List.of("status","screen","tab","field","workflow-copy","draft","workflow-save"))try(WorkflowConfigurationFixture f=new WorkflowConfigurationFixture()) {
            ConfigureWorkflowRequest request;
            if(boundary.equals("draft") || boundary.equals("workflow-save")) {
                existingGraph(f,"Readback",boundary.equals("draft"));request=f.existing("Readback","ACTIVE",List.of(fields(11,"description")));
            } else if(boundary.equals("status")) {
                WorkflowDefinition graph=new WorkflowDefinition("Readback","",List.of(new StatusDefinition("Open",null,null),new StatusDefinition("Review","IN_PROGRESS","review")),"Open",List.of(new TransitionDefinition("review","Review","Open",false,"Review",null,null)));
                request=new ConfigureWorkflowRequest(true,graph,null,null,null,null);
            } else request=combined(f,"Readback");
            ConfigureWorkflowResponse preview=f.preview(request);assertNotNull(preview.getMessage(),preview.getPlanId());
            f.afterNative=key->{if(boundary.equals(key)) {
                if(boundary.equals("status"))when(f.statusManager.getStatus(anyString())).thenThrow(new IllegalStateException("status read-back unavailable"));
                else if(List.of("screen","tab","field").contains(boundary))when(f.screens.getFieldScreen(anyLong())).thenThrow(new IllegalStateException("screen read-back unavailable"));
                else if(boundary.equals("draft"))when(f.manager.getDraftWorkflow("Readback")).thenThrow(new IllegalStateException("draft read-back unavailable"));
                else when(f.manager.getWorkflow("Readback")).thenThrow(new IllegalStateException("workflow read-back unavailable"));
            }};
            ConfigureWorkflowResponse result=f.apply(preview);String receipt=switch(boundary){case "status"->"status:1";case "screen"->"screen:0";case "tab"->"tab:0";case "field"->"field:0:0";default->boundary;};
            assertEquals(boundary+": "+result.getMessage(),"PARTIAL",result.getStatus());assertEquals("APPLIED",step(result,receipt).get("writeStatus"));assertNotNull(step(result,receipt).get("id"));
            assertEquals("UNAVAILABLE",step(result,receipt).get("verification"));allUntouchedAfter(result,receipt);assertEquals(1,Collections.frequency(f.nativeCalls,boundary));
        }
    }
    private static int WorkflowSnapshotsBytes(Object value){return ru.rasulov.workflow.impl.undo.WorkflowSnapshots.json(value).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;}

    // ---- GH-3: removal of transition validators, written through the real XML converters and read back --------------
    private static ActionDescriptor act(WorkflowDescriptor descriptor,int id){return DescriptorFacts.locate(descriptor).get(id).action();}
    private static List<String> xmls(WorkflowDescriptor descriptor,int id){return RequiredFieldsDescriptor.scan(act(descriptor,id)).stream().map(e->DescriptorFacts.xml(e.validator())).toList();}
    private static ConfigureWorkflowResponse applied(WorkflowConfigurationFixture f,String mode,TransitionRule... rules) {
        f.nativeCalls.clear();
        ConfigureWorkflowResponse preview=f.preview(f.existing(WorkflowConfigurationFixture.RM,WorkflowConfigurationFixture.version(mode),List.of(rules)));
        assertEquals(preview.getMessage(),"WOULD_CHANGE",preview.getStatus());assertNotNull(preview.getPlanId());assertTrue(f.nativeCalls.isEmpty());
        ConfigureWorkflowResponse saved=f.apply(preview);assertEquals(saved.getMessage(),"SUCCESS",saved.getOutcome());return saved;
    }
    @Test public void removedValidatorsAreGoneFromTheSavedDescriptorAndEveryOtherValidatorKeepsItsXmlAndOrderInEveryMode() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld(mode)) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(WorkflowConfigurationFixture.RM));
            String v=WorkflowConfigurationFixture.version(mode),read=WorkflowConfigurationFixture.savedVersion(mode),commentFingerprint=f.validator(WorkflowConfigurationFixture.RM,v,21,2).getFingerprint();
            applied(f,mode,WorkflowConfigurationPlannerTest.removing(21,List.of(f.remove(WorkflowConfigurationFixture.RM,v,21,3),f.remove(WorkflowConfigurationFixture.RM,v,21,1))));
            WorkflowDescriptor saved=f.saved(mode);
            assertEquals(mode,List.of(xmls(original,21).get(1)),xmls(saved,21));
            for(Integer id:DescriptorFacts.locate(original).keySet()) if(id!=21) assertEquals(mode+" action "+id,DescriptorFacts.xml(act(original,id)),DescriptorFacts.xml(act(saved,id)));
            ru.rasulov.workflow.api.dto.edit.WorkflowValidatorsView view=new WorkflowValidatorReaderImpl(f.journalFixture.guard,f.inspector,f.fields,f.screens,f.gate).read(WorkflowConfigurationFixture.RM,read);
            var remaining=view.getTransitions().stream().filter(t->t.getActionId()==21).findFirst().orElseThrow().getValidators();
            assertEquals(1,remaining.size());assertEquals(1,remaining.get(0).getPosition());assertEquals("COMMENT_REQUIRED",remaining.get(0).getKind());assertEquals(commentFingerprint,remaining.get(0).getFingerprint());
            if(!mode.equals("inactive")) assertEquals("the active version is untouched",DescriptorFacts.definition(original),DescriptorFacts.definition(f.main.get(WorkflowConfigurationFixture.RM)));
        }
    }
    @Test public void eachKindIsRemovedByItsOwnPlanAndTheOthersAreKept() {
        for(int position=1;position<=3;position++)try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            List<String> before=xmls(f.main.get(WorkflowConfigurationFixture.RM),21),expected=new ArrayList<>(before);expected.remove(position-1);
            applied(f,"inactive",WorkflowConfigurationPlannerTest.removing(21,List.of(f.remove(WorkflowConfigurationFixture.RM,"ACTIVE",21,position))));
            assertEquals("position "+position,expected,xmls(f.main.get(WorkflowConfigurationFixture.RM),21));
        }
    }
    @Test public void initialAndGlobalTransitionsLoseTheirValidatorsToo() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            List<String> initial=xmls(f.main.get(WorkflowConfigurationFixture.RM),1),global=xmls(f.main.get(WorkflowConfigurationFixture.RM),31);
            applied(f,"inactive",WorkflowConfigurationPlannerTest.removing(1,List.of(f.remove(WorkflowConfigurationFixture.RM,"ACTIVE",1,1))),
                    WorkflowConfigurationPlannerTest.removing(31,List.of(f.remove(WorkflowConfigurationFixture.RM,"ACTIVE",31,2))));
            assertEquals(List.of(initial.get(1)),xmls(f.main.get(WorkflowConfigurationFixture.RM),1));assertEquals(List.of(global.get(0)),xmls(f.main.get(WorkflowConfigurationFixture.RM),31));
        }
    }
    @Test public void partialRemovalRewritesOnlyTheFieldListAndRemovingTheRestRemovesTheValidator() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            var original=RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),22)).get(0).validator();
            Map<String,String> args=new LinkedHashMap<>();for(Object key:original.getArgs().keySet())args.put((String)key,(String)original.getArgs().get(key));
            TransitionRule first=WorkflowConfigurationPlannerTest.removing(22,null,"customfield_SP");
            applied(f,"inactive",first);
            var after=RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),22));
            assertEquals(1,after.size());assertEquals(List.of("customfield_X"),after.get(0).fieldIds());
            Map<String,String> expected=new LinkedHashMap<>(args);expected.put("FIELD_REQUIRED_FIELDS","customfield_X");
            assertEquals(expected,new LinkedHashMap<>(after.get(0).validator().getArgs()));
            assertEquals("the argument order is kept",new ArrayList<>(args.keySet()),new ArrayList<>(after.get(0).validator().getArgs().keySet()));
            assertEquals("the same request is stale after it was applied","VALIDATION_ERROR",f.preview(f.existing(WorkflowConfigurationFixture.RM,"ACTIVE",List.of(first))).getErrorCode());
            applied(f,"inactive",WorkflowConfigurationPlannerTest.removing(22,null,"customfield_X"));
            assertTrue(RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),22)).isEmpty());
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            applied(f,"inactive",WorkflowConfigurationPlannerTest.removing(22,null,"customfield_SP","customfield_X"));
            assertTrue(RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),22)).isEmpty());
        }
    }
    @Test public void aFieldIsRemovedFromBothUnconditionalValidatorsAndTheSecondKeepsItsOtherField() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            applied(f,"inactive",WorkflowConfigurationPlannerTest.removing(23,null,"customfield_SP"));
            var after=RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),23));
            assertEquals(1,after.size());assertEquals(List.of("customfield_X"),after.get(0).fieldIds());assertEquals(1,after.get(0).position());
            assertEquals(ValidatorFixtures.ID_2,after.get(0).validator().getArgs().get("FIELD_FUNCTION_ID"));
        }
    }
    @Test public void oneAtomicPlanReplacesAValidatorAddsCommentRequiredAndChangesTheScreenAndSurvivesTheXmlRoundTrip() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(WorkflowConfigurationFixture.RM));
            TransitionRule replace=new TransitionRule(null,28,new ScreenChoice("SET","77",null,null),List.of(f.remove(WorkflowConfigurationFixture.RM,"ACTIVE",28,1)),null,null, null,List.of(new Validator("comment_required",null)),null,null);
            ConfigureWorkflowResponse preview=f.preview(f.existing(WorkflowConfigurationFixture.RM,"ACTIVE",List.of(replace)));
            assertEquals(preview.getMessage(),"WOULD_CHANGE",preview.getStatus());assertTrue(f.nativeCalls.isEmpty());
            ConfigureWorkflowResponse saved=f.apply(preview);assertEquals(saved.getMessage(),"UPDATED_INACTIVE",saved.getStatus());assertEquals(List.of("workflow-save"),f.nativeCalls);
            ActionDescriptor action=act(f.main.get(WorkflowConfigurationFixture.RM),28);
            var after=RequiredFieldsDescriptor.scan(action);
            assertEquals(2,after.size());assertEquals(xmls(original,28).get(1),DescriptorFacts.xml(after.get(0).validator()));assertTrue(after.get(1).commentRequired());
            assertEquals("77",DescriptorFacts.meta(action).get(DescriptorFacts.SCREEN_META));assertEquals("fieldscreen",action.getView());
            assertEquals(DescriptorFacts.definition(f.main.get(WorkflowConfigurationFixture.RM)),DescriptorFacts.definition(WorkflowConfigurationFixture.copy(f.main.get(WorkflowConfigurationFixture.RM))));
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            f.orderable("customfield_X","Extra");
            TransitionRule swap=new TransitionRule(null,28,null,null,List.of("customfield_SP"),null, null,List.of(new Validator("required_fields",new Parameters(List.of("customfield_X"),null,null,null,null, null, null))),null,null);
            ConfigureWorkflowResponse preview=f.preview(f.existing(WorkflowConfigurationFixture.RM,"ACTIVE",List.of(swap)));
            assertEquals(preview.getMessage(),"WOULD_CHANGE",preview.getStatus());assertEquals("UPDATED_INACTIVE",f.apply(preview).getStatus());
            var after=RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),28));
            assertEquals(2,after.size());assertFalse(after.get(0).requiredFields());
            assertEquals(List.of("customfield_X"),after.get(1).fieldIds());assertFalse(after.get(1).conditional());
        }
    }
    @Test public void aValidatorChangedBetweenPreviewAndApplyMakesThePlanStaleWithoutAWrite() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.removalWorld("inactive")) {
            TransitionRule rule=WorkflowConfigurationPlannerTest.removing(21,List.of(f.remove(WorkflowConfigurationFixture.RM,"ACTIVE",21,1)));
            ConfigureWorkflowResponse preview=f.preview(f.existing(WorkflowConfigurationFixture.RM,"ACTIVE",List.of(rule)));assertNotNull(preview.getMessage(),preview.getPlanId());
            f.mutateWorkflowSource(WorkflowConfigurationFixture.RM,d->ValidatorFixtures.validators(act(d,21)).get(0).getArgs().put("FIELD_REQUIRED_FIELDS","assignee"));
            ConfigureWorkflowResponse result=f.apply(preview);
            assertEquals(result.getMessage(),"PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
            assertEquals(3,RequiredFieldsDescriptor.scan(act(f.main.get(WorkflowConfigurationFixture.RM),21)).size());
            ConfigureWorkflowResponse again=f.preview(f.existing(WorkflowConfigurationFixture.RM,"ACTIVE",List.of(rule)));
            assertEquals(again.getMessage(),"VALIDATION_ERROR",again.getErrorCode());assertNull(again.getPlanId());
        }
    }

    // ---- GH-4: removal of transition conditions, written through the real XML converters and read back --------------
    private static final String CW=WorkflowConfigurationFixture.CW;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON=new com.fasterxml.jackson.databind.ObjectMapper();
    private static String json(Object value){try{return JSON.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    /** Jira writes a group of one without a type and reads it as AND. */
    private static String operatorOf(com.opensymphony.workflow.loader.ConditionsDescriptor group){String type=group.getType();return type==null || type.isEmpty()?"AND":type;}
    private static List<String> conditionXmls(WorkflowDescriptor descriptor,int id) {
        List<String> xml=new ArrayList<>();
        for(Object child:act(descriptor,id).getRestriction().getConditionsDescriptor().getConditions()) xml.add(DescriptorFacts.xml((com.opensymphony.workflow.util.XMLizable)child));
        return xml;
    }
    private static ConfigureWorkflowResponse appliedConditions(WorkflowConfigurationFixture f,String version,TransitionRule... rules) {
        f.nativeCalls.clear();
        ConfigureWorkflowResponse preview=f.preview(f.existing(CW,version,List.of(rules)));
        assertEquals(preview.getMessage(),"WOULD_CHANGE",preview.getStatus());assertNotNull(preview.getPlanId());assertTrue(f.nativeCalls.isEmpty());
        ConfigureWorkflowResponse saved=f.apply(preview);assertEquals(saved.getMessage(),"SUCCESS",saved.getOutcome());return preview;
    }
    private static void assertNormalGroup(com.opensymphony.workflow.loader.ConditionsDescriptor group) {
        assertTrue("no empty group",group.getConditions()!=null && !group.getConditions().isEmpty());
        if(group.getConditions().size()>1) assertTrue("a group of several is AND or OR: "+group.getType(),"AND".equals(group.getType()) || "OR".equals(group.getType()));
        for(Object child:group.getConditions()) if(child instanceof com.opensymphony.workflow.loader.ConditionsDescriptor nested) assertNormalGroup(nested);
    }
    /** The saved tree is in normal form, survives Jira's XML round trip unchanged, and is what the preview showed and get_workflow_conditions reads. */
    private static void assertConditionsSaved(WorkflowConfigurationFixture f,String savedVersion,WorkflowDescriptor saved,ConfigureWorkflowResponse preview,int... ids) {
        for(int id:ids) {
            ActionDescriptor action=act(saved,id);
            if(action.getRestriction()!=null) {assertNotNull("a restriction needs a root",action.getRestriction().getConditionsDescriptor());assertNormalGroup(action.getRestriction().getConditionsDescriptor());}
            WorkflowDescriptor reloaded=WorkflowConfigurationFixture.copy(saved);
            assertEquals(DescriptorFacts.definition(saved),DescriptorFacts.definition(reloaded));
            assertEquals("action "+id,json(ConditionDescriptors.read(action,x->null)),json(ConditionDescriptors.read(act(reloaded,id),x->null)));
            Object stored=f.conditions(CW,savedVersion).getTransitions().stream().filter(t->t.getActionId()==id).findFirst().orElseThrow().getRoot();
            Object previewed=preview.getTransitions().stream().filter(t->Integer.valueOf(id).equals(t.get("actionId"))).findFirst().orElseThrow().get("conditions");
            assertEquals("action "+id+": the preview shows what is read after the apply",json(stored),json(previewed));
        }
    }
    private static void assertOtherActionsUntouched(WorkflowDescriptor original,WorkflowDescriptor saved,Integer... changed) {
        Set<Integer> skip=new HashSet<>(Arrays.asList(changed));
        for(Integer id:DescriptorFacts.locate(original).keySet()) if(!skip.contains(id)) assertEquals("action "+id,DescriptorFacts.xml(act(original,id)),DescriptorFacts.xml(act(saved,id)));
    }
    @Test public void aGroupAndThenTheLastConditionAreRemovedSavedAndReadBackInEveryMode() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld(mode)) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            String v=WorkflowConfigurationFixture.version(mode),sv=WorkflowConfigurationFixture.savedVersion(mode);
            ConfigureWorkflowResponse first=appliedConditions(f,v,WorkflowConfigurationPlannerTest.dropping(21,f.removeCondition(CW,v,21,1)));
            WorkflowDescriptor saved=f.savedConditions(mode);
            assertEquals(mode,List.of(conditionXmls(original,21).get(1)),conditionXmls(saved,21));
            assertEquals("a single child sits in an AND group","AND",operatorOf(act(saved,21).getRestriction().getConditionsDescriptor()));
            ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode node=f.conditionNode(CW,sv,21,1);
            assertEquals("PROJECT_ROLE",node.getKind());assertEquals(List.of(1),node.getPath());
            assertConditionsSaved(f,sv,saved,first,21);
            assertOtherActionsUntouched(original,saved,21);
            if(!mode.equals("inactive")) assertEquals("the active version is untouched",DescriptorFacts.definition(original),DescriptorFacts.definition(f.main.get(CW)));

            ConfigureWorkflowResponse second=appliedConditions(f,sv,WorkflowConfigurationPlannerTest.dropping(21,f.removeCondition(CW,sv,21,1)));
            saved=f.savedConditions(mode);
            assertNull(act(saved,21).getRestriction());
            assertFalse(DescriptorFacts.xml(act(saved,21)).contains("restrict-to"));
            assertNull(ConditionDescriptors.read(act(saved,21),x->null));
            assertTrue(second.getDiff().contains("CLEAR_CONDITIONS: 21"));
            assertConditionsSaved(f,sv,saved,second,21);
            assertNull(f.conditions(CW,sv).getTransitions().stream().filter(t->t.getActionId()==21).findFirst().orElseThrow().getRoot());
            assertOtherActionsUntouched(original,saved,21);

            ConfigureWorkflowResponse again=f.preview(f.existing(CW,sv,List.of(WorkflowConfigurationPlannerTest.dropping(21,new RemoveCondition(List.of(1),"0".repeat(64))))));
            assertEquals("a removed address is gone: "+again.getMessage(),"VALIDATION_ERROR",again.getErrorCode());
        }
    }
    @Test public void initialAndGlobalTransitionsLoseTheirConditionsInOnePlan() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(1,f.removeCondition(CW,"ACTIVE",1,1)),
                    WorkflowConfigurationPlannerTest.dropping(32,f.removeCondition(CW,"ACTIVE",32,2)));
            WorkflowDescriptor saved=f.main.get(CW);
            assertEquals(List.of(conditionXmls(original,1).get(1)),conditionXmls(saved,1));
            assertEquals(List.of(conditionXmls(original,32).get(0)),conditionXmls(saved,32));
            assertConditionsSaved(f,"ACTIVE",saved,preview,1,32);
            assertOtherActionsUntouched(original,saved,1,32);
        }
    }
    @Test public void nestedGroupsAreEmptiedNormalizedOrRemovedWholeAndSavedInNormalForm() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            List<String> before=conditionXmls(original,14);
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(14,f.removeCondition(CW,"ACTIVE",14,2,1)));
            var root=act(f.main.get(CW),14).getRestriction().getConditionsDescriptor();
            assertEquals(2,root.getConditions().size());assertEquals(before.get(0),DescriptorFacts.xml((com.opensymphony.workflow.util.XMLizable)root.getConditions().get(0)));
            var inner=(com.opensymphony.workflow.loader.ConditionsDescriptor)root.getConditions().get(1);
            assertEquals("AND",operatorOf(inner));assertEquals(1,inner.getConditions().size());
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,14);
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(14,f.removeCondition(CW,"ACTIVE",14,2,1),f.removeCondition(CW,"ACTIVE",14,2,2)));
            assertEquals(List.of(conditionXmls(original,14).get(0)),conditionXmls(f.main.get(CW),14));
            assertEquals("AND",operatorOf(act(f.main.get(CW),14).getRestriction().getConditionsDescriptor()));
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,14);
            assertOtherActionsUntouched(original,f.main.get(CW),14);
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(14,f.removeCondition(CW,"ACTIVE",14,2)));
            assertEquals(List.of(conditionXmls(original,14).get(0)),conditionXmls(f.main.get(CW),14));
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,14);
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(19,f.removeCondition(CW,"ACTIVE",19,1,2)));
            var nested=(com.opensymphony.workflow.loader.ConditionsDescriptor)act(f.main.get(CW),19).getRestriction().getConditionsDescriptor().getConditions().get(0);
            assertEquals("AND",operatorOf(nested));assertEquals(1,nested.getConditions().size());
            assertEquals(DescriptorFacts.xml((com.opensymphony.workflow.util.XMLizable)((com.opensymphony.workflow.loader.ConditionsDescriptor)act(original,19).getRestriction().getConditionsDescriptor().getConditions().get(0)).getConditions().get(0)),
                    DescriptorFacts.xml((com.opensymphony.workflow.util.XMLizable)nested.getConditions().get(0)));
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,19);
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(33,f.removeCondition(CW,"ACTIVE",33,2,1),f.removeCondition(CW,"ACTIVE",33,2,2)));
            assertEquals("AND",operatorOf(act(f.main.get(CW),33).getRestriction().getConditionsDescriptor()));
            assertEquals(1,act(f.main.get(CW),33).getRestriction().getConditionsDescriptor().getConditions().size());
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,33);
        }
    }
    @Test public void unrecognizedAndScriptConditionsAreRemovedWithoutScriptRunnerAndTheOthersKeepTheirArgumentsAndOrder() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            ScriptRunnerStatus off=new ScriptRunnerStatus(false,false,null,false,"ScriptRunner is disabled");
            when(f.gate.status()).thenReturn(off);when(f.gate.conditionStatus()).thenReturn(off);
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(22,f.removeCondition(CW,"ACTIVE",22,1)),
                    WorkflowConfigurationPlannerTest.dropping(28,f.removeCondition(CW,"ACTIVE",28,1)));
            WorkflowDescriptor saved=f.main.get(CW);
            assertEquals(List.of(conditionXmls(original,22).get(1)),conditionXmls(saved,22));
            assertEquals(List.of(conditionXmls(original,28).get(1)),conditionXmls(saved,28));
            assertConditionsSaved(f,"ACTIVE",saved,preview,22,28);
            assertOtherActionsUntouched(original,saved,22,28);
        }
    }
    @Test public void aRemovedConditionIsReplacedInOnePlanAndAnOrRootTakesTheAddedConditionOnlyAfterTheRemoval() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            Condition role=new Condition("project_role",new Parameters(null,null,List.of("Developers"),null,null, null, null));
            TransitionRule replace=WorkflowConfigurationPlannerTest.swapping(21,List.of(f.removeCondition(CW,"ACTIVE",21,1),f.removeCondition(CW,"ACTIVE",21,2)),role);
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",replace);
            var root=act(f.main.get(CW),21).getRestriction().getConditionsDescriptor();
            assertEquals("AND",operatorOf(root));assertEquals(1,root.getConditions().size());
            assertEquals("10000",((com.opensymphony.workflow.loader.ConditionDescriptor)root.getConditions().get(0)).getArgs().get("FIELD_PROJECT_ROLE_IDS"));
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,21);
            ConfigureWorkflowResponse replay=f.preview(f.existing(CW,"ACTIVE",List.of(replace)));
            assertEquals("the same request is stale after it was applied: "+replay.getMessage(),"VALIDATION_ERROR",replay.getErrorCode());
            assertOtherActionsUntouched(original,f.main.get(CW),21);
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            Condition admins=new Condition("group",new Parameters(null,"admins",null,null,null, null, null));
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.swapping(15,List.of(f.removeCondition(CW,"ACTIVE",15,1),f.removeCondition(CW,"ACTIVE",15,2)),admins));
            var root=act(f.main.get(CW),15).getRestriction().getConditionsDescriptor();
            assertEquals("AND",operatorOf(root));assertEquals(1,root.getConditions().size());
            assertEquals("admins",((com.opensymphony.workflow.loader.ConditionDescriptor)root.getConditions().get(0)).getArgs().get("group"));
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,15);
            assertOtherActionsUntouched(original,f.main.get(CW),15);
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(CW));
            Condition admins=new Condition("group",new Parameters(null,"admins",null,null,null, null, null));
            ConfigureWorkflowResponse preview=appliedConditions(f,"ACTIVE",WorkflowConfigurationPlannerTest.swapping(15,List.of(f.removeCondition(CW,"ACTIVE",15,2)),admins));
            var root=act(f.main.get(CW),15).getRestriction().getConditionsDescriptor();
            assertEquals("AND",operatorOf(root));assertEquals(2,root.getConditions().size());
            assertEquals(conditionXmls(original,15).get(0),conditionXmls(f.main.get(CW),15).get(0));
            assertEquals("admins",((com.opensymphony.workflow.loader.ConditionDescriptor)root.getConditions().get(1)).getArgs().get("group"));
            assertConditionsSaved(f,"ACTIVE",f.main.get(CW),preview,15);
        }
    }
    @Test public void aConditionChangedBetweenPreviewAndApplyMakesThePlanStaleWithoutAWrite() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.conditionsWorld("inactive")) {
            TransitionRule rule=WorkflowConfigurationPlannerTest.dropping(21,f.removeCondition(CW,"ACTIVE",21,1));
            ConfigureWorkflowResponse preview=f.preview(f.existing(CW,"ACTIVE",List.of(rule)));assertNotNull(preview.getMessage(),preview.getPlanId());
            f.mutateWorkflowSource(CW,d->((com.opensymphony.workflow.loader.ConditionDescriptor)act(d,21).getRestriction().getConditionsDescriptor().getConditions().get(0)).getArgs().put("group","Other"));
            ConfigureWorkflowResponse result=f.apply(preview);
            assertEquals(result.getMessage(),"PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
            assertEquals(2,act(f.main.get(CW),21).getRestriction().getConditionsDescriptor().getConditions().size());
            ConfigureWorkflowResponse again=f.preview(f.existing(CW,"ACTIVE",List.of(rule)));
            assertEquals(again.getMessage(),"VALIDATION_ERROR",again.getErrorCode());assertNull(again.getPlanId());
        }
    }

    // ---- GH-58: the previous_status condition ----------------------------------------------------------------------
    private static final String PS=WorkflowConfigurationFixture.PS;
    private static Condition previous(String statusId,String mode){return new Condition("previous_status",new Parameters(null,null,null,null,null,statusId,mode));}
    private static TransitionRule addingPrevious(int id,Condition... added){return new TransitionRule(null,id,null,null,null,null, null,null,new Conditions("AND",List.of(added)),null);}
    private static ConfigureWorkflowResponse appliedPrevious(WorkflowConfigurationFixture f,String version,TransitionRule... rules) {
        f.nativeCalls.clear();
        ConfigureWorkflowResponse preview=f.preview(f.existing(PS,version,List.of(rules)));
        assertEquals(preview.getMessage(),"WOULD_CHANGE",preview.getStatus());assertNotNull(preview.getPlanId());assertTrue(f.nativeCalls.isEmpty());
        ConfigureWorkflowResponse saved=f.apply(preview);assertEquals(saved.getMessage(),"SUCCESS",saved.getOutcome());return preview;
    }
    /** What a saved transition reads as: the tree the preview showed is the one get_workflow_conditions reads, and Jira's XML round trip keeps it. */
    private static void assertPreviousSaved(WorkflowConfigurationFixture f,String savedVersion,WorkflowDescriptor saved,ConfigureWorkflowResponse preview,int id) {
        WorkflowDescriptor reloaded=WorkflowConfigurationFixture.copy(saved);
        assertEquals(DescriptorFacts.definition(saved),DescriptorFacts.definition(reloaded));
        assertEquals(json(ConditionDescriptors.read(act(saved,id),x->null)),json(ConditionDescriptors.read(act(reloaded,id),x->null)));
        Object stored=f.conditions(PS,savedVersion).getTransitions().stream().filter(t->t.getActionId()==id).findFirst().orElseThrow().getRoot();
        Object previewed=preview.getTransitions().stream().filter(t->Integer.valueOf(id).equals(t.get("actionId"))).findFirst().orElseThrow().get("conditions");
        assertEquals("the preview shows what is read after the apply",json(stored),json(previewed));
    }
    @Test public void aPreviousStatusConditionIsSavedAtTheEndOfTheAndRootAndReadBackInEveryModeAndRepeatingTheRequestChangesNothing() {
        for(String mode:List.of("inactive","activeToDraft","draft"))for(String m:List.of("IMMEDIATELY_PREVIOUS","ANY_PREVIOUS"))
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld(mode)) {
            String label=mode+" "+m,v=WorkflowConfigurationFixture.version(mode),sv=WorkflowConfigurationFixture.savedVersion(mode);
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(PS));
            TransitionRule rule=addingPrevious(21,previous("1",m));
            ConfigureWorkflowResponse preview=appliedPrevious(f,v,rule);
            WorkflowDescriptor saved=f.savedPrevious(mode);
            List<com.opensymphony.workflow.loader.ConditionDescriptor> stored=new ArrayList<>();
            for(Object c:act(saved,21).getRestriction().getConditionsDescriptor().getConditions())stored.add((com.opensymphony.workflow.loader.ConditionDescriptor)c);
            assertEquals(label,3,stored.size());
            assertEquals(label,conditionXmls(original,21),conditionXmls(saved,21).subList(0,2));
            Map<Object,Object> args=new HashMap<Object,Object>(stored.get(2).getArgs());
            Object functionId=args.remove("FIELD_FUNCTION_ID");
            assertTrue(label+": "+functionId,functionId instanceof String && !((String)functionId).isEmpty());
            assertEquals(label,Map.of("class.name","com.onresolve.jira.groovy.GroovyCondition",
                    "canned-script","com.onresolve.scriptrunner.canned.jira.workflow.conditions.PreviousStatusCondition",
                    "FIELD_STATUS_ID","1","FIELD_IMMEDIATELY_PREVIOUS",m.equals("IMMEDIATELY_PREVIOUS")?"on":""),args);
            assertEquals(label,"class",stored.get(2).getType());assertEquals(label,"",stored.get(2).getName());assertFalse(label,stored.get(2).isNegate());
            ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode node=f.conditionNode(PS,sv,21,3);
            assertEquals(label,Arrays.asList("PREVIOUS_STATUS","1","Open",m,null,functionId),Arrays.asList(node.getKind(),node.getStatusId(),node.getStatusName(),node.getMode(),node.getInverted(),node.getFunctionId()));
            assertEquals(label,List.of("GROUP","PROJECT_ROLE"),List.of(f.conditionNode(PS,sv,21,1).getKind(),f.conditionNode(PS,sv,21,2).getKind()));
            assertPreviousSaved(f,sv,saved,preview,21);
            assertOtherActionsUntouched(original,saved,21);
            if(!mode.equals("inactive")) assertEquals(label+": the active version is untouched",DescriptorFacts.definition(original),DescriptorFacts.definition(f.main.get(PS)));

            int calls=f.nativeCalls.size();String before=DescriptorFacts.definition(saved);
            ConfigureWorkflowResponse again=f.preview(f.existing(PS,sv,List.of(rule)));
            assertEquals(label+": "+again.getMessage(),"UNCHANGED",again.getStatus());assertNull(again.getPlanId());
            assertTrue(label,again.getDiff().stream().noneMatch(d->d.startsWith("ADD_CONDITION")));
            assertEquals(calls,f.nativeCalls.size());assertEquals(before,DescriptorFacts.definition(f.savedPrevious(mode)));
            long leaves=ConditionDescriptors.leaves(act(f.savedPrevious(mode),21)).stream().filter(c->c.getArgs().containsKey("FIELD_STATUS_ID")).count();
            assertEquals(label,1,leaves);
        }
    }
    @Test public void aTransitionWithoutConditionsGetsANewAndRootAndAStatusOutsideTheVersionIsAddedWithAWarning() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(PS));
            ConfigureWorkflowResponse preview=appliedPrevious(f,"ACTIVE",addingPrevious(22,previous("2","IMMEDIATELY_PREVIOUS")));
            assertTrue(preview.getWarnings().toString(),preview.getWarnings().stream().anyMatch(w->w.contains("'In Progress' (2) is not a step of this workflow version")));
            WorkflowDescriptor saved=f.savedPrevious("inactive");
            assertEquals("AND",operatorOf(act(saved,22).getRestriction().getConditionsDescriptor()));
            assertEquals(1,act(saved,22).getRestriction().getConditionsDescriptor().getConditions().size());
            ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode node=f.conditionNode(PS,"ACTIVE",22,1);
            assertEquals(List.of("PREVIOUS_STATUS","2","In Progress","IMMEDIATELY_PREVIOUS"),List.of(node.getKind(),node.getStatusId(),node.getStatusName(),node.getMode()));
            assertPreviousSaved(f,"ACTIVE",saved,preview,22);
            assertOtherActionsUntouched(original,saved,22);
        }
    }
    @Test public void aStatusRemovedOrRenamedBetweenPreviewAndApplyMakesThePlanStaleWithoutAWrite() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            TransitionRule rule=addingPrevious(21,previous("1","ANY_PREVIOUS"));
            ConfigureWorkflowResponse removed=f.preview(f.existing(PS,"ACTIVE",List.of(rule)));assertNotNull(removed.getMessage(),removed.getPlanId());
            String before=DescriptorFacts.definition(f.main.get(PS));
            f.statusStore.remove("1");
            ConfigureWorkflowResponse result=f.apply(removed);
            assertEquals(result.getMessage(),"PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
            assertEquals(before,DescriptorFacts.definition(f.main.get(PS)));
            ConfigureWorkflowResponse again=f.preview(f.existing(PS,"ACTIVE",List.of(rule)));
            assertEquals(again.getMessage(),"UNKNOWN_STATUS",again.getErrorCode());assertNull(again.getPlanId());
        }
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            ConfigureWorkflowResponse preview=f.preview(f.existing(PS,"ACTIVE",List.of(addingPrevious(21,previous("1","ANY_PREVIOUS")))));assertNotNull(preview.getMessage(),preview.getPlanId());
            when(f.statusStore.get("1").getName()).thenReturn("Reopened");
            ConfigureWorkflowResponse result=f.apply(preview);
            assertEquals(result.getMessage(),"PREVIEW_STALE",result.getErrorCode());assertTrue(f.nativeCalls.isEmpty());
        }
    }
    @Test public void aSavedPreviousStatusConditionKeepsItsAddressWhenTheStatusIsRenamedAndIsRemovedByPathAndFingerprintInEveryMode() {
        for(String mode:List.of("inactive","activeToDraft","draft"))try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld(mode)) {
            String v=WorkflowConfigurationFixture.version(mode),sv=WorkflowConfigurationFixture.savedVersion(mode);
            WorkflowDescriptor original=WorkflowConfigurationFixture.copy(f.main.get(PS));
            ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode node=f.conditionNode(PS,v,23,2);
            assertEquals(List.of("PREVIOUS_STATUS","1","Open","IMMEDIATELY_PREVIOUS"),List.of(node.getKind(),node.getStatusId(),node.getStatusName(),node.getMode()));
            when(f.statusStore.get("1").getName()).thenReturn("Reopened");
            ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode renamed=f.conditionNode(PS,v,23,2);
            assertEquals(mode,"Reopened",renamed.getStatusName());
            assertEquals(mode,List.of(node.getStatusId(),node.getFingerprint(),node.getPath()),List.of(renamed.getStatusId(),renamed.getFingerprint(),renamed.getPath()));

            ConfigureWorkflowResponse preview=appliedPrevious(f,v,WorkflowConfigurationPlannerTest.dropping(23,f.removeCondition(PS,v,23,2)));
            assertEquals(mode,List.of("REMOVE_CONDITION: 23 path [2] PREVIOUS_STATUS fingerprint "+node.getFingerprint()+" effect WIDENS statusId 1 mode IMMEDIATELY_PREVIOUS"),
                    preview.getDiff().stream().filter(d->d.startsWith("REMOVE_CONDITION")).toList());
            WorkflowDescriptor saved=f.savedPrevious(mode);
            assertEquals(mode,List.of(conditionXmls(original,23).get(0),conditionXmls(original,23).get(2)),conditionXmls(saved,23));
            assertEquals(mode,List.of("GROUP","PROJECT_ROLE"),List.of(f.conditionNode(PS,sv,23,1).getKind(),f.conditionNode(PS,sv,23,2).getKind()));
            assertPreviousSaved(f,sv,saved,preview,23);
            assertOtherActionsUntouched(original,saved,23);
        }
    }
    @Test public void anAddedPreviousStatusConditionIsRemovedByItsPathAndFingerprint() {
        try(WorkflowConfigurationFixture f=WorkflowConfigurationFixture.previousStatusWorld("inactive")) {
            appliedPrevious(f,"ACTIVE",addingPrevious(22,previous("1","ANY_PREVIOUS")));
            String fp=f.conditionNode(PS,"ACTIVE",22,1).getFingerprint();
            ConfigureWorkflowResponse preview=appliedPrevious(f,"ACTIVE",WorkflowConfigurationPlannerTest.dropping(22,f.removeCondition(PS,"ACTIVE",22,1)));
            assertEquals(List.of("REMOVE_CONDITION: 22 path [1] PREVIOUS_STATUS fingerprint "+fp+" effect REMOVES_ALL statusId 1 mode ANY_PREVIOUS"),
                    preview.getDiff().stream().filter(d->d.startsWith("REMOVE_CONDITION")).toList());
            assertNull("no restriction is left",act(f.main.get(PS),22).getRestriction());
        }
    }
}
