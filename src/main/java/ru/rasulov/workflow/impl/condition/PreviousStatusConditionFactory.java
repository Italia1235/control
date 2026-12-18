package ru.rasulov.workflow.impl.condition;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.status.Status;
import com.atlassian.jira.plugin.workflow.AbstractWorkflowPluginFactory;
import com.atlassian.jira.plugin.workflow.WorkflowPluginConditionFactory;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.opensymphony.workflow.loader.AbstractDescriptor;
import com.opensymphony.workflow.loader.ConditionDescriptor;

import javax.inject.Inject;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shows the {@code previous_status} condition in the Jira workflow editor. The condition is added and removed by
 * {@code configure_workflow}; the editor only shows it (status, mode, inversion), so there is no input or edit form.
 */
public class PreviousStatusConditionFactory extends AbstractWorkflowPluginFactory implements WorkflowPluginConditionFactory {

    private final ConstantsManager constants;

    @Inject
    public PreviousStatusConditionFactory(@ComponentImport ConstantsManager constants) {
        this.constants = constants;
    }

    @Override
    protected void getVelocityParamsForInput(Map<String, Object> velocityParams) { }

    @Override
    protected void getVelocityParamsForEdit(Map<String, Object> velocityParams, AbstractDescriptor descriptor) { }

    @Override
    protected void getVelocityParamsForView(Map<String, Object> velocityParams, AbstractDescriptor descriptor) {
        Map<?, ?> args = descriptor instanceof ConditionDescriptor condition ? condition.getArgs() : Map.of();
        String statusId = text(args.get(PreviousStatusHistory.ARG_STATUS_ID));
        Status status = statusId == null ? null : constants.getStatus(statusId);
        velocityParams.put("statusId", statusId);
        velocityParams.put("statusName", status == null ? null : status.getName());
        velocityParams.put("mode", text(args.get(PreviousStatusHistory.ARG_MODE)));
        velocityParams.put("invert", "true".equals(args.get(PreviousStatusHistory.ARG_INVERT)));
    }

    @Override
    public Map<String, ?> getDescriptorParams(Map<String, Object> conditionParams) {
        Map<String, String> params = new LinkedHashMap<String, String>();
        for (String key : new String[] {PreviousStatusHistory.ARG_STATUS_ID, PreviousStatusHistory.ARG_MODE, PreviousStatusHistory.ARG_INVERT}) {
            params.put(key, extractSingleParam(conditionParams, key));
        }
        return params;
    }

    private static String text(Object value) {
        return value instanceof String string ? string : null;
    }
}
