package ru.rasulov.workflow.impl.edit;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.issue.fields.Field;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.opensymphony.workflow.loader.ActionDescriptor;
import com.opensymphony.workflow.loader.ConditionsDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView;
import ru.rasulov.workflow.api.dto.edit.WorkflowConditionsView.ConditionNode;
import ru.rasulov.workflow.impl.StatusCatalog;
import ru.rasulov.workflow.impl.condition.PreviousStatusHistory;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.PlannerSupport.*;

/** Plans condition changes of one transition rule of configure_workflow. */
final class ConditionPlanner {
    private static final Set<String> USER_FIELD_TYPES = Set.of(
            "com.atlassian.jira.plugin.system.customfieldtypes:userpicker",
            "com.atlassian.jira.plugin.system.customfieldtypes:multiuserpicker",
            "com.atlassian.jira.plugin.system.customfieldtypes:grouppicker",
            "com.atlassian.jira.plugin.system.customfieldtypes:multigrouppicker",
            "com.atlassian.servicedesk:sd-request-participants");
    private final StatusCatalog statuses;
    private final GroupManager groups;
    private final FieldManager fields;
    private final UserManager users;
    private final PlannerLookups lookups;
    ConditionPlanner(StatusCatalog statuses,GroupManager groups,FieldManager fields,UserManager users,PlannerLookups lookups) {
        this.statuses=statuses;this.groups=groups;this.fields=fields;this.users=users;this.lookups=lookups;
    }
    /**
     * Removes the conditions of one transition that the request addresses by path and fingerprint of get_workflow_conditions,
     * after checking all of them: nothing changes before the last check has passed. Diff lines name only what the tree
     * reader shows, never raw arguments or script text.
     */
    void removeConditions(ActionDescriptor action,int actionId,List<RemoveCondition> removals,List<String> diff,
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
                case WorkflowConditionsView.PREVIOUS_STATUS -> {line.append(" statusId ").append(node.getStatusId()).append(" mode ").append(node.getMode());if(Boolean.TRUE.equals(node.getInverted()))line.append(" inverted");}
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
    /** Adds the requested conditions to the AND root in request order; a condition that is already present is not added again. */
    void addConditions(WorkflowConfigurationPlan p,DescriptorFacts.Located located,int actionId,List<Condition> conditions,List<String> diff,
            List<String> warnings,List<ConditionDescriptors.PreviousStatus> addedPrevious,Set<Integer> flatAdded) {
        ActionDescriptor action=located.action();
        for(Condition condition:conditions) {
            ConditionDescriptors.Candidate candidate=condition(p,condition,warnings);
            if(located.kind()==DescriptorFacts.Kind.INITIAL && (candidate.userList()!=null || candidate.previousStatus()!=null
                    || candidate.nativeCondition()==ConditionDescriptors.NativeCondition.HIDE))
                fail("UNSUPPORTED_DESCRIPTOR","Cannot add "+condition.template()+" to the initial Create transition."
                        +(candidate.previousStatus()!=null?" An issue that is being created has no status history.":""));
            refuseRequestedConditionShape(action,candidate);
            ConditionDescriptors.Check check=ConditionDescriptors.check(action,candidate);
            if(check.outcome()==ConditionDescriptors.Outcome.UNSUPPORTED) fail("UNSUPPORTED_DESCRIPTOR",check.reason());
            if(check.outcome()==ConditionDescriptors.Outcome.CONFLICT) fail("VALIDATION_ERROR","Transition "+actionId+" '"+action.getName()+"': "+check.reason());
            if(check.outcome()==ConditionDescriptors.Outcome.ADD) {
                flatAdded.add(actionId);
                ConditionDescriptors.apply(action,candidate,candidate.usesScriptRunner() ? functionId(actionId,candidate.functionIdSeed()) : null);
                if(candidate.previousStatus()!=null) {
                    ConditionDescriptors.PreviousStatus previous=candidate.previousStatus();
                    String statusName=statuses.findById(previous.statusId()).getName();
                    diff.add("ADD_CONDITION: "+actionId+" previous_status statusId "+previous.statusId()+" '"+statusName+"' mode "+previous.mode()+(previous.inverted()?" inverted":""));
                    warnings.add(previousStatusWarning(action,actionId,previous,statusName));
                    addedPrevious.add(previous);
                } else
                diff.add("ADD_CONDITION: "+actionId+" "+candidate);
                if(candidate.userList()!=null && candidate.userList().inverted()) {
                    warnings.add("Transition '"+action.getName()+"' ("+actionId+"): inverted "+condition.template()
                            +" does not block anonymous users if Jira permissions otherwise allow them to execute the transition.");
                }
            }
        }
    }
    /**
     * Applies the conditionTree of one transition: every row is checked against the tree as get_workflow_conditions read it before anything
     * changes. The preview says what the plan does; it never claims that the new tree gives less access than the old one.
     */
    void treeConditions(WorkflowConfigurationPlan p,DescriptorFacts.Located located,ConditionTree tree,List<String> diff,List<String> warnings,
            List<String> widening,List<String> notes,List<ConditionDescriptors.PreviousStatus> addedPrevious,Set<Integer> treeActions) {
        int actionId=located.id();ActionDescriptor action=located.action();
        String name="Transition '"+action.getName()+"' ("+actionId+")";
        ConditionTreeEditor.Result result=ConditionTreeEditor.apply(action,actionId,list(tree.nodes()),"Transition "+actionId+" '"+action.getName()+"'",
                row->treeCandidate(p,located,row,warnings),(candidate,path)->functionId(actionId,"tree:"+path+":"+candidate.functionIdSeed()));
        treeActions.add(actionId);
        if(!result.changed()) return;
        diff.addAll(result.diff());
        for(List<Integer> path:result.widenedToOr()) widening.add(name+": the group at path "+path+" changes from AND to OR; a user who satisfies only one of its branches now passes, so access can WIDEN.");
        for(List<Integer> path:result.orWithNewAlternatives()) widening.add(name+": a new alternative is added to the OR group at path "+path+"; a user who satisfies only that alternative now passes, so access can WIDEN.");
        for(List<Integer> path:result.orWrappers()) widening.add(name+": the new OR group at path "+path+" wraps existing conditions together with others; a user who satisfies only one of its branches passes, so access can WIDEN.");
        for(ConditionTreeEditor.Added added:result.added()) {
            ConditionDescriptors.Candidate candidate=added.candidate();
            if(candidate.previousStatus()!=null) {
                ConditionDescriptors.PreviousStatus previous=candidate.previousStatus();
                warnings.add(treePreviousStatusWarning(name,added.path(),previous,statuses.findById(previous.statusId()).getName()));
                addedPrevious.add(previous);
            }
            if(candidate.userList()!=null && candidate.userList().inverted())
                warnings.add(name+": inverted "+candidate.userList().template().template+" does not block anonymous users if Jira permissions otherwise allow them to execute the transition.");
        }
        if(result.before()!=null) notes.add(name+": Control does not prove whether the new expression lets in more, fewer or the same users than the previous one; compare CONDITION_EXPRESSION_BEFORE and CONDITION_EXPRESSION_AFTER in the diff.");
        List<List<Integer>> others=new ArrayList<>();
        collectOther(result.after(),others);
        if(!others.isEmpty()) notes.add(name+": the tree contains "+others.size()+" unrecognized (OTHER) condition(s) at "+others+"; Control does not evaluate them, so what this plan does to the access is unknown.");
    }
    private static void collectOther(ConditionNode node,List<List<Integer>> into) {
        if(node==null) return;
        if(WorkflowConditionsView.OTHER.equals(node.getKind())) into.add(node.getPath());
        else if(node.getChildren()!=null) for(ConditionNode child:node.getChildren()) collectOther(child,into);
    }
    private ConditionDescriptors.Candidate treeCandidate(WorkflowConfigurationPlan p,DescriptorFacts.Located located,TreeNode row,List<String> warnings) {
        ConditionDescriptors.Candidate candidate=condition(p,new Condition(row.template(),row.parameters()),warnings);
        if(located.kind()==DescriptorFacts.Kind.INITIAL && (candidate.userList()!=null || candidate.previousStatus()!=null
                || candidate.nativeCondition()==ConditionDescriptors.NativeCondition.HIDE))
            fail("UNSUPPORTED_DESCRIPTOR","Cannot add "+row.template()+" to the initial Create transition."
                    +(candidate.previousStatus()!=null?" An issue that is being created has no status history.":""));
        refuseRequestedConditionShape(located.action(),candidate);
        return candidate;
    }
    private static String previousStatusWarning(ActionDescriptor action,int actionId,ConditionDescriptors.PreviousStatus previous,String statusName) {
        return "Transition '"+action.getName()+"' ("+actionId+"): available only when "+(previous.inverted()?"NOT: ":"")+previousStatusFragment(previous,statusName)
                +". An issue without status changes counts as never having been in it. If Jira cannot read the issue history, the transition is unavailable even when inverted.";
    }
    /** A previous_status leaf of a tree: it says what that one condition needs, never what the whole transition needs, which the groups around it decide. */
    private static String treePreviousStatusWarning(String transition,List<Integer> path,ConditionDescriptors.PreviousStatus previous,String statusName) {
        return transition+": the previous_status condition at path "+path+" is satisfied only when "+(previous.inverted()?"NOT: ":"")+previousStatusFragment(previous,statusName)
                +". The result for the transition is determined by the group operators of the tree (see CONDITION_EXPRESSION_AFTER)."
                +" An issue without status changes counts as never having been in it. If Jira cannot read the issue history, this condition may not be satisfied even when inverted.";
    }
    private static String previousStatusFragment(ConditionDescriptors.PreviousStatus previous,String statusName) {
        return previous.mode()==PreviousStatusHistory.Mode.IMMEDIATELY_PREVIOUS
                    ?"the issue came into its current status directly from '"+statusName+"' ("+previous.statusId()+")"
                    :"the issue has left status '"+statusName+"' ("+previous.statusId()+") at least once before (staying in it now does not count)";
    }
    private ConditionDescriptors.Candidate condition(WorkflowConfigurationPlan p,Condition condition,List<String> warnings) {
        if(condition==null || condition.parameters()==null) {fail("VALIDATION_ERROR","Condition requires typed parameters.");}
        Parameters params=condition.parameters();
        ConditionDescriptors.NativeCondition nativeCondition=ConditionDescriptors.NativeCondition.forTemplate(condition.template());
        if(nativeCondition!=null) {
            if(params.fieldIds()!=null || params.group()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null || params.statusId()!=null || params.mode()!=null)
                fail("VALIDATION_ERROR",nativeCondition.template+" requires empty parameters.");
            return ConditionDescriptors.Candidate.nativeCondition(nativeCondition);
        }
        if("previous_status".equals(condition.template())) return previousStatusCondition(p,params);
        ConditionDescriptors.UserTemplate userTemplate=ConditionDescriptors.UserTemplate.forTemplate(condition.template());
        if(userTemplate!=null) return userCondition(p,params,userTemplate);
        if("group".equals(condition.template())) {
            if(params.fieldIds()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null || params.statusId()!=null || params.mode()!=null) fail("VALIDATION_ERROR","group accepts only parameters.group.");
            String requested=nonblank(params.group(),"parameters.group");Group group=groups.getGroup(requested);
            if(group==null) fail("UNKNOWN_GROUP","No Jira group is named '"+requested+"'.");
            p.depend("group:"+requested,()->groupFacts(requested));
            int count=groups.getUsersInGroupCount(group);
            warnings.add("Group '"+group.getName()+"': observed "+count+" users including inactive users; membership may change."+(count==0?" While the group remains empty nobody satisfies this condition.":""));
            return ConditionDescriptors.Candidate.group(group.getName());
        }
        if(!"project_role".equals(condition.template()) || params.fieldIds()!=null || params.group()!=null || params.userKeys()!=null || params.statusId()!=null || params.mode()!=null) fail("VALIDATION_ERROR","Unknown condition template or unsupported parameters.");
        if(params.roles()==null || params.roles().isEmpty() || params.roles().size()>20) fail("VALIDATION_ERROR","project_role requires 1..20 roles.");
        List<Long> ids=new ArrayList<>();
        for(String typed:params.roles()) {
            ProjectRole role=lookups.resolveRole(nonblank(typed,"role"));
            if(ids.contains(role.getId())) fail("VALIDATION_ERROR","A project role is listed more than once.");
            ids.add(role.getId());p.depend("role:"+typed,()->roleFacts(lookups.resolveRole(typed)));
        }
        lookups.scriptRunner(p,"Project role",true);return ConditionDescriptors.Candidate.roles(ids,Boolean.TRUE.equals(params.invert()));
    }
    private ConditionDescriptors.Candidate previousStatusCondition(WorkflowConfigurationPlan p,Parameters params) {
        if(params.fieldIds()!=null || params.group()!=null || params.roles()!=null || params.userKeys()!=null)
            fail("VALIDATION_ERROR","previous_status accepts only parameters.statusId, parameters.mode and optional invert.");
        String statusId=params.statusId();
        if(statusId==null || !PreviousStatusHistory.STATUS_ID.matcher(statusId).matches())
            fail("VALIDATION_ERROR","parameters.statusId must be the ID of a Jira status: 1 to 18 digits (take it from get_workflow or list_statuses; names are not accepted).");
        PreviousStatusHistory.Mode mode=PreviousStatusHistory.Mode.of(params.mode());
        if(mode==null) fail("VALIDATION_ERROR","parameters.mode must be IMMEDIATELY_PREVIOUS or ANY_PREVIOUS.");
        if(statuses.findById(statusId)==null) fail("UNKNOWN_STATUS","No Jira status has ID '"+statusId+"'.");
        p.depend("previous-status:"+statusId,()->statusFacts(statuses.findById(statusId)));
        return ConditionDescriptors.Candidate.previousStatus(statusId,mode,Boolean.TRUE.equals(params.invert()));
    }
    private ConditionDescriptors.Candidate userCondition(WorkflowConfigurationPlan p,Parameters params,
            ConditionDescriptors.UserTemplate template) {
        boolean userList=template==ConditionDescriptors.UserTemplate.USERS;
        String label=userList?"userKeys":"fieldIds";
        List<String> ids=userList?params.userKeys():params.fieldIds();
        if(params.group()!=null || params.roles()!=null || params.statusId()!=null || params.mode()!=null || (userList?params.fieldIds()!=null:params.userKeys()!=null))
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
        lookups.scriptRunner(p,template.template,true);
        return ConditionDescriptors.Candidate.users(template,ids,Boolean.TRUE.equals(params.invert()));
    }
    private String userKey(String id) {
        ApplicationUser user=users.getUserByKey(id);
        return user!=null && id.equals(user.getKey())?user.getKey():null;
    }
    private static String customFieldType(Field field) {
        return field instanceof CustomField cf && cf.getCustomFieldType()!=null ? cf.getCustomFieldType().getKey() : "";
    }
    private Object groupFacts(String name) {Group group=groups.getGroup(name);return group==null?null:map("name",group.getName(),"empty",groups.getUsersInGroupCount(group)==0);}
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
}
