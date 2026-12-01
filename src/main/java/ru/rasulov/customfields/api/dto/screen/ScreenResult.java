package ru.rasulov.customfields.api.dto.screen;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Outcome for one {@link ScreenTarget}. */
public final class ScreenResult {

    private final Long screenId;
    private final String name;
    private final ScreenStatus status;
    private final String tab;
    private final ScreenErrorCode errorCode;
    private final String message;
    private final FieldPosition from;
    private final FieldDestination to;

    private ScreenResult(Long screenId, String name, ScreenStatus status, String tab, ScreenErrorCode errorCode,
                         String message, FieldPosition from, FieldDestination to) {
        this.screenId = screenId;
        this.name = name;
        this.status = status;
        this.tab = tab;
        this.errorCode = errorCode;
        this.message = message;
        this.from = from;
        this.to = to;
    }

    private ScreenResult(Long screenId, String name, ScreenStatus status, String tab, ScreenErrorCode errorCode,
                         String message) {
        this(screenId, name, status, tab, errorCode, message, null, null);
    }

    public static ScreenResult added(long screenId, String name, String tab) {
        return new ScreenResult(screenId, name, ScreenStatus.ADDED, tab, null, null);
    }

    public static ScreenResult wouldAdd(long screenId, String name, String tab) {
        return new ScreenResult(screenId, name, ScreenStatus.WOULD_ADD, tab, null, null);
    }

    /** {@code ensurePlacement}: the field is absent and would be put at {@code to}. */
    public static ScreenResult wouldAdd(long screenId, String name, FieldDestination to) {
        return new ScreenResult(screenId, name, ScreenStatus.WOULD_ADD, to.getTabName(), null, null, null, to);
    }

    /** {@code ensurePlacement}: the field was absent and is now at {@code to}. */
    public static ScreenResult added(long screenId, String name, FieldDestination to) {
        return new ScreenResult(screenId, name, ScreenStatus.ADDED, to.getTabName(), null, null, null, to);
    }

    /** {@code ensurePlacement}: the field stands at {@code from} and would be moved to {@code to}. */
    public static ScreenResult wouldMove(long screenId, String name, FieldPosition from, FieldDestination to) {
        return new ScreenResult(screenId, name, ScreenStatus.WOULD_MOVE, to.getTabName(), null, null, from, to);
    }

    /** {@code ensurePlacement}: the field was moved from {@code from} to {@code to}; the layout was read back. */
    public static ScreenResult moved(long screenId, String name, FieldPosition from, FieldDestination to,
                                     String message) {
        return new ScreenResult(screenId, name, ScreenStatus.MOVED, to.getTabName(), null, message, from, to);
    }

    /** {@code ensurePlacement}: the field already stands at {@code from}, which is where the rule puts it. */
    public static ScreenResult alreadyOk(long screenId, String name, FieldPosition from) {
        return new ScreenResult(screenId, name, ScreenStatus.ALREADY_OK, null, null, null, from, null);
    }

    public static ScreenResult alreadyPresent(long screenId, String name) {
        return new ScreenResult(screenId, name, ScreenStatus.ALREADY_PRESENT, null, null, null);
    }

    public static ScreenResult failed(Long screenId, String name, ScreenErrorCode errorCode, String message) {
        return new ScreenResult(screenId, name, ScreenStatus.FAILED, null, errorCode, message);
    }

    /** A write was started and its outcome could not be confirmed: the screen may have been changed. */
    public static ScreenResult unknown(Long screenId, String name, String message) {
        return new ScreenResult(screenId, name, ScreenStatus.UNKNOWN, null, ScreenErrorCode.JIRA_ERROR, message);
    }

    /** Not started because an earlier screen of the same call stopped it. */
    public static ScreenResult notAttempted(Long screenId, String message) {
        return new ScreenResult(screenId, null, ScreenStatus.NOT_ATTEMPTED, null, null, message);
    }

    @JsonProperty("screenId")
    public Long getScreenId() {
        return screenId;
    }

    /** {@code null} when the screen does not exist. */
    @JsonProperty("name")
    public String getName() {
        return name;
    }

    @JsonProperty("status")
    public ScreenStatus getStatus() {
        return status;
    }

    /** Name of the tab the field was (or would be) added or moved to. */
    @JsonProperty("tab")
    public String getTab() {
        return tab;
    }

    /** Set only for {@code FAILED}. */
    @JsonProperty("errorCode")
    public ScreenErrorCode getErrorCode() {
        return errorCode;
    }

    /** Set for {@code FAILED}: what to fix; in {@code ensurePlacement} mode also for a {@code MOVED} that Jira reported as an error. */
    @JsonProperty("message")
    public String getMessage() {
        return message;
    }

    /** {@code ensurePlacement} only: where the field stood ({@code WOULD_MOVE}, {@code MOVED}, {@code ALREADY_OK}). */
    @JsonProperty("from")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public FieldPosition getFrom() {
        return from;
    }

    /** {@code ensurePlacement} only: where the field goes ({@code WOULD_ADD}, {@code WOULD_MOVE}, {@code ADDED}, {@code MOVED}). */
    @JsonProperty("to")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public FieldDestination getTo() {
        return to;
    }
}
