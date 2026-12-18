package ru.rasulov.workflow.impl.edit;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.issue.fields.Field;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.PlannerSupport.*;

/** Jira lookups that record the dependencies of a configure_workflow plan, shared by its planners. */
final class PlannerLookups {
    private final FieldManager fields;
    private final GroupManager groups;
    private final ProjectRoleManager roles;
    private final UserManager users;
    private final ScriptRunnerGate gate;
    PlannerLookups(FieldManager fields,GroupManager groups,ProjectRoleManager roles,UserManager users,ScriptRunnerGate gate) {
        this.fields=fields;this.groups=groups;this.roles=roles;this.users=users;this.gate=gate;
    }
    ProjectRole resolveRole(String typed) {
        if(typed.matches("[0-9]+")) {ProjectRole role=null;try{role=roles.getProjectRole(Long.valueOf(typed));}catch(NumberFormatException ignored){}if(role==null) fail("UNKNOWN_ROLE","No project role has ID "+typed);return role;}
        List<ProjectRole> found=new ArrayList<>();for(ProjectRole role:roles.getProjectRoles()) if(typed.equals(role.getName())) found.add(role);
        if(found.isEmpty()) fail("UNKNOWN_ROLE","No project role is named '"+typed+"'.");if(found.size()>1) fail("AMBIGUOUS_ROLE","Several roles have name '"+typed+"'; specify an ID.");return found.get(0);
    }
    Object groupLookupFacts(String name) {Group group=groups.getGroup(name);return group==null?null:map("name",group.getName());}
    Object roleLookupFacts(String typed) {
        if(typed.matches("[0-9]+")) {
            try{ProjectRole role=roles.getProjectRole(Long.valueOf(typed));return role==null?null:roleFacts(role);}
            catch(NumberFormatException ignored){return null;}
        }
        List<ProjectRole> found=new ArrayList<>();
        for(ProjectRole role:roles.getProjectRoles()) if(typed.equals(role.getName())) found.add(role);
        if(found.isEmpty()) return null;
        if(found.size()>1) return "AMBIGUOUS";
        return roleFacts(found.get(0));
    }
    Object userLookupFacts(String username) {ApplicationUser target=users.getUserByName(username);return target==null?null:map("username",target.getUsername(),"key",target.getKey());}
    String roleName(long id){ProjectRole role=roles.getProjectRole(id);return role==null?null:role.getName();}
    void scriptRunner(WorkflowConfigurationPlan p,String template) {scriptRunner(p,template,false);}
    void scriptRunner(WorkflowConfigurationPlan p,String template,boolean condition) {
        java.util.function.Supplier<ScriptRunnerStatus> source=condition?gate::conditionStatus:gate::status;
        ScriptRunnerStatus status=source.get();if(!status.isInstalled() || !status.isEnabled()) fail("SCRIPTRUNNER_UNAVAILABLE",template+": "+status.getReason());
        if(!status.isSupported()) fail("SCRIPTRUNNER_VERSION_UNSUPPORTED",template+": installed ScriptRunner version "+status.getVersion()+" is unsupported; this captured configuration is verified only for 9.46.0. "+status.getReason());p.depend(condition?"scriptRunnerCondition":"scriptRunner",()->{ScriptRunnerStatus current=source.get();return map("installed",current.isInstalled(),"enabled",current.isEnabled(),"version",current.getVersion(),"supported",current.isSupported());});
    }
    List<String> fieldIds(WorkflowConfigurationPlan p,List<String> ids,int max,boolean allowEmpty) {
        if(ids==null || (!allowEmpty && ids.isEmpty()) || ids.size()>max) fail("VALIDATION_ERROR","fieldIds must contain "+(allowEmpty?"0":"1")+".."+max+" fields.");
        Set<String> found=new HashSet<>();for(String id:ids) {
            nonblank(id,"field ID");if(!id.equals(id.trim()) || !found.add(id)) fail("VALIDATION_ERROR","Field IDs must be unique and have no surrounding spaces.");
            if(fields.getOrderableField(id)==null) fail(fields.getField(id)==null?"UNKNOWN_FIELD":"VALIDATION_ERROR","Field '"+id+"' is not an existing orderable field.");
            p.depend("field:"+id,()->fieldFacts(id));
        }return ids;
    }
    Object fieldFacts(String id){Field field=fields.getOrderableField(id);return field==null?null:map("id",field.getId(),"name",field.getName(),"type",field.getClass().getName());}
}
