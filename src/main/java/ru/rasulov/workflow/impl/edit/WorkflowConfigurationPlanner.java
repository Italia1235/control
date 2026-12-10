package ru.rasulov.workflow.impl.edit;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.fields.CustomField;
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
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import com.opensymphony.workflow.loader.WorkflowDescriptor;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.workflow.api.dto.WorkflowStatusView;
import ru.rasulov.workflow.api.dto.TransitionDefinition;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowResponse;
import ru.rasulov.workflow.api.dto.edit.OtherRuleDetails;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import ru.rasulov.workflow.api.dto.edit.ValidatorFieldRef;
import ru.rasulov.workflow.api.dto.edit.WorkflowChange;
import ru.rasulov.workflow.api.dto.edit.WorkflowValidatorsView;
import ru.rasulov.workflow.impl.*;
import ru.rasulov.workflow.impl.ResolvedWorkflow.WorkflowStatus;
import ru.rasulov.workflow.impl.undo.WorkflowSnapshots;
import javax.inject.Inject;
import javax.inject.Named;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.ConfigurationFailure;

/** Builds one detached final descriptor and fingerprints only the dependencies it actually used. */
@Named
public final class WorkflowConfigurationPlanner {
    private static final Set<String> USER_FIELD_TYPES = Set.of(
            "com.atlassian.jira.plugin.system.customfieldtypes:userpicker",
            "com.atlassian.jira.plugin.system.customfieldtypes:multiuserpicker",
            "com.atlassian.jira.plugin.system.customfieldtypes:grouppicker",
            "com.atlassian.jira.plugin.system.customfieldtypes:multigrouppicker",
            "com.atlassian.servicedesk:sd-request-participants");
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
    private final GroupManager groups;
    private final ProjectRoleManager roles;
    private final ScriptRunnerGate gate;
    private final ValidatorFieldPlacement placement;
    private final ActionPlanCodec codec;
    private final StepOccupancy occupancy;
    private final UserManager users;
    @Inject
    public WorkflowConfigurationPlanner(@ComponentImport WorkflowManager workflows, WorkflowInspector inspector,
            WorkflowRequestValidator graphValidator, WorkflowDescriptorBuilder builder, ExistingWorkflowMatcher matcher,
            StatusCatalog statuses, @ComponentImport ConstantsManager constants, @ComponentImport FieldManager fields,
            @ComponentImport FieldScreenManager screens, TransitionScreenCatalog screenCatalog,
            @ComponentImport GroupManager groups, @ComponentImport ProjectRoleManager roles, ScriptRunnerGate gate,
            ValidatorFieldPlacement placement, ActionPlanCodec codec, StepOccupancy occupancy, @ComponentImport UserManager users) {
        this.workflows=workflows;this.inspector=inspector;this.graphValidator=graphValidator;this.builder=builder;
        this.matcher=matcher;this.statuses=statuses;this.constants=constants;this.fields=fields;this.screens=screens;
        this.screenCatalog=screenCatalog;this.groups=groups;this.roles=roles;this.gate=gate;this.placement=placement;this.codec=codec;
        this.occupancy=occupancy;this.users=users;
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
        Set<Integer> originalActions=new HashSet<>(), finalChecks=new LinkedHashSet<>(), structuralScreens=new HashSet<>();
        Object consumers=null;
        if (r.create()!=null) {
            p.name=r.create().getName();p.graph=graphValidator.validate(r.create(),user);p.name=p.graph.getName();
            warnings.addAll(p.graph.getWarnings());
            for(int i=0;i<r.create().getTransitions().size();i++) {
                TransitionDefinition transition=r.create().getTransitions().get(i);
                String key=key(transition.getKey(),"transition key");
                if(keys.put(key,11+10*i)!=null) fail("VALIDATION_ERROR","Transition key '"+key+"' is repeated.");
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
                bindStatus(p,intent);p.statusIntents.add(intent);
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
            consumers=inspector.consumers(p.target.snapshot.main()).view();
            if(p.target.mode==EditTarget.Mode.DRAFT_CREATE) objects.add(map("kind","DRAFT","workflow",p.name,"shared",true));
            warnings.add("Workflow changes are shared by every project using this workflow. Control locks do not protect against Jira UI or other plugins.");
            if(p.target.mode!=EditTarget.Mode.INACTIVE_SAVE) warnings.add("The draft is shared by all administrators. Publishing it later affects every project using this workflow; use clone_project_workflows first when only one project should change. No publication or project assignment is performed.");
            originalActions.addAll(DescriptorFacts.locate(p.descriptor).keySet());
            if(existing.changes()!=null) {
                Set<Integer> removed=new TreeSet<>();
                for(WorkflowChange change:existing.changes()) if(change!=null && "REMOVE_STATUS".equals(change.getOp())
                        && change.getStepId()!=null && p.target.protectedSteps!=null && p.target.protectedSteps.contains(change.getStepId())) removed.add(change.getStepId());
                Map<Integer,Long> occupied=removed.isEmpty()?Map.of():occupancy.occupied(p.name,removed);
                if(!removed.isEmpty()) {
                    p.readers.put("occupancy",()->occupancy.occupied(p.name,removed));
                    p.expect("occupancy",occupied);
                    for(Integer id:removed) warnings.add("Active-version step "+id+" currently holds "+occupied.getOrDefault(id,0L)+" issues and is removed only from the draft. Occupancy is checked again by publish_workflow_draft before publication.");
                }
                List<WorkflowChange> resolved=resolveAddedStatuses(p,existing.changes(),user,warnings);
                WorkflowDescriptorPatcher.Catalog catalog=statusCatalog(p);
                WorkflowDescriptorPatcher.Result patched=WorkflowDescriptorPatcher.apply(p.descriptor,resolved,p.target.protectedSteps,occupied,catalog);
                for(WorkflowConfigurationPlan.StatusIntent intent:p.statusIntents) {
                    bindStatus(p,intent);
                    WorkflowStatus status=intent.status;
                    Map<String,Object> object=map("kind","STATUS","action",status.isNew()?"CREATE":"REUSE","global",true,
                            "name",status.getName(),"category",status.getCategory(),"description",status.isNew()?status.getDescription():normalizedDescription(status.getExisting().getDescription()),
                            "stepId",intent.stepId);
                    if(intent.clientKey!=null)object.put("clientKey",intent.clientKey);
                    if(status.isNew())object.put("receiptKey",intent.receiptKey);else object.put("id",status.getExisting().getId());
                    objects.add(object);
                }
                diff.addAll(patched.diff());warnings.addAll(patched.warnings());
                for(Map.Entry<Integer,String> entry:patched.steps().entrySet()) objects.add(map("kind","STEP","stepId",entry.getKey(),"clientKey",entry.getValue()));
                for(Map.Entry<Integer,String> entry:patched.transitions().entrySet()) {
                    finalChecks.add(entry.getKey());
                    if(entry.getValue()!=null) keys.put(entry.getValue(),entry.getKey());
                }
                for(WorkflowChange change:existing.changes()) if(change.getActionId()!=null && change.getScreen()!=null
                        && ("SET".equals(change.getScreen().getAction()) || "CLEAR".equals(change.getScreen().getAction()))) structuralScreens.add(change.getActionId());
                for(Map.Entry<Integer,String> entry:patched.transitions().entrySet()) for(WorkflowChange change:existing.changes())
                    if("ADD_TRANSITION".equals(change.getOp()) && Objects.equals(entry.getValue(),change.getTransitionKey())
                            && change.getScreen()!=null && ("SET".equals(change.getScreen().getAction()) || "CLEAR".equals(change.getScreen().getAction()))) structuralScreens.add(entry.getKey());
                finalChecks.addAll(structuralScreens);
            }
        }
        for(NewScreen screen:requestedScreens) {
            if(screen==null)fail("VALIDATION_ERROR","newScreens cannot contain null.");
            String key=key(screen.key(),"newScreens.key");String name=nonblank(screen.name(),"newScreens.name");
            if(name.length()>255 || (screen.description()!=null && screen.description().length()>10000)) fail("VALIDATION_ERROR","Screen name or description is too long.");
            xmlText(name);xmlText(screen.description());
            if(p.screens.put(key,screen)!=null) fail("VALIDATION_ERROR","New screen key '"+key+"' is repeated.");
            fieldIds(p,screen.fieldIds(),50,true);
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
            boolean adding=!validators.isEmpty() || !conditions.isEmpty();
            if(located.duplicated() || ((adding || removing || !postFunctions.isEmpty()) && located.kind()==DescriptorFacts.Kind.COMMON)) fail("UNSUPPORTED_DESCRIPTOR","Transition "+actionId+" is duplicated or COMMON and cannot take rules exactly.");
            if(removingValidators) removeValidators(action,actionId,removals,removeFields,validators,diff,warnings,weakened);
            if(removingConditions) removeConditions(action,actionId,conditionRemovals,diff,widened,narrowed,cleared);
            List<PostFunctionDescriptors.Entry> postRemoved=removingPost?removePostFunctions(p,located,postRemovals,diff):List.of();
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
            for(Validator validator:validators) {
                if(validator==null) fail("VALIDATION_ERROR","Validator cannot be null.");
                Parameters params=validator.parameters();
                if("comment_required".equals(validator.template())) {
                    if(params!=null && (params.fieldIds()!=null || params.group()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null)) fail("VALIDATION_ERROR","comment_required takes no parameters.");
                    scriptRunner(p,"Comment required");
                    if(!CommentRequiredDescriptor.present(action)) { CommentRequiredDescriptor.apply(action,functionId(actionId,"comment"));diff.add("ADD_VALIDATOR: "+actionId+" comment_required"); }
                } else if("required_fields".equals(validator.template())) {
                    if(params==null || params.group()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null) fail("VALIDATION_ERROR","required_fields takes only parameters.fieldIds.");
                    List<String> ids=fieldIds(p,params.fieldIds(),50,false);scriptRunner(p,"Field(s) required");
                    RequiredFieldsDescriptor.Change change=RequiredFieldsDescriptor.plan(action,ids);
                    if(!change.added().isEmpty()) {RequiredFieldsDescriptor.apply(action,change,functionId(actionId,"fields:"+String.join(",",change.added())));diff.add("ADD_VALIDATOR: "+actionId+" required_fields "+change.added());}
                } else fail("VALIDATION_ERROR","Unknown validator template; arbitrary scripts and classes are not accepted.");
            }
            for(Condition condition:conditions) {
                ConditionDescriptors.Candidate candidate=condition(p,condition,warnings);
                if(located.kind()==DescriptorFacts.Kind.INITIAL && (candidate.userList()!=null
                        || candidate.nativeCondition()==ConditionDescriptors.NativeCondition.HIDE))
                    fail("UNSUPPORTED_DESCRIPTOR","Cannot add "+condition.template()+" to the initial Create transition.");
                refuseRequestedConditionShape(action,candidate);
                ConditionDescriptors.Check check=ConditionDescriptors.check(action,candidate);
                if(check.outcome()==ConditionDescriptors.Outcome.UNSUPPORTED) fail("UNSUPPORTED_DESCRIPTOR",check.reason());
                if(check.outcome()==ConditionDescriptors.Outcome.ADD) {
                    ConditionDescriptors.apply(action,candidate,candidate.usesScriptRunner() ? functionId(actionId,candidate.functionIdSeed()) : null);
                    diff.add("ADD_CONDITION: "+actionId+" "+candidate);
                    if(candidate.userList()!=null && candidate.userList().inverted()) {
                        warnings.add("Transition '"+action.getName()+"' ("+actionId+"): inverted "+condition.template()
                                +" does not block anonymous users if Jira permissions otherwise allow them to execute the transition.");
                    }
                }
            }
            if(cleared.contains(actionId)) (ConditionDescriptors.hasConditions(action)?replaced:open).add(actionId);
            if(!postFunctions.isEmpty()) planPostFunctions(p,located,postFunctions,postRemoved,diff,warnings);
            if(removingPost || !postFunctions.isEmpty()) postViews.add(actionId);
            if(adding) finalChecks.add(actionId);
            transitions.add(transitionView(p,located));
        }
        String draftTail=p.target!=null && (p.target.mode==EditTarget.Mode.DRAFT_CREATE || p.target.mode==EditTarget.Mode.DRAFT_SAVE)
                ?" The change takes effect only after the draft is published with the separate publish_workflow_draft step; there is no automatic rollback.":"";
        if(!weakened.isEmpty()) warnings.add("Removing validators weakens the checks of transition(s) "+weakened+" for every project that uses or will use this workflow."+draftTail);
        if(!widened.isEmpty()) warnings.add("Removing conditions widens access to transition(s) "+widened+": users that the removed condition(s) kept out can execute them, in every project that uses or will use this workflow."+draftTail);
        if(!narrowed.isEmpty()) warnings.add("Removing a branch of an OR group narrows access to transition(s) "+narrowed+" in every project that uses or will use this workflow."+draftTail);
        if(!open.isEmpty()) warnings.add("Transition(s) "+open+" have no conditions left: everyone whom the permissions of the project allow (Transition Issues) can execute them, in every project that uses or will use this workflow."+draftTail);
        if(!replaced.isEmpty()) warnings.add("All previous conditions of transition(s) "+replaced+" were replaced by the conditions that this plan adds."+draftTail);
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
            if(postViews.contains(id)) transition.put("postFunctions",postFunctionsView(DescriptorFacts.locate(p.descriptor).get(id).action()));
        }
        if(p.target!=null && r.existing().changes()!=null) {
            WorkflowDescriptor references=WorkflowUtil.convertXMLtoWorkflowDescriptor(WorkflowUtil.convertDescriptorToXML(p.descriptor));
            p.depend("structural-references",()->inspector.referenced(references));
        }
        p.after=DescriptorFacts.definition(p.descriptor);
        try {
            String again=DescriptorFacts.definition(WorkflowUtil.convertXMLtoWorkflowDescriptor(WorkflowUtil.convertDescriptorToXML(p.descriptor)));
            if(!p.after.equals(again)) fail("UNSUPPORTED_DESCRIPTOR","Jira round-trip changes the final descriptor; nothing can be saved exactly.");
        } catch(ConfigurationFailure e){throw e;} catch(Exception e){fail("UNSUPPORTED_DESCRIPTOR","Jira cannot round-trip the final descriptor: "+e.getMessage());}
        if(p.graph==null && p.before.equals(p.after)) { p.response=response(p,"UNCHANGED",consumers,List.of(),warnings,transitions,List.of(),null);return; }
        if(p.graph!=null) p.step("workflow-copy","WORKFLOW_COPY");
        else if(p.target.mode==EditTarget.Mode.DRAFT_CREATE) p.step("draft","DRAFT");
        p.step("workflow-save","WORKFLOW_SAVE");p.reserveReceiptSize();
        if(!p.screens.isEmpty()) warnings.add("After a partial failure, a newly created standalone screen can remain unassigned or incomplete. There is no automatic rollback or mutation retry.");
        if(transitions.stream().anyMatch(t->t.get("conditions")!=null)) warnings.add("All conditions of an AND root must be satisfied. Conditions narrow access for every project using this workflow, including future projects; group membership is only an observation and may change.");
        if(p.graph==null && p.target.mode!=EditTarget.Mode.INACTIVE_SAVE && diff.stream().anyMatch(d->d.startsWith("ADD_POST_FUNCTION"))) warnings.add("Post-functions are saved in the draft of a workflow that every project using it shares; they take effect for all of them only when the draft is published, which is a separate step (publish_workflow_draft). There is no automatic rollback.");
        p.response=response(p,p.graph!=null?"WOULD_CREATE":"WOULD_CHANGE",consumers,diff,warnings,transitions,objects,null);
        p.fingerprint=codec.fingerprint(map("request",r,"dependencies",p.dependencies,"after",p.after,
                "diff",diff,"transitions",transitions,"objects",objects,"consumers",consumers));
    }
    /**
     * Checks every removal of one transition against its validators as they were read, then removes: nothing changes before
     * the last check has passed. Positions and fingerprints are of the version in existing.version; only an exact
     * fingerprint match on the named position removes a validator.
     */
    private void removeValidators(ActionDescriptor action,int actionId,List<RemoveValidator> removals,List<String> removeFields,
            List<Validator> adding,List<String> diff,List<String> warnings,Set<Integer> weakened) {
        String label="Transition "+actionId+" '"+action.getName()+"'";
        List<RequiredFieldsDescriptor.Entry> entries=RequiredFieldsDescriptor.scan(action);
        Set<Integer> explicit=new HashSet<>();
        for(RemoveValidator removal:removals) {
            if(removal==null || removal.position()==null || removal.expectedFingerprint()==null) fail("VALIDATION_ERROR","removeValidators entries require position and expectedFingerprint.");
            int position=removal.position();
            if(position<1 || position>entries.size()) fail("VALIDATION_ERROR",label+": removeValidators position "+position+" is outside 1.."+entries.size()+", the validators of this transition. Read get_workflow_validators again.");
            if(!removal.expectedFingerprint().matches("[0-9a-f]{64}")) fail("VALIDATION_ERROR",label+": expectedFingerprint of position "+position+" must be the 64 lowercase hex characters that get_workflow_validators returned.");
            if(!explicit.add(position)) fail("VALIDATION_ERROR",label+": position "+position+" is listed more than once in removeValidators.");
            if(!RuleDescriptorSupport.validatorFingerprint(entries.get(position-1).validator()).equals(removal.expectedFingerprint()))
                fail("VALIDATION_ERROR",label+": the validator at position "+position+" is not the one that was read. Nothing is removed. Read get_workflow_validators again for this version and send the position and fingerprint it returns.");
        }
        Set<String> fieldIds=new HashSet<>();
        for(String id:removeFields) {
            nonblank(id,"removeRequiredFields entry");
            if(!id.equals(id.trim()) || !fieldIds.add(id)) fail("VALIDATION_ERROR","removeRequiredFields must hold unique field IDs without surrounding spaces.");
        }
        for(Validator validator:adding) if(validator!=null && "required_fields".equals(validator.template()) && validator.parameters()!=null && validator.parameters().fieldIds()!=null)
            for(String id:validator.parameters().fieldIds()) if(fieldIds.contains(id))
                fail("VALIDATION_ERROR",label+": field '"+id+"' is in removeRequiredFields and in addValidators required_fields of the same rule. Remove the old requirement or add the new one, not both.");
        RequiredFieldsDescriptor.Removal removal=RequiredFieldsDescriptor.planRemoval(action,explicit,removeFields);
        for(RequiredFieldsDescriptor.Effect effect:removal.effects()) {
            RequiredFieldsDescriptor.Entry entry=effect.entry();
            String head=actionId+" position "+entry.position(),fingerprint=RuleDescriptorSupport.validatorFingerprint(entry.validator());
            if(effect.fate()==RequiredFieldsDescriptor.Fate.REWRITTEN) {
                diff.add("UPDATE_VALIDATOR_FIELDS: "+head+" REQUIRED_FIELDS fingerprint "+fingerprint+" fields "+entry.fieldIds()+" -> "+effect.remaining());
                continue;
            }
            StringBuilder line=new StringBuilder("REMOVE_VALIDATOR: ").append(head).append(' ');
            if(entry.requiredFields()) {
                line.append(WorkflowValidatorsView.REQUIRED_FIELDS).append(" fingerprint ").append(fingerprint).append(" fields ").append(entry.fieldIds());
                if(entry.conditional()) line.append(" conditional");
                if(effect.fate()==RequiredFieldsDescriptor.Fate.EMPTIED) line.append(" (all of its fields were removed by removeRequiredFields)");
            } else if(entry.commentRequired()) {
                line.append(WorkflowValidatorsView.COMMENT_REQUIRED).append(" fingerprint ").append(fingerprint);
            } else {
                line.append(WorkflowValidatorsView.OTHER).append(" fingerprint ").append(fingerprint);
                if(entry.className()!=null && !entry.className().isEmpty()) line.append(" className ").append(entry.className());
                if(entry.cannedScript()!=null && !entry.cannedScript().isEmpty()) line.append(" cannedScript ").append(entry.cannedScript());
                OtherRuleDetails details=RuleDescriptorSupport.extractOtherDetails(entry.validator().getArgs(),new RuleDescriptorSupport.Budget());
                if(details!=null && details.getNote()!=null) line.append(" note \"").append(details.getNote()).append('"');
            }
            diff.add(line.toString());
        }
        if(!removal.effects().isEmpty()) weakened.add(actionId);
        for(Map.Entry<String,List<Integer>> held:removal.conditionalHolders().entrySet())
            warnings.add(label+": field '"+held.getKey()+"' was removed from the unconditional validators but conditional validator(s) at "+(held.getValue().size()==1?"position ":"positions ")
                    +held.getValue().stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "))+" still require it; conditional validators are never rewritten, remove one with removeValidators.");
        if(!removeFields.isEmpty() && removal.untouchedOthers()>0)
            warnings.add(label+": "+removal.untouchedOthers()+" validator(s) of other kinds remain; they were not analyzed and may still require "+removeFields+".");
        RequiredFieldsDescriptor.applyRemoval(action,removal);
    }
    /**
     * Removes the conditions of one transition that the request addresses by path and fingerprint of get_workflow_conditions,
     * after checking all of them: nothing changes before the last check has passed. Diff lines name only what the tree
     * reader shows, never raw arguments or script text.
     */
    private void removeConditions(ActionDescriptor action,int actionId,List<RemoveCondition> removals,List<String> diff,
            Set<Integer> widened,Set<Integer> narrowed,Set<Integer> cleared) {
        String label="Transition "+actionId+" '"+action.getName()+"'";
        List<ConditionDescriptors.Address> addresses=new ArrayList<>();
        for(RemoveCondition removal:removals) {
            if(removal==null || removal.path()==null || removal.expectedFingerprint()==null) fail("VALIDATION_ERROR",label+": removeConditions entries require path and expectedFingerprint.");
            addresses.add(new ConditionDescriptors.Address(removal.path(),removal.expectedFingerprint()));
        }
        ConditionDescriptors.Removal result=ConditionDescriptors.remove(action,addresses,label);
        for(ConditionDescriptors.Removed removed:result.removed()) {
            ConditionNode node=removed.node();
            StringBuilder line=new StringBuilder("REMOVE_CONDITION: ").append(actionId).append(" path ").append(removed.path()).append(' ').append(node.getKind())
                    .append(" fingerprint ").append(node.getFingerprint()).append(" effect ").append(removed.effect());
            switch(node.getKind()) {
                case WorkflowConditionsView.GROUP -> line.append(" group ").append(node.getGroup());
                case WorkflowConditionsView.PROJECT_ROLE -> {line.append(" roleIds ").append(node.getRoleIds());if(Boolean.TRUE.equals(node.getInverted()))line.append(" inverted");}
                case WorkflowConditionsView.USERS -> {line.append(" userKeys ").append(node.getUserKeys());if(Boolean.TRUE.equals(node.getInverted()))line.append(" inverted");}
                case WorkflowConditionsView.USER_IN_FIELDS -> {line.append(" fieldIds ").append(node.getFieldIds());if(Boolean.TRUE.equals(node.getInverted()))line.append(" inverted");}
                case WorkflowConditionsView.COMPOUND -> line.append(" operator ").append(node.getOperator()).append(" children ").append(node.getChildren().size());
                case WorkflowConditionsView.OTHER -> {
                    if(node.getClassName()!=null) line.append(" className ").append(node.getClassName());
                    if(node.getCannedScript()!=null) line.append(" cannedScript ").append(node.getCannedScript());
                    if(removed.note()!=null) line.append(" note \"").append(removed.note()).append('"');
                }
                default -> { }
            }
            diff.add(line.toString());
            if(removed.effect()==ConditionDescriptors.Effect.WIDENS) widened.add(actionId);
            if(removed.effect()==ConditionDescriptors.Effect.NARROWS) narrowed.add(actionId);
        }
        for(ConditionDescriptors.Emptied emptied:result.emptied()) diff.add("REMOVE_EMPTY_CONDITION_GROUP: "+actionId+" path "+emptied.path()+" "+emptied.operator());
        if(result.cleared()) {diff.add("CLEAR_CONDITIONS: "+actionId);cleared.add(actionId);}
        for(ConditionDescriptors.Normalized normalized:result.normalized()) diff.add("NORMALIZE_CONDITION_GROUP: "+actionId+" path "+normalized.path()+" "+(normalized.from().isEmpty()?"none":normalized.from())+" -> AND");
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
            for(PostFunction postFunction:list(rule.addPostFunctions()))templates.add(postFunction.template());
        }
        return templates.isEmpty()?"Nothing changes; existing screens and rules are preserved."
                :"The requested rules are already present: "+String.join(", ",templates)+". Nothing is changed.";
    }
    private List<WorkflowChange> resolveAddedStatuses(WorkflowConfigurationPlan p,List<WorkflowChange> changes,ApplicationUser user,List<String> warnings) {
        List<WorkflowChange> resolved=new ArrayList<>();
        Set<String> names=new HashSet<>();
        for(WorkflowChange change:changes) {
            if(change==null)fail("VALIDATION_ERROR","changes cannot contain null.");
            if(!"ADD_STATUS".equals(change.getOp())) {
                if(change.getNewStatus()!=null)fail("VALIDATION_ERROR","newStatus is allowed only for ADD_STATUS.");
                resolved.add(change);continue;
            }
            if((change.getStatusId()==null)==(change.getNewStatus()==null))fail("VALIDATION_ERROR","ADD_STATUS requires exactly one of statusId or newStatus.");
            int ordinal=p.statusIntents.size();
            WorkflowStatus status;String dependency,lookup;
            if(change.getNewStatus()!=null) {
                status=graphValidator.resolveExistingStatus(change.getNewStatus(),user,warnings);
                lookup=change.getNewStatus().getName().trim();
                dependency="status-name:"+ordinal;
                p.depend(dependency,()->statusCandidates(lookup));
            } else {
                String id=nonblank(change.getStatusId(),"statusId");
                Status existing=constants.getStatus(id);
                if(existing==null)fail("UNKNOWN_STATUS","No status has ID '"+id+"'. Use list_statuses.");
                status=new WorkflowStatus(existing.getName(),existing,StatusCatalog.categoryOf(existing),null);
                lookup=null;dependency="status-id:"+existing.getId();
                p.depend(dependency,()->statusFacts(constants.getStatus(existing.getId())));
            }
            if(status.isNew() && !names.add(ru.rasulov.common.impl.Normalizer.normalize(status.getName())))
                fail("VALIDATION_ERROR","The same resolved status is added more than once.");
            String token=status.isNew()?"LOCAL_STATUS_"+ordinal:status.getExisting().getId();
            String receipt="status:"+ordinal;
            if(status.isNew()) {
                p.step(receipt,"STATUS");
                ru.rasulov.workflow.api.dto.StatusCategoryKey category=ru.rasulov.workflow.api.dto.StatusCategoryKey.valueOf(status.getCategory());
                p.depend("status-category:"+ordinal,()->statuses.categoryFacts(category));
                p.depend("status-create:"+receipt,()->statuses.creationProblems(user,status.getName(),status.getDescription(),category));
                warnings.add("A new global status '"+status.getName()+"' will be created and available outside this workflow. Partial failure can leave it behind; no automatic rollback.");
            } else {
                warnings.add("Global status '"+status.getName()+"' is reused without changing its name, category or description.");
            }
            p.statusIntents.add(new WorkflowConfigurationPlan.StatusIntent(status,token,dependency,receipt,change.getClientKey()));
            resolved.add(new WorkflowChange(change.getOp(),change.getActionId(),change.getStepId(),token,change.getClientKey(),
                    change.getName(),change.getDescription(),change.getSource(),change.getTargetStepId(),change.getTargetClientKey(),
                    change.getScreen(),change.getResolution(),change.getTransitionKey(),null));
        }
        return resolved;
    }
    private WorkflowDescriptorPatcher.Catalog statusCatalog(WorkflowConfigurationPlan p) {
        WorkflowDescriptorPatcher.Catalog base=inspector.catalog();
        return new WorkflowDescriptorPatcher.Catalog() {
            public WorkflowDescriptorPatcher.StatusInfo status(String id) {
                for(WorkflowConfigurationPlan.StatusIntent intent:p.statusIntents) if(intent.token.equals(id))
                    return new WorkflowDescriptorPatcher.StatusInfo(id,intent.status.getName(),intent.status.isNew()
                            ?ru.rasulov.workflow.api.dto.StatusCategoryKey.valueOf(intent.status.getCategory()).jiraKey()
                            :intent.status.getExisting().getStatusCategory()==null?null:intent.status.getExisting().getStatusCategory().getKey());
                return base.status(id);
            }
            public boolean screenExists(long id){return base.screenExists(id);}
            public WorkflowDescriptorPatcher.ResolutionInfo resolution(String id){return base.resolution(id);}
        };
    }
    private static void bindStatus(WorkflowConfigurationPlan p,WorkflowConfigurationPlan.StatusIntent intent) {
        for(com.opensymphony.workflow.loader.StepDescriptor step:DescriptorFacts.steps(p.descriptor))
            if(intent.token.equals(DescriptorFacts.statusId(step))) {intent.stepId=step.getId();return;}
        fail("VALIDATION_ERROR","Added status has no bound descriptor step.");
    }
    List<Object> statusCandidates(String name) {
        List<Object> facts=new ArrayList<>();
        for(Status status:statuses.findAll(name))facts.add(statusFacts(status));
        return facts;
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
                Field f=fields.getField(field);if(f!=null) p.depend("field:"+field,()->fieldFacts(field));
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
                p.depend("field:"+id,()->fieldFacts(id));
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
        return map("actionId",located.id(),"name",action.getName(),"kind",located.kind().name(),"usingSteps",located.sources(),"from",from,"to",to,
                "resolution",map("action",resolution.action(),"value",resolution.value(),"name",resolved==null?null:resolved.getName(),"description",resolved==null?null:resolved.getDescription()),
                "screenId",screenId,"screenName",screenName,"screenKey",screenKey,"view",action.getView(),"validators",validators,
                "unrecognizedValidators",validators.stream().filter(v->"OTHER".equals(v.get("kind"))).count(),
                "conditions",ConditionDescriptors.read(action,id->{p.depend("role-id:"+id,()->{ProjectRole role=roles.getProjectRole(id);return role==null?null:roleFacts(role);});return roleName(id);}),
                "conditionSemantics","For an AND root all conditions must be satisfied; group: user is a member of the named group; project_role: member of any listed role in the issue project (inverted: member of none); only_reporter: user is the issue reporter; only_assignee: user is the current assignee; hide_transition: unavailable for normal execution; users: matches any listed user key; user_in_fields: matches at least one listed user or group field (inverted membership checks require no match)");
    }
    private static List<String> stepNames(WorkflowDescriptor descriptor,List<Integer> ids) {
        List<String> names=new ArrayList<>();
        for(int id:ids) {com.opensymphony.workflow.loader.StepDescriptor step=DescriptorFacts.step(descriptor,id);if(step!=null)names.add(step.getName());}
        return names;
    }
    /** Validates every requested function before any is applied, then adds the missing ones in request order. */
    private void planPostFunctions(WorkflowConfigurationPlan p,DescriptorFacts.Located located,List<PostFunction> requested,List<PostFunctionDescriptors.Entry> removed,List<String> diff,List<String> warnings) {
        int actionId=located.id();ActionDescriptor action=located.action();
        List<PostFunctionDescriptors.Candidate> candidates=new ArrayList<>();
        for(PostFunction postFunction:requested)candidates.add(postFunction(p,postFunction));
        String boundary=PostFunctionDescriptors.boundary(located);
        if(boundary!=null) fail("UNSUPPORTED_DESCRIPTOR","Transition "+actionId+" '"+action.getName()+"' cannot take post-functions: "+boundary+"; only a plain local or global transition with one unconditional result does.");
        for(PostFunctionDescriptors.Candidate candidate:candidates) for(PostFunctionDescriptors.Entry gone:removed)
            if(PostFunctionDescriptors.matches(gone,candidate)) fail("VALIDATION_ERROR","Transition "+actionId+" '"+action.getName()+"': removePostFunctions removes "+candidate.label()+" at position "+gone.position()+" and addPostFunctions adds it again in the same rule. That is a rearrangement, which is not supported: drop one of the two.");
        for(PostFunctionDescriptors.Candidate candidate:candidates) {
            PostFunctionDescriptors.Check check=PostFunctionDescriptors.check(action,candidate);
            if(check.outcome()==PostFunctionDescriptors.Outcome.UNSUPPORTED) fail("UNSUPPORTED_DESCRIPTOR","Transition "+actionId+": "+check.reason());
            if(check.outcome()==PostFunctionDescriptors.Outcome.CONFLICT) fail("VALIDATION_ERROR","Transition "+actionId+": "+check.reason());
            if(check.outcome()==PostFunctionDescriptors.Outcome.UNCHANGED) {diff.add("UNCHANGED_POST_FUNCTION: "+actionId+" "+candidate.label()+" is already present; it is not duplicated");continue;}
            PostFunctionDescriptors.Placement placed=PostFunctionDescriptors.apply(action,candidate);
            diff.add("ADD_POST_FUNCTION: "+actionId+" "+candidate.label()+" at position "+placed.position()+(placed.before()==null?" (at the end of the transition's post-functions)":", right before "+placed.before()));
            if(candidate.kind()==PostFunctionDescriptors.Kind.UPDATE_ISSUE_FIELD)
                warnings.add("Transition '"+action.getName()+"' ("+actionId+"): update_issue_field "+candidate.fieldId()+" is overwritten with the requested value on every execution of the transition.");
        }
    }
    /**
     * Checks every address of removePostFunctions of one transition against the post-functions as they were read, then removes:
     * nothing changes before the last check has passed. Positions and fingerprints are of the version in existing.version; only
     * an exact fingerprint match on the named position removes a function, never a system function and never a resolution writer.
     */
    private List<PostFunctionDescriptors.Entry> removePostFunctions(WorkflowConfigurationPlan p,DescriptorFacts.Located located,List<RemovePostFunction> removals,List<String> diff) {
        int actionId=located.id();ActionDescriptor action=located.action();
        String label="Transition "+actionId+" '"+action.getName()+"'";
        String boundary=PostFunctionDescriptors.boundary(located);
        if(boundary!=null) fail("UNSUPPORTED_DESCRIPTOR",label+" cannot take post-function removal: "+boundary+"; only a plain local or global transition with one unconditional result does.");
        DescriptorFacts.Located read=DescriptorFacts.locate(p.target.descriptor).get(actionId);
        if(read!=null && !postFunctionFingerprints(read.action()).equals(postFunctionFingerprints(action)))
            fail("VALIDATION_ERROR",label+": existing.changes of this request changed the post-functions of this transition, so the positions that get_workflow_postfunctions returned no longer apply. Apply that change in a separate plan, read get_workflow_postfunctions again and then send removePostFunctions.");
        List<PostFunctionDescriptors.Entry> entries=PostFunctionDescriptors.read(action);
        Set<Integer> chosen=new TreeSet<>();
        for(RemovePostFunction removal:removals) {
            if(removal==null || removal.position()==null || removal.expectedFingerprint()==null) fail("VALIDATION_ERROR",label+": removePostFunctions entries require position and expectedFingerprint.");
            int position=removal.position();
            if(position<1 || position>entries.size()) fail("VALIDATION_ERROR",label+": removePostFunctions position "+position+" is outside 1.."+entries.size()+", the post-functions of this transition. Read get_workflow_postfunctions again.");
            if(!removal.expectedFingerprint().matches("[0-9a-f]{64}")) fail("VALIDATION_ERROR",label+": expectedFingerprint of position "+position+" must be the 64 lowercase hex characters that get_workflow_postfunctions returned.");
            if(!chosen.add(position)) fail("VALIDATION_ERROR",label+": position "+position+" is listed more than once in removePostFunctions.");
            PostFunctionDescriptors.Entry entry=entries.get(position-1);
            if(!RuleDescriptorSupport.functionFingerprint(entry.function()).equals(removal.expectedFingerprint()))
                fail("VALIDATION_ERROR",label+": the post-function at position "+position+" is not the one that was read. Nothing is removed. Read get_workflow_postfunctions again for this version and send the position and fingerprint it returns.");
            switch(PostFunctionDescriptors.removalRefusal(entry)) {
                case STANDARD -> fail("UNSUPPORTED_DESCRIPTOR",label+": position "+position+" is "+PostFunctionDescriptors.simple(entry.className())+", a system post-function of Jira. The system post-functions (status change, issue creation, comment, change history, reindex, event) are never removed.");
                case RESOLUTION_WRITER -> fail("VALIDATION_ERROR",label+": position "+position+" writes the resolution of the transition. The resolution is changed only with existing.changes UPDATE_TRANSITION and its resolution {action: PRESERVE}, CLEAR or SET, which also keeps the rules of the Done statuses; removePostFunctions does not remove it.");
                default -> { }
            }
        }
        List<PostFunctionDescriptors.Entry> removed=PostFunctionDescriptors.remove(action,chosen);
        for(PostFunctionDescriptors.Entry entry:removed) {
            StringBuilder line=new StringBuilder("REMOVE_POST_FUNCTION: ").append(actionId).append(" position ").append(entry.position()).append(' ').append(entry.kind())
                    .append(" fingerprint ").append(RuleDescriptorSupport.functionFingerprint(entry.function()));
            switch(entry.kind()) {
                case UPDATE_ISSUE_FIELD -> line.append(" fieldId ").append(entry.fieldId()).append(" value '").append(PostFunctionDescriptors.shown(entry.value())).append('\'');
                case OTHER -> {
                    if(entry.className()!=null && !entry.className().isEmpty()) line.append(" className ").append(entry.className());
                    if(entry.cannedScript()!=null) line.append(" cannedScript ").append(entry.cannedScript());
                    OtherRuleDetails details=RuleDescriptorSupport.extractOtherDetails(entry.function().getArgs(),new RuleDescriptorSupport.Budget());
                    if(details!=null && details.getNote()!=null) line.append(" note \"").append(details.getNote()).append('"');
                }
                default -> { }
            }
            diff.add(line.toString());
        }
        return removed;
    }
    private static List<String> postFunctionFingerprints(ActionDescriptor action) {
        List<String> fingerprints=new ArrayList<>();
        for(PostFunctionDescriptors.Entry entry:PostFunctionDescriptors.read(action)) fingerprints.add(RuleDescriptorSupport.functionFingerprint(entry.function()));
        return fingerprints;
    }
    /** The final post-functions of the unconditional result with the values get_workflow_postfunctions returns for them. */
    private static List<Map<String,Object>> postFunctionsView(ActionDescriptor action) {
        List<Map<String,Object>> view=new ArrayList<>();
        for(PostFunctionDescriptors.Entry entry:PostFunctionDescriptors.read(action))
            view.add(map("position",entry.position(),"kind",entry.kind().name(),"className",entry.className(),"cannedScript",entry.cannedScript(),"fieldId",entry.fieldId(),"value",entry.value()));
        return view;
    }
    private PostFunctionDescriptors.Candidate postFunction(WorkflowConfigurationPlan p,PostFunction postFunction) {
        if(postFunction==null) fail("VALIDATION_ERROR","addPostFunctions cannot contain null.");
        String template=postFunction.template();PostFunctionParameters params=postFunction.parameters();
        boolean bare=params==null || (params.fieldId()==null && params.value()==null);
        if("assign_to_reporter".equals(template) || "assign_to_current_user".equals(template)) {
            if(!bare) fail("VALIDATION_ERROR",template+" takes no parameters: omit parameters or send {}.");
            return "assign_to_reporter".equals(template)?PostFunctionDescriptors.Candidate.reporter():PostFunctionDescriptors.Candidate.currentUser();
        }
        if(!"update_issue_field".equals(template)) fail("VALIDATION_ERROR","Unknown post-function template '"+template+"'; use update_issue_field, assign_to_reporter or assign_to_current_user.");
        if(params==null || params.fieldId()==null || params.value()==null) fail("VALIDATION_ERROR","update_issue_field requires parameters.fieldId and parameters.value.");
        String field=params.fieldId(),value=params.value();
        if("resolution".equals(field)) fail("VALIDATION_ERROR","update_issue_field cannot set resolution: the resolution of a transition is its resolution rule (UPDATE_TRANSITION.resolution in existing.changes, or the resolution of a created transition).");
        if("assignee".equals(field) || "reporter".equals(field)) fail("VALIDATION_ERROR","update_issue_field cannot set "+field+": use assign_to_reporter or assign_to_current_user.");
        if(!List.of("priority","summary","description","environment").contains(field)) fail("VALIDATION_ERROR","update_issue_field supports only the fields priority, summary, description and environment, not '"+field+"'.");
        if(value.contains("${")) fail("VALIDATION_ERROR","update_issue_field does not support substitutions: '${...}' is not accepted in "+field+".");
        xmlText(value);
        if("priority".equals(field)) {
            if(constants.getPriorityObject(value)==null) fail("VALIDATION_ERROR","update_issue_field priority must be the id of an existing Jira priority; no priority has id '"+value+"'.");
            p.depend("priority:"+value,()->priorityFacts(value));
        } else if(value.isBlank()) fail("VALIDATION_ERROR","update_issue_field "+field+" must be a nonblank value; clearing a field is not supported.");
        else if("summary".equals(field) && (value.indexOf('\n')>=0 || value.indexOf('\r')>=0 || value.length()>255)) fail("VALIDATION_ERROR","update_issue_field summary must be one line of at most 255 characters.");
        return PostFunctionDescriptors.Candidate.update(field,value);
    }
    private Object priorityFacts(String id){com.atlassian.jira.issue.priority.Priority priority=constants.getPriorityObject(id);return priority==null?null:map("id",priority.getId(),"name",priority.getName());}
    private ConditionDescriptors.Candidate condition(WorkflowConfigurationPlan p,Condition condition,List<String> warnings) {
        if(condition==null || condition.parameters()==null) {fail("VALIDATION_ERROR","Condition requires typed parameters.");}
        Parameters params=condition.parameters();
        ConditionDescriptors.NativeCondition nativeCondition=ConditionDescriptors.NativeCondition.forTemplate(condition.template());
        if(nativeCondition!=null) {
            if(params.fieldIds()!=null || params.group()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null)
                fail("VALIDATION_ERROR",nativeCondition.template+" requires empty parameters.");
            return ConditionDescriptors.Candidate.nativeCondition(nativeCondition);
        }
        ConditionDescriptors.UserTemplate userTemplate=ConditionDescriptors.UserTemplate.forTemplate(condition.template());
        if(userTemplate!=null) return userCondition(p,params,userTemplate);
        if("group".equals(condition.template())) {
            if(params.fieldIds()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null) fail("VALIDATION_ERROR","group accepts only parameters.group.");
            String requested=nonblank(params.group(),"parameters.group");Group group=groups.getGroup(requested);
            if(group==null) fail("UNKNOWN_GROUP","No Jira group is named '"+requested+"'.");
            p.depend("group:"+requested,()->groupFacts(requested));
            int count=groups.getUsersInGroupCount(group);
            warnings.add("Group '"+group.getName()+"': observed "+count+" users including inactive users; membership may change."+(count==0?" While the group remains empty nobody satisfies this condition.":""));
            return ConditionDescriptors.Candidate.group(group.getName());
        }
        if(!"project_role".equals(condition.template()) || params.fieldIds()!=null || params.group()!=null || params.userKeys()!=null) fail("VALIDATION_ERROR","Unknown condition template or unsupported parameters.");
        if(params.roles()==null || params.roles().isEmpty() || params.roles().size()>20) fail("VALIDATION_ERROR","project_role requires 1..20 roles.");
        List<Long> ids=new ArrayList<>();
        for(String typed:params.roles()) {
            ProjectRole role=resolveRole(nonblank(typed,"role"));
            if(ids.contains(role.getId())) fail("VALIDATION_ERROR","A project role is listed more than once.");
            ids.add(role.getId());p.depend("role:"+typed,()->roleFacts(resolveRole(typed)));
        }
        scriptRunner(p,"Project role",true);return ConditionDescriptors.Candidate.roles(ids,Boolean.TRUE.equals(params.invert()));
    }
    private ConditionDescriptors.Candidate userCondition(WorkflowConfigurationPlan p,Parameters params,
            ConditionDescriptors.UserTemplate template) {
        boolean userList=template==ConditionDescriptors.UserTemplate.USERS;
        String label=userList?"userKeys":"fieldIds";
        List<String> ids=userList?params.userKeys():params.fieldIds();
        if(params.group()!=null || params.roles()!=null || (userList?params.fieldIds()!=null:params.userKeys()!=null))
            fail("VALIDATION_ERROR",template.template+" accepts only parameters."+label+" and optional invert.");
        if(ids==null || ids.isEmpty() || ids.size()>20) fail("VALIDATION_ERROR","parameters."+label+" requires 1..20 entries.");
        Set<String> found=new HashSet<>();
        for(String id:ids) {
            if(id==null || !template.acceptsId(id) || !found.add(id))
                fail("VALIDATION_ERROR","parameters."+label+" must contain unique, valid "+(userList?"Jira user keys.":"Jira user/group field IDs."));
            if(userList) {
                if(userKey(id)==null) fail("UNKNOWN_USER","No Jira user has key '"+id+"'.");
                p.depend("user-key:"+id,()->userKey(id));
            } else {
                Field field=fields.getField(id);
                if(field==null) fail("UNKNOWN_FIELD","No Jira field has ID '"+id+"'.");
                if(!ConditionDescriptors.USER_SYSTEM_FIELDS.contains(id) && !USER_FIELD_TYPES.contains(customFieldType(field)))
                    fail("VALIDATION_ERROR","Field '"+id+"' is not a supported user/group field.");
                p.depend("user-condition-field:"+id,()->{
                    Field current=fields.getField(id);
                    return current==null?null:map("id",current.getId(),"name",current.getName(),"type",customFieldType(current));
                });
            }
        }
        scriptRunner(p,template.template,true);
        return ConditionDescriptors.Candidate.users(template,ids,Boolean.TRUE.equals(params.invert()));
    }
    private String userKey(String id) {
        ApplicationUser user=users.getUserByKey(id);
        return user!=null && id.equals(user.getKey())?user.getKey():null;
    }
    private static String customFieldType(Field field) {
        return field instanceof CustomField cf && cf.getCustomFieldType()!=null ? cf.getCustomFieldType().getKey() : "";
    }
    private ProjectRole resolveRole(String typed) {
        if(typed.matches("[0-9]+")) {ProjectRole role=null;try{role=roles.getProjectRole(Long.valueOf(typed));}catch(NumberFormatException ignored){}if(role==null) fail("UNKNOWN_ROLE","No project role has ID "+typed);return role;}
        List<ProjectRole> found=new ArrayList<>();for(ProjectRole role:roles.getProjectRoles()) if(typed.equals(role.getName())) found.add(role);
        if(found.isEmpty()) fail("UNKNOWN_ROLE","No project role is named '"+typed+"'.");if(found.size()>1) fail("AMBIGUOUS_ROLE","Several roles have name '"+typed+"'; specify an ID.");return found.get(0);
    }
    private Object groupFacts(String name) {Group group=groups.getGroup(name);return group==null?null:map("name",group.getName(),"empty",groups.getUsersInGroupCount(group)==0);}
    private static Object roleFacts(ProjectRole role){return map("id",role.getId(),"name",role.getName(),"description",role.getDescription());}
    private String roleName(long id){ProjectRole role=roles.getProjectRole(id);return role==null?null:role.getName();}
    private void scriptRunner(WorkflowConfigurationPlan p,String template) {scriptRunner(p,template,false);}
    private void scriptRunner(WorkflowConfigurationPlan p,String template,boolean condition) {
        java.util.function.Supplier<ScriptRunnerStatus> source=condition?gate::conditionStatus:gate::status;
        ScriptRunnerStatus status=source.get();if(!status.isInstalled() || !status.isEnabled()) fail("SCRIPTRUNNER_UNAVAILABLE",template+": "+status.getReason());
        if(!status.isSupported()) fail("SCRIPTRUNNER_VERSION_UNSUPPORTED",template+": installed ScriptRunner version "+status.getVersion()+" is unsupported; this captured configuration is verified only for 9.46.0. "+status.getReason());p.depend(condition?"scriptRunnerCondition":"scriptRunner",()->{ScriptRunnerStatus current=source.get();return map("installed",current.isInstalled(),"enabled",current.isEnabled(),"version",current.getVersion(),"supported",current.isSupported());});
    }
    private List<String> fieldIds(WorkflowConfigurationPlan p,List<String> ids,int max,boolean allowEmpty) {
        if(ids==null || (!allowEmpty && ids.isEmpty()) || ids.size()>max) fail("VALIDATION_ERROR","fieldIds must contain "+(allowEmpty?"0":"1")+".."+max+" fields.");
        Set<String> found=new HashSet<>();for(String id:ids) {
            nonblank(id,"field ID");if(!id.equals(id.trim()) || !found.add(id)) fail("VALIDATION_ERROR","Field IDs must be unique and have no surrounding spaces.");
            if(fields.getOrderableField(id)==null) fail(fields.getField(id)==null?"UNKNOWN_FIELD":"VALIDATION_ERROR","Field '"+id+"' is not an existing orderable field.");
            p.depend("field:"+id,()->fieldFacts(id));
        }return ids;
    }
    private Object fieldFacts(String id){Field field=fields.getOrderableField(id);return field==null?null:map("id",field.getId(),"name",field.getName(),"type",field.getClass().getName());}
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
    /** Jira reads a status created without a description back as null while the request is normalized to ""; both sides compare as trimmed text. */
    static String normalizedDescription(String description){return description==null?"":description.trim();}
    static Object statusFacts(Status status){return status==null?null:map("id",status.getId(),"name",status.getName(),"description",normalizedDescription(status.getDescription()),"category",StatusCatalog.categoryOf(status));}
    private static Object resolutionFacts(Resolution resolution){return resolution==null?null:map("id",resolution.getId(),"name",resolution.getName(),"description",resolution.getDescription());}
    private static void refuseRequestedConditionShape(ActionDescriptor action,ConditionDescriptors.Candidate candidate){
        if(action.getRestriction()!=null) refuseConditionTree(action.getRestriction().getConditionsDescriptor(),candidate);
    }
    private static void refuseConditionTree(ConditionsDescriptor tree,ConditionDescriptors.Candidate candidate){
        if(tree==null || tree.getConditions()==null)return;
        for(Object child:tree.getConditions()) {
            if(child instanceof ConditionsDescriptor nested) refuseConditionTree(nested,candidate);
            else if(child instanceof ConditionDescriptor condition && ConditionDescriptors.unrecognizedShape(condition,candidate)) {
                fail("UNSUPPORTED_DESCRIPTOR","A requested condition template exists in an unrecognized captured form.");
            }
        }
    }
    private static String functionId(int id,String rule){return UUID.nameUUIDFromBytes(("configure_workflow:"+id+":"+rule).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();}
    private static String key(String key,String label){nonblank(key,label);return key;}
    private static String nonblank(String value,String label){if(value==null || value.isBlank())fail("VALIDATION_ERROR",label+" must be nonblank.");return value.trim();}
    private static <T> List<T> list(List<T> values){return values==null?List.of():values;}
    private static void limit(List<?> list,int max,String label){if(list.size()>max)fail("VALIDATION_ERROR",label+" exceeds "+max+".");}
    private static void xmlText(String text){if(text!=null)for(int i=0;i<text.length();){int c=text.codePointAt(i);if(!(c==9 || c==10 || c==13 || (c>=32 && c<=0xD7FF) || (c>=0xE000 && c<=0xFFFD) || (c>=0x10000 && c<=0x10FFFF)))fail("VALIDATION_ERROR","Text contains a character not representable in XML.");i+=Character.charCount(c);}}
    private static void fail(String code,String message){throw new ConfigurationFailure(code,message);}
}
