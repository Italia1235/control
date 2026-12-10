package ru.rasulov.workflow.impl.edit;

import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.workflow.api.WorkflowPostFunctionReader;
import ru.rasulov.workflow.api.dto.edit.WorkflowPostFunctionsView;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.List;

/** {@code get_workflow_postfunctions}: reads the post-functions of every transition of one version; never changes anything. */
@ExportAsService(WorkflowPostFunctionReader.class)
@Named
public class WorkflowPostFunctionReaderImpl implements WorkflowPostFunctionReader {

    private final AdministratorGuard guard;
    private final WorkflowInspector inspector;

    @Inject
    public WorkflowPostFunctionReaderImpl(AdministratorGuard guard, WorkflowInspector inspector) {
        this.guard = guard;
        this.inspector = inspector;
    }

    @Override
    public WorkflowPostFunctionsView read(String workflow, String version) {
        guard.requireAdministrator();
        String name = workflow == null ? "" : workflow.trim();
        if (name.isEmpty()) throw new InvalidRequestException("'workflow' is blank. Give the exact workflow name.");
        if (!"ACTIVE".equals(version) && !"DRAFT".equals(version)) {
            throw new InvalidRequestException("'version' must be ACTIVE or DRAFT.");
        }
        WorkflowInspector.Snapshot s = inspector.snapshot(name);
        if (s == null) {
            throw new InvalidRequestException("No workflow is named '" + name + "'. Names are exact; use "
                    + "get_project_workflows to find them.");
        }
        JiraWorkflow shown = "DRAFT".equals(version) ? s.draft() : s.main();
        if (shown == null) {
            throw new InvalidRequestException("The workflow '" + s.name() + "' has no draft"
                    + (s.active() ? "" : " (it is not active, so it has only its saved version)")
                    + ". Read version ACTIVE instead; no other version is returned in place of DRAFT.");
        }
        RuleDescriptorSupport.Budget budget = new RuleDescriptorSupport.Budget();
        List<WorkflowPostFunctionsView.TransitionPostFunctions> transitions =
                new ArrayList<WorkflowPostFunctionsView.TransitionPostFunctions>();
        for (DescriptorFacts.Located located : DescriptorFacts.locate(shown.getDescriptor()).values()) {
            boolean transitionSupported = PostFunctionDescriptors.boundary(located) == null;
            List<WorkflowPostFunctionsView.PostFunctionNode> functions = new ArrayList<WorkflowPostFunctionsView.PostFunctionNode>();
            for (PostFunctionDescriptors.Entry entry : PostFunctionDescriptors.read(located.action())) {
                String fingerprint = RuleDescriptorSupport.functionFingerprint(entry.function());
                String functionId = RuleDescriptorSupport.functionId(entry.function().getArgs());
                boolean removable = transitionSupported && entry.kind() != PostFunctionDescriptors.Kind.STANDARD
                        && !DescriptorFacts.writesResolution(entry.function());
                ru.rasulov.workflow.api.dto.edit.OtherRuleDetails details =
                        entry.kind() == PostFunctionDescriptors.Kind.OTHER
                                ? RuleDescriptorSupport.extractOtherDetails(entry.function().getArgs(), budget)
                                : null;
                functions.add(new WorkflowPostFunctionsView.PostFunctionNode(entry.position(), entry.kind().name(),
                        entry.className(), entry.cannedScript(), entry.fieldId(), entry.value(), fingerprint, removable,
                        functionId, details));
            }
            transitions.add(new WorkflowPostFunctionsView.TransitionPostFunctions(located.id(), located.action().getName(),
                    located.kind().name(), DescriptorFacts.hasConditionalResults(located.action()), functions));
        }
        return new WorkflowPostFunctionsView(s.name(), version, s.revision(), budget.truncated(), transitions);
    }
}
