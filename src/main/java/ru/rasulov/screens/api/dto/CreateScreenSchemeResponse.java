package ru.rasulov.screens.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.rasulov.common.api.dto.Immutables;

import java.util.List;

/**
 * Preview or outcome of the creation of a Screen Scheme. Preview: {@code WOULD_CREATE} (with {@code planId}). Apply:
 * {@code CREATED} only when the scheme read back from Jira equals the preview and belongs to no Issue Type Screen Scheme;
 * {@code FAILED} when nothing is left in Jira; {@code UNKNOWN} when the state cannot be established or the scheme is left
 * in Jira.
 */
public final class CreateScreenSchemeResponse {
    public enum Status { WOULD_CREATE, CREATED, FAILED, UNKNOWN }
    public enum ErrorCode {
        VALIDATION_ERROR, NAME_TAKEN, DEFAULT_ROW_REQUIRED, SCREEN_NOT_FOUND, SCREEN_AMBIGUOUS, PREVIEW_STALE, JIRA_ERROR
    }
    /** EXPLICIT: the row is stored; VIA_DEFAULT: no row, Jira takes the DEFAULT screen. */
    public enum Source { EXPLICIT, VIA_DEFAULT }
    /** How the screen of an explicit row was found: as an id, or as a name. */
    public enum Resolution { BY_ID, BY_NAME }

    private final Status status;
    private final boolean dryRun;
    private final Long screenSchemeId;
    private final String name;
    private final String description;
    private final List<Row> rows;
    private final List<Warning> warnings;
    private final Boolean readBack;
    private final List<Long> issueTypeScreenSchemeIds;
    private final Long existingScreenSchemeId;
    private final String message;
    private final ErrorCode errorCode;
    private final String planId;
    private final Long expiresAt;

    public CreateScreenSchemeResponse(Status status, boolean dryRun, Long screenSchemeId, String name, String description,
            List<Row> rows, List<Warning> warnings, Boolean readBack, List<Long> issueTypeScreenSchemeIds,
            Long existingScreenSchemeId, String message, ErrorCode errorCode, String planId, Long expiresAt) {
        this.status = status; this.dryRun = dryRun; this.screenSchemeId = screenSchemeId; this.name = name;
        this.description = description; this.rows = Immutables.listOf(rows); this.warnings = Immutables.listOf(warnings);
        this.readBack = readBack; this.issueTypeScreenSchemeIds = Immutables.listOf(issueTypeScreenSchemeIds);
        this.existingScreenSchemeId = existingScreenSchemeId; this.message = message; this.errorCode = errorCode;
        this.planId = planId; this.expiresAt = expiresAt;
    }

    public CreateScreenSchemeResponse withPlan(String id, long expiresAt) {
        return new CreateScreenSchemeResponse(status, dryRun, screenSchemeId, name, description, rows, warnings, readBack,
                issueTypeScreenSchemeIds, existingScreenSchemeId, message, errorCode, id, expiresAt);
    }

    /**
     * The terminal result of an apply. {@code warnings} are those of the preview and are kept only for {@code CREATED}:
     * the "not assigned" warning would be false for a scheme found connected to an Issue Type Screen Scheme.
     */
    public CreateScreenSchemeResponse outcome(Status outcome, Long id, Boolean wasReadBack, List<Long> itssIds, String text) {
        return new CreateScreenSchemeResponse(outcome, false, id, name, description, rows,
                outcome == Status.CREATED ? warnings : null, wasReadBack, itssIds, null, text,
                outcome == Status.CREATED ? null : ErrorCode.JIRA_ERROR, null, null);
    }

    public static CreateScreenSchemeResponse failed(boolean dryRun, ErrorCode code, Long existingScreenSchemeId, String message) {
        return new CreateScreenSchemeResponse(Status.FAILED, dryRun, null, null, null, null, null, null, null,
                existingScreenSchemeId, message, code, null, null);
    }

    @JsonProperty("status") public Status getStatus() { return status; }
    @JsonProperty("dryRun") public boolean isDryRun() { return dryRun; }
    /** Apply only: the id of the scheme Jira holds (when known). */
    @JsonProperty("screenSchemeId") public Long getScreenSchemeId() { return screenSchemeId; }
    @JsonProperty("name") public String getName() { return name; }
    @JsonProperty("description") public String getDescription() { return description; }
    /** One row per operation DEFAULT, CREATE, EDIT, VIEW, in this order. */
    @JsonProperty("rows") public List<Row> getRows() { return rows; }
    @JsonProperty("warnings") public List<Warning> getWarnings() { return warnings; }
    /** Apply only: true when the scheme was re-read from Jira after the writes. */
    @JsonProperty("readBack") public Boolean getReadBack() { return readBack; }
    /** Apply, UNKNOWN: the Issue Type Screen Schemes the scheme was found in. */
    @JsonProperty("issueTypeScreenSchemeIds") public List<Long> getIssueTypeScreenSchemeIds() { return issueTypeScreenSchemeIds; }
    /** NAME_TAKEN: the id of the Screen Scheme that already has the name. */
    @JsonProperty("existingScreenSchemeId") public Long getExistingScreenSchemeId() { return existingScreenSchemeId; }
    @JsonProperty("message") public String getMessage() { return message; }
    @JsonProperty("errorCode") public ErrorCode getErrorCode() { return errorCode; }
    @JsonProperty("planId") public String getPlanId() { return planId; }
    @JsonProperty("expiresAt") public Long getExpiresAt() { return expiresAt; }

    /** An existing screen. */
    public static final class ScreenRef {
        private final Long id;
        private final String name;
        public ScreenRef(Long id, String name) { this.id = id; this.name = name; }
        @JsonProperty("id") public Long getId() { return id; }
        @JsonProperty("name") public String getName() { return name; }
    }

    /** The screen an operation gets, and whether that is an own row ({@code resolvedBy} is null for VIA_DEFAULT). */
    public static final class Row {
        private final String operation;
        private final ScreenRef screen;
        private final Source source;
        private final Resolution resolvedBy;
        public Row(String operation, ScreenRef screen, Source source, Resolution resolvedBy) {
            this.operation = operation; this.screen = screen; this.source = source; this.resolvedBy = resolvedBy;
        }
        @JsonProperty("operation") public String getOperation() { return operation; }
        @JsonProperty("screen") public ScreenRef getScreen() { return screen; }
        @JsonProperty("source") public Source getSource() { return source; }
        @JsonProperty("resolvedBy") public Resolution getResolvedBy() { return resolvedBy; }
    }

    public static final class Warning {
        private final String code;
        private final String message;
        public Warning(String code, String message) { this.code = code; this.message = message; }
        @JsonProperty("code") public String getCode() { return code; }
        @JsonProperty("message") public String getMessage() { return message; }
    }
}
