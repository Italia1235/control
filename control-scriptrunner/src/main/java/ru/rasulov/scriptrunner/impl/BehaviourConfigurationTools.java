package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.customfields.manager.OptionsManager;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.config.manager.IssueTypeSchemeManager;
import com.atlassian.jira.issue.fields.layout.field.FieldLayoutManager;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.roles.ProjectRoleManager;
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

/** Administrator-only MCP tool provider for previewing and applying Control-managed ScriptRunner Behaviours. */
@Named
public final class BehaviourConfigurationTools implements ToolProvider {
    static final String LOCK_NAME = "ru.rasulov.control.configure-behaviour";

    private final BehaviourConfigurationService service;

    @Inject
    public BehaviourConfigurationTools(
            AdministratorGuard guard,
            @ComponentImport PluginAccessor plugins,
            @ComponentImport ProjectManager projects,
            @ComponentImport ConstantsManager constants,
            @ComponentImport IssueTypeSchemeManager issueTypeSchemes,
            @ComponentImport FieldManager fields,
            @ComponentImport CustomFieldManager customFields,
            @ComponentImport FieldLayoutManager fieldLayouts,
            @ComponentImport OptionsManager options,
            @ComponentImport ProjectRoleManager roles,
            NamedLock locks,
            PreviewPlanExecutor executor,
            ActionPlanCodec codec,
            ChangeJournal journal) {
        this.service = new BehaviourConfigurationService(
                guard, plugins, projects, constants, issueTypeSchemes,
                fields, customFields, fieldLayouts, options, roles,
                locks, executor, codec, journal);
    }

    @Override
    public Map<String, ToolCall> tools() {
        return Map.of(BehaviourConfigurationService.OPERATION, service::configure);
    }
}
