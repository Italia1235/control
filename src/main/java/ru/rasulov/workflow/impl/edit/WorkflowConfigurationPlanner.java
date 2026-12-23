package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.fields.Field;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenLayoutItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenTab;
import com.atlassian.jira.issue.resolution.Resolution;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowManager;
import com.atlassian.jira.workflow.WorkflowUtil;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.settings.ControlSettingsService;
import ru.rasulov.workflow.api.dto.WorkflowStatusView;
import ru.rasulov.workflow.api.dto.TransitionDefinition;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowResponse;
import ru.rasulov.workflow.api.dto.edit.ValidatorFieldRef;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.impl.*;
import ru.rasulov.workflow.impl.ResolvedWorkflow.WorkflowStatus;
import javax.inject.Inject;
import javax.inject.Named;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.ConfigurationFailure;
import static ru.rasulov.workflow.impl.edit.PlannerSupport.*;

/** Builds one detached final descriptor and fingerprints only the dependencies it actually used. */
@Named
public final class WorkflowConfigurationPlanner {
    private final WorkflowManager workflows;
    private final WorkflowInspector inspector;
    private final WorkflowRequestValidator graphValidator;
    private final WorkflowDescriptorBuilder builder;
    private final ExistingWorkflowMatcher matcher;
    private final StatusCatalog statuses;
    private final ConstantsManager constants;
    private final FieldManager fields;
    private final FieldScreenManager screens;
    private final TransitionScreenCatalog screenCatalog;
    private final ProjectRoleManager roles;
    private final ValidatorFieldPlacement placement;
    private final ActionPlanCodec codec;
    private final ControlSettingsService controlSettings;
    private final PlannerLookups lookups;
    private final StructuralChangesPlanner changes;
    private final ValidatorPlanner validatorRules;
    private final ConditionPlanner conditionRules;
    private final PostFunctionPlanner postFunctionRules;
    @Inject
    public WorkflowConfigurationPlanner(@ComponentImport WorkflowManager workflows, WorkflowInspector inspector,
            WorkflowRequestValidator graphValidator, WorkflowDescriptorBuilder builder, ExistingWorkflowMatcher matcher,
            StatusCatalog statuses, @ComponentImport ConstantsManager constants, @ComponentImport FieldManager fields,
            @ComponentImport FieldScreenManager screens, TransitionScreenCatalog screenCatalog,
            @ComponentImport GroupManager groups, @ComponentImport ProjectRoleManager roles, ScriptRunnerGate gate,
            ValidatorFieldPlacement placement, ActionPlanCodec codec, StepOccupancy occupancy, @ComponentImport UserManager users,
            ControlSettingsService controlSettings) {
        this.workflows=workflows;this.inspector=inspector;this.graphValidator=graphValidator;this.builder=builder;
        this.matcher=matcher;this.statuses=statuses;this.constants=constants;this.fields=fields;this.screens=screens;
        this.screenCatalog=screenCatalog;this.roles=roles;this.placement=placement;this.codec=codec;
        this.controlSettings=controlSettings;
        this.lookups=new PlannerLookups(fields,groups,roles,users,gate);
        this.changes=new StructuralChangesPlanner(inspector,graphValidator,statuses,constants,groups,users,occupancy,lookups);
        this.validatorRules=new ValidatorPlanner(lookups);
        this.conditionRules=new ConditionPlanner(statuses,groups,fields,users,lookups);
        this.postFunctionRules=new PostFunctionPlanner(constants,gate);
    }
    WorkflowConfigurationPlan plan(ConfigureWorkflowRequest request, ApplicationUser user) {
        WorkflowConfigurationPlan p = new WorkflowConfigurationPlan(request,codec);
        try { build(p,user); }
        catch (ConfigurationFailure e) { p.response=ConfigureWorkflowResponse.failed(true,p.name,e.code,e.getMessage()); }
        catch (WorkflowFailureException e) { p.response=ConfigureWorkflowResponse.failed(true,p.name,e.getErrorCode().name(),e.getMessage()); }
        catch (EditFailure e) { p.response=ConfigureWorkflowResponse.failed(true,p.name,e.getCode().name(),e.getMessage()); }
        catch (Exception e) { p.response=ConfigureWorkflowResponse.failed(true,p.name,"JIRA_ERROR","Could not read or round-trip the complete plan: " + e.getMessage()); }
        return p;
    }
    private void build(WorkflowConfigurationPlan p, ApplicationUser user) throws Exception {
        ConfigureWorkflowRequest r=p.request;
        if ((r.create()==null)==(r.existing()==null)) fail("VALIDATION_ERROR","Give exactly one of create or existing.");
        List<TransitionRule> rules=list(r.transitionRules()); List<NewScreen> requestedScreens=list(r.newScreens());
        limit(rules,100,"transitionRules");limit(requestedScreens,10,"newScreens");
        List<String> warnings=new ArrayList<>(), diff=new ArrayList<>();
        List<Map<String,Object>> objects=new ArrayList<>(), transitions=new ArrayList<>();
        Map<String,Integer> keys=new LinkedHashMap<>();
        Set<Integer> originalActions=new HashSet<>(), finalChecks=new LinkedHashSet<>(), structuralScreens=new HashSet<>(), createScreens=new HashSet<>();
        Object consumers=null;
        if (r.create()!=null) {
            p.name=r.create().getName();p.graph=graphValidator.validate(r.create(),user);p.name=p.graph.getName();
            warnings.addAll(p.graph.getWarnings());
            for(int i=0;i<r.create().getTransitions().size();i++) {
                TransitionDefinition transition=r.create().getTransitions().get(i);
                String key=key(transition.getKey(),"transition key");
                int allocated=11+10*i;
                if(keys.put(key,allocated)!=null) fail("VALIDATION_ERROR","Transition key '"+key+"' is repeated.");
                if(transition.getScreen()!=null && !transition.getScreen().isBlank()) createScreens.add(allocated);
            }
            JiraWorkflow existing=findWorkflow(p.name);
            if(existing!=null) {
                if(!rules.isEmpty() || !requestedScreens.isEmpty() || !matcher.differences(p.graph,existing).isEmpty())
                    fail("NAME_CONFLICT","Workflow '"+existing.getName()+"' already exists. Use existing explicitly to configure it, or choose another name.");
                p.name=existing.getName();
                if(!Objects.equals(p.graph.getDescription(),existing.getDescription()==null?"":existing.getDescription()))
                    warnings.add("The existing workflow description differs from the requested description and is left unchanged.");
                p.response=response(p,"EXISTS",null,List.of(),warnings,List.of(),List.of(),null); return;
            }
            p.depend("workflow",()->workflowNameFacts(p.name));
            if(workflows.getWorkflow(JiraWorkflow.DEFAULT_WORKFLOW_NAME)==null) fail("JIRA_ERROR","The built-in template workflow is unavailable.");
            p.depend("template",()->mainFacts(workflows.getWorkflow(JiraWorkflow.DEFAULT_WORKFLOW_NAME)));
            Map<WorkflowStatus,String> ids=new IdentityHashMap<>();
            for(int i=0;i<p.graph.getStatuses().size();i++) {
                WorkflowStatus status=p.graph.getStatuses().get(i);
                p.depend("status:"+i,()->statusFacts(statuses.find(status.getName())));
                ids.put(status,status.isNew()?"LOCAL_STATUS_"+i:status.getExisting().getId());
                if(status.isNew()) { p.step("status:"+i,"STATUS");objects.add(map("kind","STATUS","receiptKey","status:"+i,"name",status.getName(),"category",status.getCategory(),"description",status.getDescription(),"global",true)); }
            }
            for(ResolvedWorkflow.WorkflowTransition t:p.graph.getTransitions()) {
                if("SET".equals(t.getResolution().getAction())) {
                    String id=t.getResolution().getValue();p.depend("resolution:"+id,()->resolutionFacts(constants.getResolution(id)));
                }
                if(t.getScreen()!=null) dependScreen(p,t.getScreen().getId());
            }
            p.descriptor=builder.build(p.graph,ids);p.before="";
            for(int i=0;i<p.graph.getStatuses().size();i++) {
                WorkflowStatus status=p.graph.getStatuses().get(i);
                WorkflowConfigurationPlan.StatusIntent intent=new WorkflowConfigurationPlan.StatusIntent(status,ids.get(status),"status:"+i,"status:"+i,null);
                StructuralChangesPlanner.bindStatus(p,intent);p.statusIntents.add(intent);
            }
            objects.add(map("kind","WORKFLOW","name",p.name,"assigned",false));diff.add("CREATE_WORKFLOW: "+p.name);
        } else {
            Existing existing=r.existing();p.name=nonblank(existing.workflow(),"existing.workflow");
            if(!"ACTIVE".equals(existing.version()) && !"DRAFT".equals(existing.version())) fail("VALIDATION_ERROR","existing.version must be ACTIVE or DRAFT.");
            String revision=nonblank(existing.expectedRevision(),"existing.expectedRevision");
            p.target=EditTarget.resolve(p.name,existing.version(),revision,inspector,workflows);
            if(p.target.refused()) fail(p.target.refusalCode.name(),p.target.refusalMessage);
            p.name=p.target.snapshot.name();p.descriptor=WorkflowUtil.convertXMLtoWorkflowDescriptor(WorkflowUtil.convertDescriptorToXML(p.target.descriptor));p.before=p.target.before;
            p.depend("workflow",()->workflowRevision(p.name));
            p.depend("workflow-main",()->mainFacts(workflows.getWorkflow(p.name)));
            p.depend("consumers",()->inspector.consumers(workflows.getWorkflow(p.name)).fingerprint());
            WorkflowInspector.Consumers found=inspector.consumers(p.target.snapshot.main());
            // A condition tree can open the transition to more people: every project and scheme is shown, not the first ten.
            consumers=rules.stream().anyMatch(rule->rule!=null && rule.conditionTree()!=null)?found.fullView():found.view();
            if(rules.stream().anyMatch(rule->rule!=null && rule.conditionTree()!=null)) refuseUnrepresentableSourceTrees(p);
            if(p.target.mode==EditTarget.Mode.DRAFT_CREATE) objects.add(map("kind","DRAFT","workflow",p.name,"shared",true));
            warnings.add("Workflow changes are shared by every project using this workflow. Control locks do not protect against Jira UI or other plugins.");
            if(p.target.mode!=EditTarget.Mode.INACTIVE_SAVE) warnings.add("The draft is shared by all administrators. Publishing it later affects every project using this workflow; use clone_project_workflows first when only one project should change. No publication or project assignment is performed.");
            originalActions.addAll(DescriptorFacts.locate(p.descriptor).keySet());
            if(existing.changes()!=null) changes.plan(p,existing,user,warnings,objects,diff,keys,finalChecks,structuralScreens);
        }
        for(NewScreen screen:requestedScreens) {
            if(screen==null)fail("VALIDATION_ERROR","newScreens cannot contain null.");
            String key=key(screen.key(),"newScreens.key");String name=nonblank(screen.name(),"newScreens.name");
            if(name.length()>255 || (screen.description()!=null && screen.description().length()>10000)) fail("VALIDATION_ERROR","Screen name or description is too long.");
            xmlText(name);xmlText(screen.description());
            if(p.screens.put(key,screen)!=null) fail("VALIDATION_ERROR","New screen key '"+key+"' is repeated.");
            lookups.fieldIds(p,screen.fieldIds(),50,true);
            // Duplicate names are allowed: occupancy is a warning, never a stale dependency.
            if(!namedScreens(name).isEmpty()) warnings.add("A screen named '"+name+"' already exists. A separate new screen will be created; an identical name does not mean reuse.");
            // Receipt steps are addressed by the ordinal of the screen in newScreens, never by the user's key: the encoded receipt must not grow with key length.
            int ordinal=p.screens.size()-1;
            p.step("screen:"+ordinal,"SCREEN");p.step("tab:"+ordinal,"SCREEN");
            for(int i=0;i<screen.fieldIds().size();i++) p.step("field:"+ordinal+":"+i,"SCREEN");
            objects.add(map("kind","SCREEN","receiptKey","screen:"+ordinal,"key",key,"name",name,"description",screen.description(),"tab","Field Tab","fieldIds",screen.fieldIds()));
        }
        Set<Integer> seen=new HashSet<>(),weakened=new LinkedHashSet<>(),widened=new LinkedHashSet<>(),narrowed=new LinkedHashSet<>(),cleared=new LinkedHashSet<>(),open=new LinkedHashSet<>(),replaced=new LinkedHashSet<>();Set<String> usedScreens=new HashSet<>();
        Set<Integer> removedPost=new LinkedHashSet<>(),postViews=new HashSet<>();
        List<ConditionDescriptors.PreviousStatus> addedPrevious=new ArrayList<>();
        List<String> treeWidening=new ArrayList<>(),treeNotes=new ArrayList<>();Set<Integer> treeActions=new LinkedHashSet<>(),flatAdded=new TreeSet<>();
        for(TransitionRule rule:rules) {
            if(rule==null) fail("VALIDATION_ERROR","transitionRules cannot contain null.");
            int actionId;
            if(r.create()!=null) {
                if(rule.actionId()!=null || rule.transitionKey()==null || !keys.containsKey(rule.transitionKey())) fail("UNKNOWN_TRANSITION","Create rules require an explicitly declared transitionKey, never actionId.");
                actionId=keys.get(rule.transitionKey());
            } else {
                if((rule.transitionKey()==null)==(rule.actionId()==null)) fail("VALIDATION_ERROR","Existing rules require exactly one of actionId or transitionKey.");
                if(rule.transitionKey()!=null) {
                    if(!keys.containsKey(rule.transitionKey())) fail("UNKNOWN_TRANSITION","Unknown local transitionKey '"+rule.transitionKey()+"'.");
                    actionId=keys.get(rule.transitionKey());
                } else {
                    actionId=rule.actionId();
                    if(!originalActions.contains(actionId)) fail("UNKNOWN_TRANSITION","actionId must address a transition in the read workflow version, not an allocated ID.");
                }
            }
            if(!seen.add(actionId)) fail("VALIDATION_ERROR","Only one transitionRules block is allowed per transition.");
            List<RemoveValidator> removals=list(rule.removeValidators());limit(removals,20,"removeValidators");
            List<String> removeFields=list(rule.removeRequiredFields());limit(removeFields,50,"removeRequiredFields");
            List<RemoveCondition> conditionRemovals=list(rule.removeConditions());limit(conditionRemovals,20,"removeConditions");
            List<RemovePostFunction> postRemovals=list(rule.removePostFunctions());limit(postRemovals,20,"removePostFunctions");
            boolean removingValidators=!removals.isEmpty() || !removeFields.isEmpty(),removingConditions=!conditionRemovals.isEmpty(),removingPost=!postRemovals.isEmpty(),removing=removingValidators || removingConditions || removingPost;
            if(removing && (r.create()!=null || rule.transitionKey()!=null)) fail("VALIDATION_ERROR",((removingConditions
                    ?"removeConditions addresses condition nodes that were read with get_workflow_conditions (removeValidators and removeRequiredFields address validators that were read with get_workflow_validators): use existing with the actionId of a transition of that version; a transition created by this request has none."
                    :removingValidators?"removeValidators and removeRequiredFields address validators that were read with get_workflow_validators: use existing with the actionId of a transition of that version; a transition created by this request has none.":"")
                    +(removingPost?" removePostFunctions addresses post-functions that were read with get_workflow_postfunctions: use existing with the actionId of a transition of that version; a transition created by this request has none.":"")).strip());
            DescriptorFacts.Located located=DescriptorFacts.locate(p.descriptor).get(actionId);
            if(located==null) fail("UNKNOWN_TRANSITION","No transition has actionId "+actionId+".");
            ActionDescriptor action=located.action();
            List<Validator> validators=list(rule.addValidators());limit(validators,10,"addValidators");
            List<Condition> conditions=rule.addConditions()==null?List.of():list(rule.addConditions().rules());limit(conditions,10,"addConditions.rules");
            if(rule.addConditions()!=null && (!"AND".equals(rule.addConditions().operator()) || rule.addConditions().rules()==null)) fail("VALIDATION_ERROR","addConditions requires operator AND and rules array.");
            List<PostFunction> postFunctions=list(rule.addPostFunctions());limit(postFunctions,10,"addPostFunctions");
            ConditionTree tree=rule.conditionTree();
            boolean adding=!validators.isEmpty() || !conditions.isEmpty() || tree!=null;
            if(tree!=null && (rule.addConditions()!=null || removingConditions)) fail("VALIDATION_ERROR","Transition "+actionId+" '"+action.getName()+"': conditionTree cannot be combined with addConditions or removeConditions in the same rule. Use conditionTree to give the whole target tree (existing nodes are kept with KEEP), or addConditions/removeConditions separately; a removal is its own plan, read get_workflow_conditions again before the next change.");
            if(located.duplicated() || ((adding || removing || !postFunctions.isEmpty()) && located.kind()==DescriptorFacts.Kind.COMMON)) fail("UNSUPPORTED_DESCRIPTOR","Transition "+actionId+" is duplicated or COMMON and cannot take rules exactly.");
            if(removingValidators) validatorRules.removeValidators(action,actionId,removals,removeFields,validators,diff,warnings,weakened);
            if(removingConditions) conditionRules.removeConditions(action,actionId,conditionRemovals,diff,widened,narrowed,cleared);
            List<PostFunctionDescriptors.Entry> postRemoved=removingPost?postFunctionRules.removePostFunctions(p,located,postRemovals,diff):List.of();
            if(removingPost) removedPost.add(actionId);
            if(rule.screen()!=null && !"KEEP".equals(rule.screen().action())) {
                if(structuralScreens.contains(actionId)) fail("VALIDATION_ERROR","Both existing.changes and transitionRules explicitly set the screen of transition "+actionId+".");
                if(!"SET".equals(rule.screen().action()) && !"CLEAR".equals(rule.screen().action())) fail("VALIDATION_ERROR","screen.action must be SET, CLEAR or KEEP.");
                if(located.kind()==DescriptorFacts.Kind.INITIAL) fail("UNSUPPORTED_DESCRIPTOR","INITIAL has no transition screen.");
                finalChecks.add(actionId);
                ScreenChoice choice=rule.screen();
                if("SET".equals(choice.action()) && (choice.screenId()==null?0:1)+(choice.screenName()==null?0:1)+(choice.screenKey()==null?0:1)!=1) fail("VALIDATION_ERROR","SET requires one screen reference.");
                if("CLEAR".equals(choice.action()) && (choice.screenId()!=null || choice.screenName()!=null || choice.screenKey()!=null)) fail("VALIDATION_ERROR","CLEAR has no screen reference.");
                String id;
                if("CLEAR".equals(choice.action())) {
                    id=null;
                } else if(choice.screenKey()!=null) {
                    if(!p.screens.containsKey(choice.screenKey())) fail("UNKNOWN_SCREEN","Unknown local screen key '"+choice.screenKey()+"'.");
                    usedScreens.add(choice.screenKey());p.screenKeys.put(actionId,choice.screenKey());id="LOCAL_SCREEN_"+UUID.nameUUIDFromBytes(choice.screenKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else {
                    FieldScreen screen=choice.screenId()!=null?screenById(choice.screenId()):screenCatalog.resolve(choice.screenName(),"screenName");
                    id=screen.getId().toString();dependScreen(p,screen.getId());
                    if(choice.screenName()!=null) p.depend("screen-lookup:"+choice.screenName(),()->namedScreens(choice.screenName()));
                }
                WorkflowDescriptorPatcher.applyScreen(action,id,"transition "+actionId
                        +(located.kind()==DescriptorFacts.Kind.COMMON?"; used by steps "+located.sources():""),diff);
            } else if(rule.screen()!=null && (rule.screen().screenId()!=null || rule.screen().screenName()!=null || rule.screen().screenKey()!=null)) fail("VALIDATION_ERROR","KEEP has no screen reference.");
            validatorRules.addValidators(p,action,actionId,validators,diff);
            boolean addsCommentRequired=validators.stream().anyMatch(v->v!=null && "comment_required".equals(v.template()));
            boolean explicitScreen=structuralScreens.contains(actionId) || createScreens.contains(actionId)
                    || (rule.screen()!=null && !"KEEP".equals(rule.screen().action()));
            if(addsCommentRequired && !explicitScreen && located.kind()!=DescriptorFacts.Kind.INITIAL) {
                maybeApplyCommentRequiredSettingScreen(p,located,diff,warnings);
            }
            if(tree!=null) conditionRules.treeConditions(p,located,tree,diff,warnings,treeWidening,treeNotes,addedPrevious,treeActions);
            conditionRules.addConditions(p,located,actionId,conditions,diff,warnings,addedPrevious,flatAdded);
            if(cleared.contains(actionId)) (ConditionDescriptors.hasConditions(action)?replaced:open).add(actionId);
            if(!postFunctions.isEmpty()) postFunctionRules.planPostFunctions(p,located,postFunctions,postRemoved,diff,warnings);
            if(removingPost || !postFunctions.isEmpty()) postViews.add(actionId);
            if(adding) finalChecks.add(actionId);
            transitions.add(transitionView(p,located));
        }
        String draftTail=p.target!=null && (p.target.mode==EditTarget.Mode.DRAFT_CREATE || p.target.mode==EditTarget.Mode.DRAFT_SAVE)
                ?" The change takes effect only after the draft is published with the separate publish_workflow_draft step; there is no automatic rollback.":"";
        if(!addedPrevious.isEmpty()) {
            Set<String> stepStatuses=new HashSet<>();
            for(com.opensymphony.workflow.loader.StepDescriptor step:DescriptorFacts.steps(p.descriptor)) stepStatuses.add(DescriptorFacts.statusId(step));
            Set<String> reported=new HashSet<>();
            for(ConditionDescriptors.PreviousStatus previous:addedPrevious) if(!stepStatuses.contains(previous.statusId()) && reported.add(previous.statusId()))
                warnings.add("Status '"+statuses.findById(previous.statusId()).getName()+"' ("+previous.statusId()+") is not a step of this workflow version; the history is checked by status ID anyway (for example, issues migrated from another workflow).");
        }
        if(!weakened.isEmpty()) warnings.add("Removing validators weakens the checks of transition(s) "+weakened+" for every project that uses or will use this workflow."+draftTail);
        if(!widened.isEmpty()) warnings.add("Removing conditions widens access to transition(s) "+widened+": users that the removed condition(s) kept out can execute them, in every project that uses or will use this workflow."+draftTail);
        if(!narrowed.isEmpty()) warnings.add("Removing a branch of an OR group narrows access to transition(s) "+narrowed+" in every project that uses or will use this workflow."+draftTail);
        if(!open.isEmpty()) warnings.add("Transition(s) "+open+" have no conditions left: everyone whom the permissions of the project allow (Transition Issues) can execute them, in every project that uses or will use this workflow."+draftTail);
        if(!replaced.isEmpty()) warnings.add("All previous conditions of transition(s) "+replaced+" were replaced by the conditions that this plan adds."+draftTail);
        for(String warning:treeWidening) warnings.add(warning+draftTail);
        warnings.addAll(treeNotes);
        if(!removedPost.isEmpty()) warnings.add("Removing post-functions changes what transition(s) "+removedPost+" do on every execution, in every project that uses or will use this workflow (see consumers)."+draftTail);
        for(Integer id:finalChecks) {
            DescriptorFacts.Located located=DescriptorFacts.locate(p.descriptor).get(id);
            if(located!=null) checkFinalScreen(p,located,warnings);
        }
        if(p.graph==null) {
            Set<Integer> included=new HashSet<>();
            for(Map<String,Object> transition:transitions) included.add(((Number)transition.get("actionId")).intValue());
            for(Integer id:finalChecks) if(!included.contains(id) && DescriptorFacts.locate(p.descriptor).containsKey(id)) transitions.add(transitionView(p,DescriptorFacts.locate(p.descriptor).get(id)));
            for(Map<String,Object> transition:transitions) for(Map.Entry<String,Integer> entry:keys.entrySet())
                if(entry.getValue().equals(transition.get("actionId"))) transition.put("transitionKey",entry.getKey());
        }
        if(!usedScreens.equals(p.screens.keySet())) fail("VALIDATION_ERROR","Every newScreens entry must be referenced by screenKey.");
        if(p.graph!=null) {
            transitions.clear();
            for(DescriptorFacts.Located located:DescriptorFacts.locate(p.descriptor).values()) {
                Map<String,Object> view=transitionView(p,located);
                for(Map.Entry<String,Integer> entry:keys.entrySet()) if(entry.getValue()==located.id()) view.put("transitionKey",entry.getKey());
                transitions.add(view);
            }
            consumers=map("projects",List.of(),"schemes",List.of());
        }
        for(Map<String,Object> transition:transitions) {
            int id=((Number)transition.get("actionId")).intValue();
            if(postViews.contains(id)) transition.put("postFunctions",PostFunctionPlanner.postFunctionsView(DescriptorFacts.locate(p.descriptor).get(id).action()));
        }
        if(p.target!=null && r.existing().changes()!=null) {
            WorkflowDescriptor references=WorkflowUtil.convertXMLtoWorkflowDescriptor(WorkflowUtil.convertDescriptorToXML(p.descriptor));
            p.depend("structural-references",()->inspector.referenced(references));
        }
        p.after=DescriptorFacts.definition(p.descriptor);
        try {
            WorkflowDescriptor reloaded=WorkflowUtil.convertXMLtoWorkflowDescriptor(WorkflowUtil.convertDescriptorToXML(p.descriptor));
            String again=DescriptorFacts.definition(reloaded);
            if(!p.after.equals(again)) fail("UNSUPPORTED_DESCRIPTOR","Jira round-trip changes the final descriptor; nothing can be saved exactly.");
            // The XML can be equal while a node the writer does not write is gone, so the tree itself is compared after the round trip.
            for(Integer id:treeActions) {
                ConditionNode saved=ConditionDescriptors.read(DescriptorFacts.locate(p.descriptor).get(id).action(),x->null);
                ConditionNode stored=ConditionDescriptors.read(DescriptorFacts.locate(reloaded).get(id).action(),x->null);
                if(!Objects.equals(saved==null?null:saved.getFingerprint(),stored==null?null:stored.getFingerprint()))
                    fail("UNSUPPORTED_DESCRIPTOR","Jira would not save the condition tree of transition "+id+" as planned (an operator or a node would be lost); nothing can be saved exactly.");
            }
        } catch(ConfigurationFailure e){throw e;} catch(Exception e){fail("UNSUPPORTED_DESCRIPTOR","Jira cannot round-trip the final descriptor: "+e.getMessage());}
        if(p.graph==null && p.before.equals(p.after)) { p.response=response(p,"UNCHANGED",consumers,List.of(),warnings,transitions,List.of(),null);return; }
        if(p.graph!=null) p.step("workflow-copy","WORKFLOW_COPY");
        else if(p.target.mode==EditTarget.Mode.DRAFT_CREATE) p.step("draft","DRAFT");
        p.step("workflow-save","WORKFLOW_SAVE");p.reserveReceiptSize();
        if(!p.screens.isEmpty()) warnings.add("After a partial failure, a newly created standalone screen can remain unassigned or incomplete. There is no automatic rollback or mutation retry.");
        if(treeActions.isEmpty() && transitions.stream().anyMatch(t->t.get("conditions")!=null)) warnings.add("All conditions of an AND root must be satisfied. Conditions narrow access for every project using this workflow, including future projects; group membership is only an observation and may change.");
        else if(!flatAdded.isEmpty()) warnings.add("Conditions added with addConditions to transition(s) "+flatAdded+" must all be satisfied together with the conditions of their AND root, so they narrow access to those transitions only, in every project using this workflow, including future projects; group membership is only an observation and may change. The other condition changes of this plan are described by their own warnings.");
        if(p.graph==null && p.target.mode!=EditTarget.Mode.INACTIVE_SAVE && diff.stream().anyMatch(d->d.startsWith("ADD_POST_FUNCTION"))) warnings.add("Post-functions are saved in the draft of a workflow that every project using it shares; they take effect for all of them only when the draft is published, which is a separate step (publish_workflow_draft). There is no automatic rollback.");
        p.response=response(p,p.graph!=null?"WOULD_CREATE":"WOULD_CHANGE",consumers,diff,warnings,transitions,objects,null);
        p.fingerprint=codec.fingerprint(map("request",r,"dependencies",p.dependencies,"after",p.after,
                "diff",diff,"transitions",transitions,"objects",objects,"consumers",consumers));
    }
    /**
     * The trees the administrator read are those of the stored version. Jira may not keep a group operator when the version is copied for editing
     * (an OR group with one child is written without its type), and the save writes the whole copy, so the condition tree of EVERY transition of the
     * stored version is compared with the first working copy, before any change: {@code DescriptorFacts.definition} does not see such a loss.
     */
    private void refuseUnrepresentableSourceTrees(WorkflowConfigurationPlan p) {
        if(p.target==null) return;
        JiraWorkflow stored="DRAFT".equals(p.request.existing().version())?p.target.snapshot.draft():p.target.snapshot.main();
        if(stored==null) return;
        Map<Integer,DescriptorFacts.Located> copies=DescriptorFacts.locate(p.descriptor);
        for(Map.Entry<Integer,DescriptorFacts.Located> origin:DescriptorFacts.locate(stored.getDescriptor()).entrySet()) {
            DescriptorFacts.Located copy=copies.get(origin.getKey());
            if(copy==null) continue;
            ConditionNode read=ConditionDescriptors.read(origin.getValue().action(),x->null),copied=ConditionDescriptors.read(copy.action(),x->null);
            if(!Objects.equals(read==null?null:read.getFingerprint(),copied==null?null:copied.getFingerprint()))
                fail("UNSUPPORTED_DESCRIPTOR","Transition "+origin.getKey()+" '"+copy.action().getName()+"': Jira does not keep the condition tree of this transition exactly when the workflow is copied for editing (a group operator or a node is lost), and saving writes the whole workflow, so a condition tree cannot be edited in this workflow safely and nothing is changed.");
        }
    }
    private ConfigureWorkflowResponse response(WorkflowConfigurationPlan p,String status,Object consumers,List<String> diff,List<String> warnings,List<Map<String,Object>> transitions,List<Map<String,Object>> objects,Map<String,Object> execution) {
        List<WorkflowStatusView> views=new ArrayList<>();
        if(p.graph!=null) for(WorkflowStatus s:p.graph.getStatuses()) views.add(new WorkflowStatusView(s.getName(),s.isNew()?null:s.getExisting().getId(),s.getCategory(),s.isNew()));
        if(p.graph==null) for(WorkflowConfigurationPlan.StatusIntent intent:p.statusIntents) {
            WorkflowStatus s=intent.status;views.add(new WorkflowStatusView(s.getName(),s.isNew()?null:s.getExisting().getId(),s.getCategory(),s.isNew()));
        }
        String message="UNCHANGED".equals(status)?unchangedMessage(p):"One final descriptor; forward-only native writes with no automatic rollback or mutation retry. No publication or project assignment.";
        return new ConfigureWorkflowResponse(true,status,p.name,p.graph!=null?"ACTIVE":p.request.existing().version(),p.graph!=null || p.target.mode==EditTarget.Mode.INACTIVE_SAVE?"ACTIVE":"DRAFT",p.target==null?null:p.target.snapshot.revision(),null,
                message+(status.startsWith("WOULD_")?" After human confirmation, apply this one preview through start_operation.":""),diff,warnings,transitions,objects,views,consumers,execution,null);
    }
    private static String unchangedMessage(WorkflowConfigurationPlan p) {
        Set<String> templates=new LinkedHashSet<>();
        for(TransitionRule rule:list(p.request.transitionRules())) {
            for(Validator validator:list(rule.addValidators()))templates.add(validator.template());
            if(rule.addConditions()!=null)for(Condition condition:list(rule.addConditions().rules()))templates.add(condition.template());
            if(rule.conditionTree()!=null)for(TreeNode row:list(rule.conditionTree().nodes()))if(row!=null && row.template()!=null)templates.add(row.template());
            for(PostFunction postFunction:list(rule.addPostFunctions()))templates.add(postFunction.template());
        }
        return templates.isEmpty()?"Nothing changes; existing screens and rules are preserved."
                :"The requested rules are already present: "+String.join(", ",templates)+". Nothing is changed.";
    }
    private void maybeApplyCommentRequiredSettingScreen(WorkflowConfigurationPlan p,DescriptorFacts.Located located,
            List<String> diff,List<String> warnings) {
        int id=located.id();ActionDescriptor action=located.action();
        String key=p.screenKeys.get(id), meta=DescriptorFacts.meta(action).get(DescriptorFacts.SCREEN_META);
        FieldScreen currentScreen=null;
        if(key==null && meta!=null) {try{currentScreen=screens.getFieldScreen(Long.valueOf(meta));}catch(NumberFormatException ignored){}}
        if(CommentRequiredDescriptor.hasScreenView(action) && (key!=null || currentScreen!=null)) return;

        ControlSettingsService.CommentScreenSnapshot snap=p.commentRequiredScreenSnapshot;
        if(snap==null) {
            snap=controlSettings==null
                    ?new ControlSettingsService.CommentScreenSnapshot(ControlSettingsService.ScreenSettingStatus.ABSENT,null,null)
                    :controlSettings.readCommentRequiredScreen();
            p.commentRequiredScreenSnapshot=snap;
        }
        String baseError="Transition "+id+" '"+action.getName()+"' has comment_required but no usable final transition screen with view=\"fieldscreen\". ";
        if(snap.status()==ControlSettingsService.ScreenSettingStatus.ABSENT) return;
        if(snap.status()==ControlSettingsService.ScreenSettingStatus.CORRUPTED)
            fail("TRANSITION_SCREEN_MISSING",baseError+"Control settings (comment_required screen) contains a corrupted value and cannot be used; fix or clear it on the Control Settings page (/plugins/servlet/control/settings) or set a screen explicitly in this configure_workflow request.");
        if(snap.status()==ControlSettingsService.ScreenSettingStatus.UNAVAILABLE)
            fail("TRANSITION_SCREEN_MISSING",baseError+"Control settings (comment_required screen) could not be read from Jira storage; check the Control Settings page (/plugins/servlet/control/settings) or set a screen explicitly in this configure_workflow request.");

        FieldScreen settingScreen=p.commentRequiredSettingScreen;
        if(settingScreen==null) {
            settingScreen=screens.getFieldScreen(snap.screenId());
            if(settingScreen==null)
                fail("TRANSITION_SCREEN_MISSING",baseError+"Screen ID "+snap.screenId()+" configured in Control settings was not found in Jira; choose an existing screen on the Control Settings page (/plugins/servlet/control/settings) or set a screen explicitly in this configure_workflow request.");
            p.commentRequiredSettingScreen=settingScreen;
        }

        String depKey="setting:"+ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY;
        if(!p.readers.containsKey(depKey)) {
            p.readers.put(depKey,this::commentRequiredScreenSettingFact);
            p.dependencies.put(depKey,snap.rawValue());
        }
        dependScreen(p,settingScreen.getId());
        WorkflowDescriptorPatcher.applyScreen(action,settingScreen.getId().toString(),"transition "+id
                +(located.kind()==DescriptorFacts.Kind.COMMON?"; used by steps "+located.sources():""),diff);
        p.settingsScreenActions.add(id);
        warnings.add("Transition "+id+" '"+action.getName()+"': transition screen '"+settingScreen.getName()+"' (ID "+settingScreen.getId()+") was automatically selected from Control settings for comment_required.");
    }
    private Object commentRequiredScreenSettingFact() {
        if(controlSettings==null) return null;
        ControlSettingsService.CommentScreenSnapshot snap=controlSettings.readCommentRequiredScreen();
        if(snap.status()==ControlSettingsService.ScreenSettingStatus.UNAVAILABLE) return map("unavailable",true);
        return snap.rawValue();
    }
    void checkFinalScreen(WorkflowConfigurationPlan p,DescriptorFacts.Located located,List<String> warnings) {
        int id=located.id();ActionDescriptor action=located.action();
        boolean initial=located.kind()==DescriptorFacts.Kind.INITIAL;
        String key=p.screenKeys.get(id), meta=DescriptorFacts.meta(action).get(DescriptorFacts.SCREEN_META);
        FieldScreen screen=null;
        if(key==null && meta!=null) {try{screen=screens.getFieldScreen(Long.valueOf(meta));}catch(NumberFormatException ignored){}}
        if(screen!=null) dependScreen(p,screen.getId());
        Set<String> onNew=key==null?null:new HashSet<>(p.screens.get(key).fieldIds());
        List<ValidatorFieldRef> required=new ArrayList<>();int unknown=0;
        for(RequiredFieldsDescriptor.Entry entry:RequiredFieldsDescriptor.scan(action)) {
            if(entry.commentRequired() && (!CommentRequiredDescriptor.hasScreenView(action) || (key==null && screen==null))) fail("TRANSITION_SCREEN_MISSING","Transition "+id+" '"+action.getName()+"' has comment_required but no usable final transition screen with view=\"fieldscreen\". Set or repair its screen in this configure_workflow request.");
            if(entry.requiredFields() && !entry.conditional()) for(String field:entry.fieldIds()) {
                Field f=fields.getField(field);if(f!=null) p.depend("field:"+field,()->lookups.fieldFacts(field));
                required.add(new ValidatorFieldRef(field,f==null?null:f.getName()));
            }
            if(!entry.requiredFields() && !entry.commentRequired()) unknown++;
        }
        if(!initial) {
            final FieldScreen finalScreen=screen;
            for(ValidatorFieldRef field:required) if(onNew!=null?!onNew.contains(field.getId()):finalScreen==null || !finalScreen.containsField(field.getId()))
                warnings.add("Transition "+id+": required field '"+field.getId()+"' is absent from the final transition screen; a user may be unable to fill it in.");
        }
        if(!required.isEmpty()) {
            if(p.graph==null) {
                p.depend("placement:"+id,()->placement.facts(p.target.snapshot.main(),required,initial));
                warnings.addAll(placement.warnings(p.target.snapshot.main(),meta,required,onNew,initial));
            } else if(initial) {
                warnings.addAll(ValidatorFieldPlacement.unassignedInitialWarnings(required));
            }
        }
        if(unknown>0) warnings.add("Transition "+id+": "+unknown+" unrecognized validator(s) preserved and not analyzed.");
    }
    private Map<String,Object> transitionView(WorkflowConfigurationPlan p,DescriptorFacts.Located located) {
        ActionDescriptor action=located.action();List<Map<String,Object>> validators=new ArrayList<>();
        for(RequiredFieldsDescriptor.Entry entry:RequiredFieldsDescriptor.scan(action)) {
            List<ValidatorFieldRef> refs=new ArrayList<>();
            for(String id:entry.fieldIds()) {
                Field field=fields.getField(id);refs.add(new ValidatorFieldRef(id,field==null?null:field.getName()));
                p.depend("field:"+id,()->lookups.fieldFacts(id));
            }
            String errorText=entry.requiredFields()?(refs.size()==1?"This field is required":"The following fields are required: "+String.join(", ",refs.stream().map(f->f.getName()==null?f.getId():f.getName()).toList()))
                    :entry.commentRequired()?"Please provide a comment for this transition. If no screen is in use: You need to provide a comment for this transition but no screen is in use":null;
            validators.add(map("position",entry.position(),"kind",entry.requiredFields()?"required_fields":entry.commentRequired()?"comment_required":"OTHER","fieldIds",entry.fieldIds(),"fields",refs,"errorText",errorText,"conditional",entry.conditional()));
        }
        List<String> from=stepNames(p.descriptor,located.kind()==DescriptorFacts.Kind.GLOBAL?DescriptorFacts.steps(p.descriptor).stream().map(s->s.getId()).toList():located.sources());
        List<String> to=stepNames(p.descriptor,DescriptorFacts.targets(action));if(DescriptorFacts.targets(action).contains(-1))to.addAll(from);
        DescriptorFacts.ResolutionRule resolution=DescriptorFacts.rule(action);
        Resolution resolved=resolution.value()==null || constants==null?null:constants.getResolution(resolution.value());
        if(resolution.value()!=null && constants!=null) p.depend("resolution:"+resolution.value(),()->resolutionFacts(constants.getResolution(resolution.value())));
        String screenKey=p.screenKeys.get(located.id()),screenId=DescriptorFacts.meta(action).get(DescriptorFacts.SCREEN_META);
        FieldScreen screen=null;
        if(screenKey==null && screenId!=null)try{screen=screens.getFieldScreen(Long.valueOf(screenId));}catch(NumberFormatException ignored){}
        if(screen!=null)dependScreen(p,screen.getId());
        String screenName=screenKey!=null?p.screens.get(screenKey).name():screen==null?null:screen.getName();
        Map<String,Object> view=map("actionId",located.id(),"name",action.getName(),"kind",located.kind().name(),"usingSteps",located.sources(),"from",from,"to",to,
                "resolution",map("action",resolution.action(),"value",resolution.value(),"name",resolved==null?null:resolved.getName(),"description",resolved==null?null:resolved.getDescription()),
                "screenId",screenId,"screenName",screenName,"screenKey",screenKey,"view",action.getView(),"validators",validators,
                "unrecognizedValidators",validators.stream().filter(v->"OTHER".equals(v.get("kind"))).count(),
                "conditions",ConditionDescriptors.read(action,id->{p.depend("role-id:"+id,()->{ProjectRole role=roles.getProjectRole(id);return role==null?null:roleFacts(role);});return lookups.roleName(id);},
                        statusId->{p.depend("previous-status:"+statusId,()->statusFacts(statuses.findById(statusId)));Status status=statuses.findById(statusId);return status==null?null:status.getName();}),
                "conditionSemantics","For an AND root all conditions must be satisfied; group: user is a member of the named group; project_role: member of any listed role in the issue project (inverted: member of none); only_reporter: user is the issue reporter; only_assignee: user is the current assignee; hide_transition: unavailable for normal execution; users: matches any listed user key; user_in_fields: matches at least one listed user or group field (inverted membership checks require no match); previous_status (ScriptRunner built-in condition \"Checks the issue has been in a status previously\", no inversion): IMMEDIATELY_PREVIOUS: the issue came into its current status directly from the status, ANY_PREVIOUS: the issue has ever been in the status, the current stay included; the result for the transition is determined by the group operators of the tree. A nested or root group is satisfied when all (AND) or at least one (OR) of its children is; an OTHER condition is not evaluated by Control");
        if(p.settingsScreenActions.contains(located.id())) view.put("screenSource","SETTINGS");
        return view;
    }
    private static List<String> stepNames(WorkflowDescriptor descriptor,List<Integer> ids) {
        List<String> names=new ArrayList<>();
        for(int id:ids) {com.opensymphony.workflow.loader.StepDescriptor step=DescriptorFacts.step(descriptor,id);if(step!=null)names.add(step.getName());}
        return names;
    }
    private FieldScreen screenById(String id){try{FieldScreen screen=screens.getFieldScreen(Long.valueOf(id));if(screen!=null)return screen;}catch(NumberFormatException ignored){}fail("UNKNOWN_SCREEN","No Jira screen has ID '"+id+"'.");return null;}
    private void dependScreen(WorkflowConfigurationPlan p,Long id){p.depend("screen:"+id,()->screenFacts(screens.getFieldScreen(id)));}
    static Object screenFacts(FieldScreen screen) {
        if(screen==null)return null;List<Object> tabs=new ArrayList<>();for(FieldScreenTab tab:screen.getTabs()) {List<String> ids=new ArrayList<>();for(FieldScreenLayoutItem item:tab.getFieldScreenLayoutItems())ids.add(item.getFieldId());tabs.add(map("id",tab.getId(),"name",tab.getName(),"fields",ids));}
        return map("id",screen.getId(),"name",screen.getName(),"description",screen.getDescription(),"tabs",tabs);
    }
    private List<Object> namedScreens(String name){List<Object> found=new ArrayList<>();for(FieldScreen screen:screens.getFieldScreens())if(screen.getName().trim().equalsIgnoreCase(name.trim()))found.add(map("id",screen.getId(),"name",screen.getName()));found.sort(Comparator.comparing(Object::toString));return found;}
    JiraWorkflow findWorkflow(String name){for(JiraWorkflow workflow:workflows.getWorkflows())if(workflow.getName().trim().equalsIgnoreCase(name.trim()))return workflow;return null;}
    private Object workflowNameFacts(String name){JiraWorkflow workflow=findWorkflow(name);return workflow==null?null:map("name",workflow.getName(),"definition",DescriptorFacts.definition(workflow.getDescriptor()));}
    static Object mainFacts(JiraWorkflow workflow){return workflow==null?null:map("name",workflow.getName(),"description",workflow.getDescription(),"definition",DescriptorFacts.definition(workflow.getDescriptor()));}
    private Object workflowRevision(String name){WorkflowInspector.Snapshot snapshot=inspector.snapshot(name);return snapshot==null?null:snapshot.revision();}
    private static Object resolutionFacts(Resolution resolution){return resolution==null?null:map("id",resolution.getId(),"name",resolution.getName(),"description",resolution.getDescription());}
}
