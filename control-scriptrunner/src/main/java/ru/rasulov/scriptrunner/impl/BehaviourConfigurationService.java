package ru.rasulov.scriptrunner.impl;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.customfields.manager.OptionsManager;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.config.manager.IssueTypeSchemeManager;
import com.atlassian.jira.issue.fields.layout.field.FieldLayoutManager;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.PluginAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.undo.ChangeJournal;
import ru.rasulov.common.impl.undo.UndoStep;
import ru.rasulov.scriptrunner.impl.BehaviourConfigurationPlanner.ParsedRequest;
import ru.rasulov.scriptrunner.impl.BehaviourConfigurationPlanner.Plan;
import ru.rasulov.scriptrunner.impl.BehaviourConfigurationPlanner.PlanStatus;
import ru.rasulov.scriptrunner.impl.BehaviourSource.Inventory;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteOutcome;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteRequest;
import ru.rasulov.scriptrunner.impl.BehaviourSource.WriteSession;
import ru.rasulov.scriptrunner.impl.BehaviourTemplateCodec.DecodeResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Preview and confirmed apply orchestration for configure_behaviour using PreviewPlanExecutor,
 * NamedLock, ChangeJournal, and BehaviourSource WriteSession.
 */
final class BehaviourConfigurationService {
    static final String OPERATION = "configure_behaviour";
    static final String LOCK_NAME = BehaviourConfigurationTools.LOCK_NAME;

    private static final String STALE_MESSAGE =
            "Preview is missing, expired, consumed, belongs to another administrator, or the target/dependencies changed. "
                    + "Build a fresh preview and obtain new confirmation before applying.";

    private final AdministratorGuard guard;
    private final BehaviourSource source;
    private final BehaviourConfigurationPlanner planner;
    private final NamedLock locks;
    private final PreviewPlanExecutor executor;
    private final ChangeJournal journal;

    BehaviourConfigurationService(
            AdministratorGuard guard,
            PluginAccessor plugins,
            ProjectManager projects,
            ConstantsManager constants,
            IssueTypeSchemeManager issueTypeSchemes,
            FieldManager fields,
            CustomFieldManager customFields,
            FieldLayoutManager fieldLayouts,
            OptionsManager options,
            ProjectRoleManager roles,
            NamedLock locks,
            PreviewPlanExecutor executor,
            ActionPlanCodec codec,
            ChangeJournal journal) {
        this(
                guard,
                new BehaviourSource(plugins),
                new BehaviourConfigurationPlanner(
                        projects, constants, issueTypeSchemes, fields, customFields,
                        fieldLayouts, options, roles, codec),
                locks,
                executor,
                journal);
    }

    BehaviourConfigurationService(
            AdministratorGuard guard,
            BehaviourSource source,
            BehaviourConfigurationPlanner planner,
            NamedLock locks,
            PreviewPlanExecutor executor,
            ChangeJournal journal) {
        this.guard = Objects.requireNonNull(guard, "guard");
        this.source = Objects.requireNonNull(source, "source");
        this.planner = Objects.requireNonNull(planner, "planner");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    Map<String, Object> configure(JsonNode arguments) {
        ApplicationUser actor = guard.requireAdministrator();
        ParsedRequest parsed = planner.parseRequest(arguments);
        if (parsed.dryRun()) {
            return preview(actor, arguments, parsed);
        }
        return apply(actor, parsed.planId());
    }

    private Map<String, Object> preview(ApplicationUser actor, JsonNode rawArguments, ParsedRequest parsed) {
        Inventory inventory = source.readForWrite();
        Plan plan = planner.plan(parsed, inventory);
        if (plan.status() == PlanStatus.NOT_FOUND) {
            throw new InvalidRequestException("Behaviour '" + parsed.existingId() + "' was not found.");
        }
        if (!plan.isWritable()) {
            return previewResponse(plan, null, null);
        }
        return executor.issue(
                OPERATION,
                actor.getKey(),
                rawArguments,
                plan.fingerprint(),
                (planId, expiresAt) -> previewResponse(plan, planId, expiresAt));
    }

    private Map<String, Object> apply(ApplicationUser actor, String planId) {
        return journal.execute(OPERATION, actor.getKey(), () ->
                locks.run(LOCK_NAME, "ScriptRunner Behaviours", () ->
                        executor.apply(
                                OPERATION,
                                actor.getKey(),
                                planId,
                                ObjectNode.class,
                                BehaviourConfigurationService::staleResponse,
                                this::reprepareForApply,
                                PreparedApply::writable,
                                PreparedApply::fingerprint,
                                this::executeWrite)));
    }

    private PreparedApply reprepareForApply(ObjectNode savedRequest) {
        try {
            ParsedRequest parsed = planner.parsePreview(savedRequest);
            WriteSession session = source.openWrite();
            Inventory inventory = session.read();
            Plan plan = planner.plan(parsed, inventory);
            return new PreparedApply(plan, session);
        } catch (ServiceException | IllegalArgumentException e) {
            // SR became unavailable/disabled/incompatible or referenced Jira data disappeared after preview.
            return PreparedApply.unconfirmable();
        }
    }

    private Map<String, Object> executeWrite(PreparedApply prepared) {
        Plan plan = prepared.plan();
        WriteSession session = prepared.session();
        WriteRequest writeRequest = BehaviourTemplateCodec.render(plan.targetName(), plan.targetSpec());

        String beforeJson = plan.create()
                ? BehaviourUndoHandler.absentJson()
                : BehaviourUndoHandler.stateJson(plan.existingId(), plan.beforeName(), plan.beforeSpec());
        String expectedAfterJson = BehaviourUndoHandler.stateJson(
                plan.create() ? "__pending__" : plan.existingId(),
                plan.targetName(),
                plan.targetSpec());
        String resource = plan.create()
                ? "behaviour-name:" + plan.targetName()
                : "behaviour:" + plan.existingId();

        UndoStep step = journal.prepare(BehaviourUndoHandler.KIND, resource, beforeJson, expectedAfterJson);

        WriteOutcome outcome;
        try {
            outcome = plan.create()
                    ? session.create(writeRequest)
                    : session.update(plan.existingId(), writeRequest);
        } catch (ServiceException e) {
            journal.discard(step);
            return failedWriteResponse("FAILED", "SCRIPTRUNNER_UNAVAILABLE", null,
                    safeMessage(e.getMessage(), "ScriptRunner is unavailable; nothing was written."), plan);
        }

        return switch (outcome.status()) {
            case CONFIRMED -> handleConfirmed(step, plan, outcome);
            case ROLLED_BACK -> {
                journal.discard(step);
                yield failedWriteResponse("FAILED", "WRITE_ROLLED_BACK", null,
                        safeMessage(outcome.message(),
                                "ScriptRunner Behaviour write failed and was cleanly rolled back."),
                        plan);
            }
            case PARTIAL -> failedWriteResponse("PARTIAL", "WRITE_PARTIAL", outcome.behaviourId(),
                    safeMessage(outcome.message(),
                            "ScriptRunner Behaviour write failed and recovery was incomplete; inspect SR state."),
                    plan);
            case UNKNOWN -> failedWriteResponse("UNKNOWN", "WRITE_UNKNOWN", outcome.behaviourId(),
                    safeMessage(outcome.message(),
                            "ScriptRunner Behaviour write outcome could not be verified; inspect SR state."),
                    plan);
        };
    }

    private Map<String, Object> handleConfirmed(UndoStep step, Plan plan, WriteOutcome outcome) {
        String id = outcome.behaviourId();
        if (id == null || id.isBlank() || outcome.persisted() == null) {
            return failedWriteResponse("UNKNOWN", "WRITE_UNKNOWN", id,
                    "ScriptRunner did not confirm the persisted Behaviour ID and state.", plan);
        }
        DecodeResult verified = BehaviourTemplateCodec.verifyAndDecode(outcome.persisted());
        if (!(verified instanceof DecodeResult.Managed managed) || !managed.spec().equals(plan.targetSpec())) {
            return failedWriteResponse("UNKNOWN", "WRITE_UNKNOWN", id,
                    "Persisted Behaviour could not be verified against the planned Control specification.", plan);
        }
        String actualAfterJson = BehaviourUndoHandler.stateJson(id, plan.targetName(), plan.targetSpec());
        journal.applied(step, actualAfterJson);
        journal.checkpoint();
        return appliedResponse(plan, id);
    }

    private static Map<String, Object> previewResponse(Plan plan, String planId, Long planExpiresAt) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", plan.status().name());
        response.put("dryRun", true);
        if (plan.existingId() != null) response.put("id", plan.existingId());
        if (planId != null) response.put("planId", planId);
        if (planExpiresAt != null) response.put("planExpiresAt", planExpiresAt);
        response.put("scriptRunnerVersion", plan.scriptRunnerVersion());
        response.put("verifiedFormat", plan.verifiedFormat());
        if (plan.beforeView() != null) response.put("before", plan.beforeView());
        response.put("after", plan.afterView());
        response.put("diff", plan.diffView());
        response.put("scope", plan.scopeView());
        response.put("conflicts", plan.conflicts());
        response.put("warnings", plan.warnings());
        return response;
    }

    private static Map<String, Object> appliedResponse(Plan plan, String confirmedId) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", plan.create() ? "CREATED" : "UPDATED");
        response.put("dryRun", false);
        response.put("id", confirmedId);
        response.put("name", plan.targetName());
        response.put("scriptRunnerVersion", plan.scriptRunnerVersion());
        response.put("verifiedFormat", plan.verifiedFormat());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("id", confirmedId);
        after.putAll(plan.afterView());
        response.put("after", after);
        response.put("diff", plan.diffView());
        response.put("scope", plan.scopeView());
        response.put("warnings", plan.warnings());
        return response;
    }

    private static Map<String, Object> failedWriteResponse(
            String status, String errorCode, String behaviourId, String message, Plan plan) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("dryRun", false);
        response.put("errorCode", errorCode);
        if (behaviourId != null && !behaviourId.isBlank()) response.put("id", behaviourId);
        response.put("message", message);
        response.put("scriptRunnerVersion", plan.scriptRunnerVersion());
        response.put("verifiedFormat", plan.verifiedFormat());
        return response;
    }

    private static Map<String, Object> staleResponse() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "FAILED");
        response.put("dryRun", false);
        response.put("errorCode", "PREVIEW_STALE");
        response.put("message", STALE_MESSAGE);
        return response;
    }

    private static String safeMessage(String candidate, String fallback) {
        return (candidate == null || candidate.isBlank()) ? fallback : candidate;
    }

    private record PreparedApply(Plan plan, WriteSession session) {
        static PreparedApply unconfirmable() {
            return new PreparedApply(null, null);
        }

        boolean writable() {
            return plan != null && session != null && plan.isWritable();
        }

        String fingerprint() {
            return plan == null ? null : plan.fingerprint();
        }
    }
}
