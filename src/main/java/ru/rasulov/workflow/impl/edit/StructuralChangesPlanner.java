package ru.rasulov.workflow.impl.edit;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.Existing;
import ru.rasulov.workflow.api.dto.edit.WorkflowChange;
import ru.rasulov.workflow.impl.StatusCatalog;
import ru.rasulov.workflow.impl.WorkflowRequestValidator;
import ru.rasulov.workflow.impl.ResolvedWorkflow.WorkflowStatus;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.PlannerSupport.*;

/** Plans existing.changes of configure_workflow: occupancy of removed steps, added statuses, the patched graph, step properties and structural screens. */
final class StructuralChangesPlanner {
    private final WorkflowInspector inspector;
    private final WorkflowRequestValidator graphValidator;
    private final StatusCatalog statuses;
    private final ConstantsManager constants;
    private final GroupManager groups;
    private final UserManager users;
    private final StepOccupancy occupancy;
    private final PlannerLookups lookups;
    StructuralChangesPlanner(WorkflowInspector inspector,WorkflowRequestValidator graphValidator,StatusCatalog statuses,ConstantsManager constants,
            GroupManager groups,UserManager users,StepOccupancy occupancy,PlannerLookups lookups) {
        this.inspector=inspector;this.graphValidator=graphValidator;this.statuses=statuses;this.constants=constants;
        this.groups=groups;this.users=users;this.occupancy=occupancy;this.lookups=lookups;
    }
    void plan(WorkflowConfigurationPlan p,Existing existing,ApplicationUser user,List<String> warnings,List<Map<String,Object>> objects,
            List<String> diff,Map<String,Integer> keys,Set<Integer> finalChecks,Set<Integer> structuralScreens) {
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
        String activeStepPropTail=p.target.mode!=EditTarget.Mode.INACTIVE_SAVE
                ?" The effect takes place only after publish_workflow_draft and affects all projects in consumers.":"";
        String permSchemeNote=" Effective access also depends on the project's permission scheme, which Control does not compute.";
        for(WorkflowDescriptorPatcher.StepPropertyChange prop:patched.stepProperties()) {
            objects.add(map("kind","STEP_PROPERTY","stepId",prop.stepId(),"statusId",prop.statusId(),
                    "key",prop.key(),"before",prop.before(),"after",prop.after()));
            if(DescriptorFacts.EDIT_ALLOWED_META.equals(prop.key())) {
                if("false".equals(prop.after())) {
                    warnings.add("EDIT_BLOCKED: step "+prop.stepId()+" (status "+prop.statusId()
                            +") sets jira.issue.editable='false', blocking issue editing in this status of workflow '"
                            +p.name+"'."+permSchemeNote+activeStepPropTail);
                } else if("false".equals(prop.before()) && (prop.after()==null || "true".equals(prop.after()))) {
                    warnings.add("EDIT_UNBLOCKED: step "+prop.stepId()+" (status "+prop.statusId()
                            +") removes or relaxes jira.issue.editable='false' in workflow '"+p.name+"'."
                            +permSchemeNote+activeStepPropTail);
                }
            } else if(prop.key().startsWith(DescriptorFacts.PERMISSION_META_PREFIX)) {
                String code=switch(prop.op()) {
                    case "ADD_STEP_PROPERTY" -> "PERMISSION_RESTRICTED";
                    case "UPDATE_STEP_PROPERTY" -> "PERMISSION_CHANGED";
                    default -> "PERMISSION_RELAXED";
                };
                warnings.add(code+": step "+prop.stepId()+" (status "+prop.statusId()+") "+prop.op()
                        +" '"+prop.key()+"' "+DescriptorDiff.formatPropertyValue(prop.before())+" -> "
                        +DescriptorDiff.formatPropertyValue(prop.after())+" in workflow '"+p.name+"'."
                        +permSchemeNote+activeStepPropTail);
            }
        }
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
            public String resolvePermissionValue(String type,String value) {
                return switch(type) {
                    case "group" -> {
                        Group group=groups.getGroup(value);
                        if(group==null) fail("UNKNOWN_GROUP","No Jira group is named '"+value+"'.");
                        p.depend("step-prop-group:"+value,()->lookups.groupLookupFacts(value));
                        yield value;
                    }
                    case "projectrole" -> {
                        ProjectRole role=lookups.resolveRole(value);
                        p.depend("step-prop-role:"+value,()->lookups.roleLookupFacts(value));
                        yield String.valueOf(role.getId());
                    }
                    case "user" -> {
                        ApplicationUser target=users.getUserByName(value);
                        if(target==null) fail("UNKNOWN_USER","No Jira user has username '"+value+"'.");
                        p.depend("step-prop-user:"+value,()->lookups.userLookupFacts(value));
                        yield value;
                    }
                    default -> value;
                };
            }
        };
    }
    static void bindStatus(WorkflowConfigurationPlan p,WorkflowConfigurationPlan.StatusIntent intent) {
        for(com.opensymphony.workflow.loader.StepDescriptor step:DescriptorFacts.steps(p.descriptor))
            if(intent.token.equals(DescriptorFacts.statusId(step))) {intent.stepId=step.getId();return;}
        fail("VALIDATION_ERROR","Added status has no bound descriptor step.");
    }
    List<Object> statusCandidates(String name) {
        List<Object> facts=new ArrayList<>();
        for(Status status:statuses.findAll(name))facts.add(statusFacts(status));
        return facts;
    }
}
