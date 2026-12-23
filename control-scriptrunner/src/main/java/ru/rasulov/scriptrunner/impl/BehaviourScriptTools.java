package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.config.manager.IssueTypeSchemeManager;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.plugin.PluginAccessor;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.tools.ToolCall;
import ru.rasulov.common.impl.tools.ToolProvider;
import ru.rasulov.common.impl.undo.ChangeJournal;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.Map;

/** Administrator-only MCP tool provider for installing and editing inline Groovy in ScriptRunner Behaviours. */
@Named
public final class BehaviourScriptTools implements ToolProvider {
    private final BehaviourScriptConfigurer configurer;

    @Inject
    public BehaviourScriptTools(
            AdministratorGuard guard,
            @ComponentImport PluginAccessor plugins,
            @ComponentImport ProjectManager projects,
            @ComponentImport ConstantsManager constants,
            @ComponentImport IssueTypeSchemeManager issueTypeSchemes,
            @ComponentImport FieldManager fields,
            @ComponentImport CustomFieldManager customFields,
            NamedLock locks,
            PreviewPlanExecutor executor,
            ActionPlanCodec codec,
            ChangeJournal journal) {
        this.configurer = new BehaviourScriptConfigurer(
                guard, new BehaviourSource(plugins), projects, constants, issueTypeSchemes,
                fields, customFields, locks, executor, codec, journal);
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of(BehaviourScriptConfigurer.OPERATION, configurer::configure);
    }
}
