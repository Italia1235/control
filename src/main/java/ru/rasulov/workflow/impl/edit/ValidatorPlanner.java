package ru.rasulov.workflow.impl.edit;

import com.opensymphony.workflow.loader.ActionDescriptor;
import ru.rasulov.workflow.api.dto.configure.ConfigureWorkflowRequest.*;
import ru.rasulov.workflow.api.dto.edit.OtherRuleDetails;
import ru.rasulov.workflow.api.dto.edit.WorkflowValidatorsView;
import java.util.*;
import static ru.rasulov.workflow.impl.edit.PlannerSupport.*;

/** Plans removeValidators/removeRequiredFields and addValidators of one transition rule of configure_workflow. */
final class ValidatorPlanner {
    private final PlannerLookups lookups;
    ValidatorPlanner(PlannerLookups lookups) {this.lookups=lookups;}
    /**
     * Checks every removal of one transition against its validators as they were read, then removes: nothing changes before
     * the last check has passed. Positions and fingerprints are of the version in existing.version; only an exact
     * fingerprint match on the named position removes a validator.
     */
    void removeValidators(ActionDescriptor action,int actionId,List<RemoveValidator> removals,List<String> removeFields,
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
    /** Adds the requested validators in request order; a validator that is already present is not added again. */
    void addValidators(WorkflowConfigurationPlan p,ActionDescriptor action,int actionId,List<Validator> validators,List<String> diff) {
        for(Validator validator:validators) {
            if(validator==null) fail("VALIDATION_ERROR","Validator cannot be null.");
            Parameters params=validator.parameters();
            if("comment_required".equals(validator.template())) {
                if(params!=null && (params.fieldIds()!=null || params.group()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null || params.statusId()!=null || params.mode()!=null)) fail("VALIDATION_ERROR","comment_required takes no parameters.");
                lookups.scriptRunner(p,"Comment required");
                if(!CommentRequiredDescriptor.present(action)) { CommentRequiredDescriptor.apply(action,functionId(actionId,"comment"));diff.add("ADD_VALIDATOR: "+actionId+" comment_required"); }
            } else if("required_fields".equals(validator.template())) {
                if(params==null || params.group()!=null || params.roles()!=null || params.invert()!=null || params.userKeys()!=null || params.statusId()!=null || params.mode()!=null) fail("VALIDATION_ERROR","required_fields takes only parameters.fieldIds.");
                List<String> ids=lookups.fieldIds(p,params.fieldIds(),50,false);lookups.scriptRunner(p,"Field(s) required");
                RequiredFieldsDescriptor.Change change=RequiredFieldsDescriptor.plan(action,ids);
                if(!change.added().isEmpty()) {RequiredFieldsDescriptor.apply(action,change,functionId(actionId,"fields:"+String.join(",",change.added())));diff.add("ADD_VALIDATOR: "+actionId+" required_fields "+change.added());}
            } else fail("VALIDATION_ERROR","Unknown validator template; arbitrary scripts and classes are not accepted.");
        }
    }
}
