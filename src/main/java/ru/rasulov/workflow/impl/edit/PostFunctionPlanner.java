package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.config.ConstantsManager;
import com.opensymphony.workflow.loader.ActionDescriptor;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.edit.OtherRuleDetails;
import ru.rasulov.workflow.api.dto.edit.ScriptRunnerStatus;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.WorkflowConfigurationPlan.map;
import static ru.rasulov.workflow.impl.edit.PlannerSupport.*;

/** Plans removePostFunctions and addPostFunctions (templates and copy_existing) of one transition rule of configure_workflow. */
final class PostFunctionPlanner {
    private final ConstantsManager constants;
    private final ScriptRunnerGate gate;
    PostFunctionPlanner(ConstantsManager constants,ScriptRunnerGate gate) {this.constants=constants;this.gate=gate;}
    /** Validates every requested function before any is applied, then adds the missing ones in request order. */
    void planPostFunctions(WorkflowConfigurationPlan p,DescriptorFacts.Located located,List<PostFunction> requested,List<PostFunctionDescriptors.Entry> removed,List<String> diff,List<String> warnings) {
        int actionId=located.id();ActionDescriptor action=located.action();
        List<PostFunctionDescriptors.Candidate> candidates=new ArrayList<>();
        for(PostFunction postFunction:requested)candidates.add(postFunction(p,located,postFunction));
        String boundary=PostFunctionDescriptors.boundary(located);
        if(boundary!=null) fail("UNSUPPORTED_DESCRIPTOR","Transition "+actionId+" '"+action.getName()+"' cannot take post-functions: "+boundary+"; only a plain local or global transition with one unconditional result does.");
        for(PostFunctionDescriptors.Candidate candidate:candidates) for(PostFunctionDescriptors.Entry gone:removed)
            if(PostFunctionDescriptors.matches(gone,candidate)) fail("VALIDATION_ERROR","Transition "+actionId+" '"+action.getName()+"': removePostFunctions removes "+candidate.label()+" at position "+gone.position()+" and addPostFunctions adds it again in the same rule. That is a rearrangement, which is not supported: drop one of the two.");
        for(PostFunctionDescriptors.Candidate candidate:candidates) {
            PostFunctionDescriptors.Check check=PostFunctionDescriptors.check(action,candidate);
            if(check.outcome()==PostFunctionDescriptors.Outcome.UNSUPPORTED) fail("UNSUPPORTED_DESCRIPTOR","Transition "+actionId+": "+check.reason());
            if(check.outcome()==PostFunctionDescriptors.Outcome.CONFLICT) fail("VALIDATION_ERROR","Transition "+actionId+": "+check.reason());
            if(check.outcome()==PostFunctionDescriptors.Outcome.UNCHANGED) {diff.add("UNCHANGED_POST_FUNCTION: "+actionId+" "+candidate.label()+" is already present; it is not duplicated");continue;}
            if(candidate.copy()!=null) {
                String id=candidate.copy().args().get("FIELD_FUNCTION_ID");
                if(id!=null) for(PostFunctionDescriptors.Entry present:PostFunctionDescriptors.read(action))
                    if(id.equals(present.function().getArgs().get("FIELD_FUNCTION_ID"))) fail("VALIDATION_ERROR","Transition "+actionId+" '"+action.getName()+"': "+candidate.label()+" would get the function id "+id+" that another post-function of the transition or another copy of this plan already has. Nothing is copied; copy it with a different argOverrides value or in a separate plan.");
            }
            PostFunctionDescriptors.Placement placed=PostFunctionDescriptors.apply(action,candidate);
            diff.add("ADD_POST_FUNCTION: "+actionId+" "+candidate.label()+" at position "+placed.position()+(placed.before()==null?" (at the end of the transition's post-functions)":", right before "+placed.before())+(candidate.copy()==null?"":candidate.copy().overridesText()));
            if(candidate.copy()!=null)
                warnings.add("Transition '"+action.getName()+"' ("+actionId+"): the copied post-function "+PostFunctionDescriptors.simple(candidate.copy().args().get("class.name"))+" runs on every execution of the transition, as on transition "+candidate.copy().fromActionId()+"; Control does not check what it does.");
            if(candidate.kind()==PostFunctionDescriptors.Kind.UPDATE_ISSUE_FIELD)
                warnings.add("Transition '"+action.getName()+"' ("+actionId+"): update_issue_field "+candidate.fieldId()+" is overwritten with the requested value on every execution of the transition.");
        }
    }
    /**
     * Checks every address of removePostFunctions of one transition against the post-functions as they were read, then removes:
     * nothing changes before the last check has passed. Positions and fingerprints are of the version in existing.version; only
     * an exact fingerprint match on the named position removes a function, never a system function and never a resolution writer.
     */
    List<PostFunctionDescriptors.Entry> removePostFunctions(WorkflowConfigurationPlan p,DescriptorFacts.Located located,List<RemovePostFunction> removals,List<String> diff) {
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
    static List<Map<String,Object>> postFunctionsView(ActionDescriptor action) {
        List<Map<String,Object>> view=new ArrayList<>();
        for(PostFunctionDescriptors.Entry entry:PostFunctionDescriptors.read(action))
            view.add(map("position",entry.position(),"kind",entry.kind().name(),"className",entry.className(),"cannedScript",entry.cannedScript(),"fieldId",entry.fieldId(),"value",entry.value()));
        return view;
    }
    /**
     * copy_existing: the function at {@code position} of transition {@code fromActionId} of the version that get_workflow_postfunctions
     * read (p.target), addressed like removePostFunctions. Every check is made before anything is changed. Only a function of an unrecognized
     * (OTHER) form is copied: the recognized kinds have templates with their own checks. The copy keeps type, name and arguments of the source
     * and takes new values only for the arguments of {@link PostFunctionDescriptors#replaceableArgs} that the source has.
     */
    private PostFunctionDescriptors.Candidate copyExisting(WorkflowConfigurationPlan p,DescriptorFacts.Located target,PostFunctionParameters params) {
        if(p.target==null) fail("VALIDATION_ERROR","copy_existing copies a post-function that get_workflow_postfunctions read from a workflow that exists: use existing, not create.");
        if(params==null || params.fromActionId()==null || params.position()==null || params.expectedFingerprint()==null) fail("VALIDATION_ERROR","copy_existing requires parameters.fromActionId, parameters.position and parameters.expectedFingerprint, as get_workflow_postfunctions returns them for the source.");
        if(params.fieldId()!=null || params.value()!=null) fail("VALIDATION_ERROR","copy_existing takes fromActionId, position, expectedFingerprint and argOverrides, not fieldId or value.");
        int from=params.fromActionId(),position=params.position();
        String label="copy_existing from transition "+from+" position "+position;
        DescriptorFacts.Located source=DescriptorFacts.locate(p.target.descriptor).get(from);
        if(source==null) fail("UNKNOWN_TRANSITION",label+": no transition has actionId "+from+" in the version that get_workflow_postfunctions read.");
        String boundary=PostFunctionDescriptors.boundary(source);
        if(boundary!=null) fail("UNSUPPORTED_DESCRIPTOR",label+": transition "+from+" cannot be a source of post-functions: "+boundary+"; only a plain local or global transition with one unconditional result is.");
        List<PostFunctionDescriptors.Entry> entries=PostFunctionDescriptors.read(source.action());
        if(position<1 || position>entries.size()) fail("VALIDATION_ERROR",label+": position "+position+" is outside 1.."+entries.size()+", the post-functions of transition "+from+". Read get_workflow_postfunctions again.");
        if(!params.expectedFingerprint().matches("[0-9a-f]{64}")) fail("VALIDATION_ERROR",label+": expectedFingerprint must be the 64 lowercase hex characters that get_workflow_postfunctions returned.");
        PostFunctionDescriptors.Entry entry=entries.get(position-1);
        if(!RuleDescriptorSupport.functionFingerprint(entry.function()).equals(params.expectedFingerprint()))
            fail("VALIDATION_ERROR",label+": the post-function at position "+position+" is not the one that was read. Nothing is copied. Read get_workflow_postfunctions again for this version and send the position and fingerprint it returns.");
        switch(PostFunctionDescriptors.removalRefusal(entry)) {
            case STANDARD -> fail("UNSUPPORTED_DESCRIPTOR",label+": position "+position+" is "+PostFunctionDescriptors.simple(entry.className())+", a system post-function of Jira; it is not copied.");
            case RESOLUTION_WRITER -> fail("VALIDATION_ERROR",label+": position "+position+" writes the resolution of the transition; it is not copied. The resolution is changed with existing.changes UPDATE_TRANSITION.");
            default -> { }
        }
        switch(entry.kind()) {
            case UPDATE_ISSUE_FIELD -> fail("VALIDATION_ERROR",label+": position "+position+" is an Update Issue Field function; add it with the template update_issue_field.");
            case ASSIGN_TO_REPORTER -> fail("VALIDATION_ERROR",label+": position "+position+" is an Assign to Reporter function; add it with the template assign_to_reporter.");
            case ASSIGN_TO_CURRENT_USER -> fail("VALIDATION_ERROR",label+": position "+position+" is an Assign to Current User function; add it with the template assign_to_current_user.");
            default -> { }
        }
        Map<String,String> sourceArgs=new LinkedHashMap<>();
        for(Map.Entry<?,?> arg:((Map<?,?>)entry.function().getArgs()).entrySet()) sourceArgs.put(String.valueOf(arg.getKey()),String.valueOf(arg.getValue()));
        if(params.argOverrides()!=null && params.argOverrides().size()>12) fail("VALIDATION_ERROR",label+": argOverrides exceeds 12.");
        Map<String,String> overrides=new TreeMap<>();
        if(params.argOverrides()!=null) for(ConfigureWorkflowRequest.ArgOverride override:params.argOverrides()) {
            if(override==null || override.key()==null || override.key().isEmpty() || override.value()==null) fail("VALIDATION_ERROR",label+": every argOverrides entry requires a nonempty key and a value.");
            if(overrides.put(override.key(),override.value())!=null) fail("VALIDATION_ERROR",label+": argOverrides key '"+PostFunctionDescriptors.shownKey(override.key())+"' is listed more than once.");
        }
        if(!overrides.isEmpty()) checkOverrides(label,entry.function().getType(),sourceArgs,overrides);
        if(entry.className()!=null && entry.className().startsWith("com.onresolve.")) {
            ScriptRunnerStatus status=gate.status();
            if(!status.isInstalled() || !status.isEnabled()) fail("SCRIPTRUNNER_UNAVAILABLE",label+": "+status.getReason());
            p.depend("scriptRunner",()->{ScriptRunnerStatus current=gate.status();return map("installed",current.isInstalled(),"enabled",current.isEnabled());});
        }
        Map<String,String> args=new LinkedHashMap<>(sourceArgs);
        if(args.containsKey("FIELD_FUNCTION_ID")) args.put("FIELD_FUNCTION_ID",functionId(target.id(),"copy:"+from+":"+position+":"+String.join("\n",overrides.entrySet().stream().map(e->e.getKey()+"="+e.getValue()).toList())));
        args.putAll(overrides);
        return PostFunctionDescriptors.Candidate.copy(new PostFunctionDescriptors.Copy(from,position,entry.function().getType(),entry.function().getName(),args,overrides,sourceArgs));
    }
    /** The white list first, then every key, then every value; keys in their natural order. Override values never enter a refusal. */
    private static void checkOverrides(String label,String type,Map<String,String> sourceArgs,Map<String,String> overrides) {
        Set<String> replaceable=PostFunctionDescriptors.replaceableArgs(type,sourceArgs);
        if(replaceable.isEmpty()) fail("VALIDATION_ERROR",label+": argOverrides cannot replace '"+PostFunctionDescriptors.shownKey(overrides.keySet().iterator().next())+"': "+PostFunctionDescriptors.irreplaceableReason(type,sourceArgs)+". Copy the function without argOverrides.");
        for(String key:overrides.keySet()) {
            boolean listed=replaceable.contains(key);
            if(listed && sourceArgs.containsKey(key)) continue;
            List<String> present=new ArrayList<>();
            for(String candidate:new TreeSet<>(replaceable)) if(sourceArgs.containsKey(candidate)) present.add(candidate);
            String shown=PostFunctionDescriptors.shownKey(key);
            fail("VALIDATION_ERROR",label+(listed?": argOverrides key '"+shown+"' is not an argument of the source function":": argOverrides cannot replace '"+shown+"'")
                    +". Arguments that can be replaced: "+(present.isEmpty()?"none":String.join(", ",present))+".");
        }
        for(Map.Entry<String,String> override:overrides.entrySet()) {
            String key=override.getKey(),value=override.getValue();
            if(value.length()>1000) fail("VALIDATION_ERROR",label+": argOverrides value of '"+PostFunctionDescriptors.shownKey(key)+"' is longer than 1000 characters.");
            xmlText(value);
            // A value the preview would redact could hide a part of the override; a sensitive key is masked as a whole.
            if(!RuleDescriptorSupport.sensitiveKey(key) && !RuleDescriptorSupport.shownArg(key,value).equals(value))
                fail("VALIDATION_ERROR",label+": argOverrides value of '"+PostFunctionDescriptors.shownKey(key)+"' looks like it contains a secret, so the preview could not show it in full. Nothing is copied.");
        }
    }
    private PostFunctionDescriptors.Candidate postFunction(WorkflowConfigurationPlan p,DescriptorFacts.Located target,PostFunction postFunction) {
        if(postFunction==null) fail("VALIDATION_ERROR","addPostFunctions cannot contain null.");
        String template=postFunction.template();PostFunctionParameters params=postFunction.parameters();
        if("copy_existing".equals(template)) return copyExisting(p,target,params);
        if(params!=null && (params.fromActionId()!=null || params.position()!=null || params.expectedFingerprint()!=null || params.argOverrides()!=null))
            fail("VALIDATION_ERROR",template+" does not take fromActionId, position, expectedFingerprint or argOverrides: they belong to copy_existing.");
        boolean bare=params==null || (params.fieldId()==null && params.value()==null);
        if("assign_to_reporter".equals(template) || "assign_to_current_user".equals(template)) {
            if(!bare) fail("VALIDATION_ERROR",template+" takes no parameters: omit parameters or send {}.");
            return "assign_to_reporter".equals(template)?PostFunctionDescriptors.Candidate.reporter():PostFunctionDescriptors.Candidate.currentUser();
        }
        if(!"update_issue_field".equals(template)) fail("VALIDATION_ERROR","Unknown post-function template '"+template+"'; use update_issue_field, assign_to_reporter, assign_to_current_user or copy_existing.");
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
}
