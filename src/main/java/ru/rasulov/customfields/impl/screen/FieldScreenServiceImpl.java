package ru.rasulov.customfields.impl.screen;

import com.atlassian.jira.issue.CustomFieldManager;
import com.atlassian.jira.issue.fields.CustomField;
import com.atlassian.jira.issue.fields.FieldManager;
import com.atlassian.jira.issue.fields.OrderableField;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.api.CustomFieldCreationLimits;
import ru.rasulov.customfields.api.FieldScreenService;
import ru.rasulov.customfields.api.Limits;
import ru.rasulov.customfields.api.dto.screen.AddToScreensRequest;
import ru.rasulov.customfields.api.dto.screen.AddToScreensResponse;
import ru.rasulov.customfields.api.dto.screen.ScreenErrorCode;
import ru.rasulov.customfields.api.dto.screen.ScreenExclusion;
import ru.rasulov.customfields.api.dto.screen.ScreenPlan;
import ru.rasulov.customfields.api.dto.screen.PlacementFallback;
import ru.rasulov.customfields.api.dto.screen.ScreenPlanRequest;
import ru.rasulov.customfields.api.dto.screen.ScreenResult;
import ru.rasulov.customfields.api.dto.screen.ScreenTarget;
import ru.rasulov.customfields.api.dto.screen.FieldScreensResult;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.screen.ScreenFieldIds;
import ru.rasulov.common.impl.screen.ScreenLocks;
import ru.rasulov.customfields.impl.context.ContextSummarizer;

import ru.rasulov.common.api.dto.screen.FieldPlace;
import ru.rasulov.common.impl.undo.ChangeJournal;
import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Orchestration of the screen step: administrator check, find the field, then either read the plan or add the field
 * to the screens the caller chose, under a lock so that two calls cannot both find the field missing and both add it.
 */
@ExportAsService(FieldScreenService.class)
@Named
public class FieldScreenServiceImpl implements FieldScreenService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FieldScreenServiceImpl.class);

    private final CustomFieldManager customFieldManager;
    private final FieldManager fieldManager;
    private final AdministratorGuard administratorGuard;
    private final NamedLock namedLock;
    private final ScreenPlanner planner;
    private final ScreenWriter writer;
    private final ContextSummarizer contextSummarizer;
    private final PreviewPlanExecutor executor;
    private final ActionPlanCodec planCodec;
    private final ChangeJournal journal;

    @Inject
    public FieldScreenServiceImpl(@ComponentImport CustomFieldManager customFieldManager,
                                  @ComponentImport FieldManager fieldManager,
                                  AdministratorGuard administratorGuard, NamedLock namedLock, ScreenPlanner planner,
                                  ScreenWriter writer, ContextSummarizer contextSummarizer,
                                  PreviewPlanExecutor executor, ActionPlanCodec planCodec, ChangeJournal journal) {
        this.customFieldManager = customFieldManager;
        this.fieldManager = fieldManager;
        this.administratorGuard = administratorGuard;
        this.namedLock = namedLock;
        this.planner = planner;
        this.writer = writer;
        this.contextSummarizer = contextSummarizer;
        this.executor = executor;
        this.planCodec = planCodec;
        this.journal = journal;
    }

    @Override
    public ScreenPlan planScreens(String fieldId) {
        administratorGuard.requireAdministrator();
        CustomField field = fieldOf(fieldId);
        return planner.plan(field, contextSummarizer.summarize(field));
    }

    @Override
    public ScreenPlan planScreens(String fieldId, String cursor,
                                  ru.rasulov.customfields.api.dto.screen.Recommendation recommendation) {
        administratorGuard.requireAdministrator();
        CustomField field = fieldOf(fieldId);
        return planner.plan(field, contextSummarizer.summarize(field), cursor, recommendation);
    }

    @Override
    public ScreenPlan planScreens(String fieldId, ScreenPlanRequest request) {
        administratorGuard.requireAdministrator();
        CustomField field = fieldOf(fieldId);
        requireValidFilter(request);
        ScreenPlanRequest resolved = request.isAnchored()
                ? request.withAnchor(anchorOf(field, request.getAnchorFieldId())) : request;
        return planner.plan(field, contextSummarizer.summarize(field), resolved);
    }

    /**
     * The anchor as the normalized id of a field that can be placed on a screen, other than the planned field. A
     * guess is never made: an empty, unknown or non-placeable id refuses the call.
     */
    private String anchorOf(CustomField field, String given) {
        return orderableAnchorOf(given, "anchorFieldId", field.getId(), "the planned field");
    }

    /** The one reading of an anchor id: normalized, a field that can be on a screen, and not the field it is an anchor for. */
    private String orderableAnchorOf(String given, String parameter, String selfId, String selfName) {
        String id = ScreenFieldIds.normalize(given);
        if (id == null || id.isEmpty()) {
            throw new InvalidRequestException(
                    "'" + parameter + "' is empty; use a field id like customfield_10123 or a system field id like summary.");
        }
        if (orderableFieldOf(id) == null) {
            throw new InvalidRequestException("'" + parameter + "' '" + id + "' is not a field that can be placed on a screen. "
                    + "Use a custom field id like customfield_10123 or a system field id like summary.");
        }
        if (id.equals(selfId)) {
            throw new InvalidRequestException("'" + parameter + "' is " + selfName + " " + id
                    + " itself; name the field it must stand after.");
        }
        return id;
    }

    private static void requireValidFilter(ScreenPlanRequest request) {
        List<String> projects = request.getProjects();
        if (projects != null) {
            if (projects.isEmpty() || projects.size() > Limits.MAX_PLAN_PROJECTS) {
                throw new InvalidRequestException("'projects' must list 1 to " + Limits.MAX_PLAN_PROJECTS
                        + " exact project keys; it has " + projects.size() + ".");
            }
            Set<String> seen = new HashSet<String>();
            List<String> repeated = new ArrayList<String>();
            for (String key : projects) {
                if (key == null || key.trim().isEmpty()) {
                    throw new InvalidRequestException("'projects' has an empty element; each is an exact project key.");
                }
                if (!seen.add(key) && !repeated.contains("'" + key + "'")) repeated.add("'" + key + "'");
            }
            if (!repeated.isEmpty()) {
                throw new InvalidRequestException("'projects' lists " + String.join(", ", repeated)
                        + " more than once. Keep one of each.");
            }
        }
        List<ScreenExclusion> exclude = request.getExclude();
        if (exclude != null) {
            if (exclude.isEmpty() || exclude.size() > Limits.MAX_PLAN_EXCLUSIONS) {
                throw new InvalidRequestException("'exclude' must have 1 to " + Limits.MAX_PLAN_EXCLUSIONS
                        + " elements; it has " + exclude.size() + ".");
            }
            for (ScreenExclusion exclusion : exclude) {
                if (exclusion == null) {
                    throw new InvalidRequestException("'exclude' has an empty element; each is {project, issueTypes}.");
                }
                if (exclusion.getProject() == null || exclusion.getProject().trim().isEmpty()) {
                    throw new InvalidRequestException("Every 'exclude' element needs a 'project': an exact project key.");
                }
                List<String> types = exclusion.getIssueTypes();
                if (types == null || types.isEmpty() || types.size() > Limits.MAX_PLAN_EXCLUDED_TYPES) {
                    throw new InvalidRequestException("'exclude' of project " + exclusion.getProject()
                            + " needs 'issueTypes' with 1 to " + Limits.MAX_PLAN_EXCLUDED_TYPES
                            + " exact issue type names or ids.");
                }
                for (String type : types) {
                    if (type == null || type.trim().isEmpty()) {
                        throw new InvalidRequestException("'exclude' of project " + exclusion.getProject()
                                + " has an empty element in 'issueTypes'.");
                    }
                }
            }
        }
    }

    @Override
    public AddToScreensResponse addToScreens(AddToScreensRequest request) {
        ApplicationUser user = administratorGuard.requireAdministrator();
        requireMode(request);
        if (request.isDryRun()) {
            requirePlacementShape(request);
            checkSize(request);
            List<OrderableField> fields = fieldsOf(request.getFieldIds());
            if (request.placementMode()) {
                orderableAnchorOf(request.getPlacement().getAnchor(), "placement.anchor", fields.get(0).getId(),
                        "the field being placed");
            }
            AddToScreensResponse response = addAll(fields, request);
            if (!hasWrites(response)) return response;
            return executor.issue("add_field_to_screens", user.getKey(), request, fingerprint(request, response),
                    response::withPlan);
        }
        return journal.execute("add_field_to_screens", user.getKey(),
                () -> namedLock.run(ScreenLocks.EDIT_SCREENS, "screens", () -> apply(request.getPlanId(), user)));
    }

    private AddToScreensResponse apply(String planId, ApplicationUser user) {
        return executor.apply("add_field_to_screens", user.getKey(), planId, AddToScreensRequest.class,
                AddToScreensResponse::stale,
                preview -> new Preview(preview, addAll(fieldsOf(preview.getFieldIds()), preview)),
                current -> true, current -> fingerprint(current.request, current.response),
                current -> {
                    AddToScreensRequest write = new AddToScreensRequest(current.request.getFieldIds(), Boolean.FALSE,
                            current.request.getScreens(), null, current.request.getEnsurePlacement(),
                            current.request.getPlacement());
                    return addAll(fieldsOf(write.getFieldIds()), write);
                });
    }

    private record Preview(AddToScreensRequest request, AddToScreensResponse response) { }

    private static void requireMode(AddToScreensRequest request) {
        if (request == null || request.isDryRun() == null) {
            throw new InvalidRequestException("'dryRun' must be explicitly true or false.");
        }
        if (request.isDryRun() && request.getPlanId() != null) {
            throw new InvalidRequestException("Preview takes fieldIds and screens, not planId.");
        }
        if (!request.isDryRun() && (!request.getFieldIds().isEmpty() || !request.getScreens().isEmpty()
                || request.getEnsurePlacement() != null || request.getPlacement() != null
                || request.getPlanId() == null || request.getPlanId().trim().isEmpty())) {
            throw new InvalidRequestException("Apply takes dryRun=false and planId only.");
        }
    }

    /**
     * The shape of a preview with or without {@code ensurePlacement}: the mode needs {@code placement}, one field and
     * screens that are only a {@code screenId} (the server computes tab and place), each screen once; {@code placement}
     * without the mode is an error. Plain calls pass untouched.
     */
    private static void requirePlacementShape(AddToScreensRequest request) {
        if (!request.placementMode()) {
            if (request.getPlacement() != null) {
                throw new InvalidRequestException("'placement' is used only with 'ensurePlacement': true. "
                        + "Set 'ensurePlacement' to true, or leave 'placement' out.");
            }
            return;
        }
        if (request.getPlacement() == null) {
            throw new InvalidRequestException("'ensurePlacement' needs 'placement': {anchor, fallback}.");
        }
        if (request.getFieldIds().size() != 1) {
            throw new InvalidRequestException("'ensurePlacement' takes exactly one field in 'fieldIds'; it has "
                    + request.getFieldIds().size() + ".");
        }
        fallbackOf(request.getPlacement().getFallback());
        Set<Long> seen = new HashSet<Long>();
        for (ScreenTarget target : request.getScreens()) {
            if (target == null) {
                throw new InvalidRequestException("'screens' has an empty element; each is {screenId}.");
            }
            if (target.getTab() != null || target.getPlace() != null || target.getAnchor() != null) {
                throw new InvalidRequestException("With 'ensurePlacement' each element of 'screens' is only {screenId}: "
                        + "the server works out the tab and the place. Remove 'tab', 'place' and 'anchor'"
                        + (target.getScreenId() == null ? "." : " of screen " + target.getScreenId() + "."));
            }
            if (target.getScreenId() != null && !seen.add(target.getScreenId())) {
                throw new InvalidRequestException("'screens' lists screen " + target.getScreenId()
                        + " more than once. Keep one of each.");
            }
        }
    }

    private static PlacementFallback fallbackOf(String text) {
        if ("FIRST".equals(text)) return PlacementFallback.FIRST;
        if ("LAST".equals(text)) return PlacementFallback.LAST;
        throw new InvalidRequestException("'placement.fallback' must be FIRST or LAST; it is "
                + (text == null ? "missing" : "'" + text + "'") + ".");
    }

    private static boolean hasWrites(AddToScreensResponse response) {
        for (FieldScreensResult field : response.getFields()) {
            for (ScreenResult result : field.getResults()) {
                ru.rasulov.customfields.api.dto.screen.ScreenStatus status = result.getStatus();
                if (status == ru.rasulov.customfields.api.dto.screen.ScreenStatus.WOULD_ADD
                        || status == ru.rasulov.customfields.api.dto.screen.ScreenStatus.WOULD_MOVE) return true;
            }
        }
        return false;
    }

    private String fingerprint(AddToScreensRequest request, AddToScreensResponse response) {
        boolean positioned = request.placementMode() || request.getScreens().stream().anyMatch(target -> target != null
                && (target.getPlace() != null || target.getAnchor() != null));
        if (!positioned) return planCodec.fingerprint(response);
        List<Long> screenIds = new ArrayList<Long>(request.getScreens().size());
        for (ScreenTarget target : request.getScreens()) screenIds.add(target == null ? null : target.getScreenId());
        List<String> layouts = writer.fingerprints(screenIds);
        return planCodec.fingerprint(Arrays.asList(response, layouts));
    }

    private AddToScreensResponse addAll(List<OrderableField> fields, AddToScreensRequest request) {
        List<FieldScreensResult> byField = new ArrayList<FieldScreensResult>(fields.size());
        Map<Long, String> insertionCursors = null;
        // Set once a write ended without confirmation (or the journal stopped the call): every later pair is reported as
        // not attempted and nothing more is written, while the results already obtained are kept.
        String stopped = null;
        // Whether any write of this call may have reached Jira. Until then a journal stop (cancellation) still cancels the
        // operation; afterwards the finished results are kept and the rest is reported as not attempted.
        boolean mayHaveWritten = false;
        boolean placementMode = request.placementMode();
        String anchorId = placementMode ? ScreenFieldIds.normalize(request.getPlacement().getAnchor()) : null;
        PlacementFallback fallback = placementMode ? fallbackOf(request.getPlacement().getFallback()) : null;
        for (OrderableField field : fields) {
            Set<Long> seen = new HashSet<Long>();
            List<ScreenResult> results = new ArrayList<ScreenResult>(request.getScreens().size());
            for (ScreenTarget target : request.getScreens()) {
                if (stopped == null && !request.isDryRun()) {
                    try {
                        journal.checkpoint();
                    } catch (RuntimeException failure) {
                        if (!mayHaveWritten) throw failure;
                        LOG.warn("add_field_to_screens stopped by the journal after earlier writes", failure);
                        stopped = stopReason(failure);
                    }
                }
                if (stopped != null) {
                    results.add(ScreenResult.notAttempted(target == null ? null : target.getScreenId(), stopped));
                    continue;
                }
                if (target != null && target.getScreenId() != null && !seen.add(target.getScreenId())) {
                    results.add(ScreenResult.failed(target.getScreenId(), null, ScreenErrorCode.VALIDATION_ERROR,
                            "Screen " + target.getScreenId() + " is listed more than once. Keep one."));
                    continue;
                }
                boolean orderedInsertion = target != null
                        && (target.getPlace() == FieldPlace.AFTER || target.getPlace() == FieldPlace.FIRST);
                ScreenTarget writeTarget = target;
                if (!request.isDryRun() && orderedInsertion) {
                    String cursor = insertionCursors == null ? null : insertionCursors.get(target.getScreenId());
                    if (cursor != null) {
                        writeTarget = new ScreenTarget(target.getScreenId(), target.getTab(), FieldPlace.AFTER, cursor);
                    }
                }
                boolean jiraFailed = false;
                ScreenResult result;
                if (placementMode) {
                    ScreenWriter.Placement placed = writer.ensure(field.getId(),
                            target == null ? null : target.getScreenId(), anchorId, fallback, request.isDryRun());
                    result = placed.result();
                    jiraFailed = placed.stop();
                } else {
                    result = writer.add(field.getId(), writeTarget, request.isDryRun());
                }
                results.add(result);
                if (!request.isDryRun() && orderedInsertion
                        && result.getStatus() == ru.rasulov.customfields.api.dto.screen.ScreenStatus.ADDED) {
                    if (insertionCursors == null) insertionCursors = new HashMap<Long, String>();
                    insertionCursors.put(target.getScreenId(), field.getId());
                }
                if (!request.isDryRun()) {
                    ru.rasulov.customfields.api.dto.screen.ScreenStatus state = result.getStatus();
                    if (state == ru.rasulov.customfields.api.dto.screen.ScreenStatus.ADDED
                            || state == ru.rasulov.customfields.api.dto.screen.ScreenStatus.MOVED
                            || state == ru.rasulov.customfields.api.dto.screen.ScreenStatus.UNKNOWN) mayHaveWritten = true;
                    if (jiraFailed || state == ru.rasulov.customfields.api.dto.screen.ScreenStatus.UNKNOWN
                            || (state == ru.rasulov.customfields.api.dto.screen.ScreenStatus.FAILED
                            && result.getErrorCode() == ScreenErrorCode.JIRA_ERROR)) {
                        stopped = "Not started: an earlier screen of this call failed in Jira, so no further writes were made. "
                                + "Read the screens, then ask for a new preview.";
                    } else {
                        try {
                            journal.checkpoint();
                        } catch (RuntimeException failure) {
                            if (!mayHaveWritten) throw failure;
                            LOG.warn("add_field_to_screens stopped by the journal after earlier writes", failure);
                            stopped = stopReason(failure);
                        }
                    }
                }
            }
            byField.add(new FieldScreensResult(field.getId(), field.getName(), results));
        }
        return new AddToScreensResponse(request.isDryRun(), byField);
    }

    private static String stopReason(RuntimeException failure) {
        return "Not started: the operation was stopped before this screen ("
                + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                + "). Writes already made are listed in the other results.";
    }

    private static void checkSize(AddToScreensRequest request) {
        int fields = request.getFieldIds().size();
        int screens = request.getScreens().size();
        if (fields == 0) {
            throw new InvalidRequestException("'fieldIds' must name at least one field, e.g. customfield_10123 or assignee.");
        }
        if (fields > CustomFieldCreationLimits.MAX_FIELDS_PER_CALL) {
            throw new InvalidRequestException("'fieldIds' has " + fields + " elements; the maximum is "
                    + CustomFieldCreationLimits.MAX_FIELDS_PER_CALL + " per call. Split the request.");
        }
        if (screens == 0) {
            throw new InvalidRequestException("'screens' must name at least one screen; take the ids from the plan.");
        }
        int screenLimit = request.placementMode() ? Limits.MAX_PLACEMENT_SCREENS_PER_CALL : Limits.MAX_SCREENS_PER_CALL;
        if (screens > screenLimit) {
            throw new InvalidRequestException("'screens' has " + screens + " elements; the maximum is "
                    + screenLimit + " per call. Split the request.");
        }
        if (fields * screens > Limits.MAX_SCREEN_ADDITIONS_PER_CALL) {
            throw new InvalidRequestException(fields + " fields on " + screens + " screens are " + fields * screens
                    + " additions; the maximum is " + Limits.MAX_SCREEN_ADDITIONS_PER_CALL
                    + " per call. Split the request.");
        }
    }

    /**
     * All fields of the request, in its order: custom fields and system fields that can be placed on a screen. A field
     * that does not exist or is listed twice refuses the whole call, before anything is written: a typo in one id must
     * not leave the other fields half done.
     */
    private List<OrderableField> fieldsOf(List<String> fieldIds) {
        List<OrderableField> fields = new ArrayList<OrderableField>(fieldIds.size());
        Set<String> found = new HashSet<String>();
        List<String> unknown = new ArrayList<String>();
        List<String> repeated = new ArrayList<String>();
        for (String fieldId : fieldIds) {
            String text = fieldId == null ? "" : fieldId.trim();
            if (text.isEmpty()) {
                throw new InvalidRequestException(
                        "'fieldIds' has an empty element; each is like customfield_10123 or assignee.");
            }
            OrderableField field = orderableFieldOf(idOf(text));
            if (field == null) {
                unknown.add("'" + text + "'");
            } else if (!found.add(field.getId())) {
                repeated.add("'" + text + "'");
            } else {
                fields.add(field);
            }
        }
        if (!unknown.isEmpty()) {
            throw new InvalidRequestException("No field that can be placed on a screen has the id "
                    + String.join(", ", unknown) + ". Use a custom field id like customfield_10123 or a system field id "
                    + "like assignee. Nothing was changed.");
        }
        if (!repeated.isEmpty()) {
            throw new InvalidRequestException("'fieldIds' lists " + String.join(", ", repeated)
                    + " more than once. Keep one of each. Nothing was changed.");
        }
        return fields;
    }

    /** A custom field by its id, otherwise a system field Jira can put on a screen; {@code null} if neither. */
    private OrderableField orderableFieldOf(String id) {
        if (id.startsWith("customfield_")) return customFieldManager.getCustomFieldObject(id);
        return fieldManager.isOrderableField(id) ? fieldManager.getOrderableField(id) : null;
    }

    private CustomField fieldOf(String fieldId) {
        String text = fieldId == null ? "" : fieldId.trim();
        if (text.isEmpty()) {
            throw new InvalidRequestException("'fieldId' is required, e.g. customfield_10123.");
        }
        CustomField field = customFieldManager.getCustomFieldObject(idOf(text));
        if (field == null) {
            throw new InvalidRequestException("No custom field has the id '" + text + "'.");
        }
        return field;
    }

    /** Accepts {@code customfield_10123} and the bare number {@code 10123}. */
    private static String idOf(String text) {
        return text.chars().allMatch(Character::isDigit) ? "customfield_" + text : text;
    }
}
