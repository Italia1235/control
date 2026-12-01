package ru.rasulov.customfields.api.dto.screen;

public enum ScreenStatus {
    /** The field was added to the screen. */
    ADDED,
    /** Dry run: the field would be added. */
    WOULD_ADD,
    /** The field is already on the screen; nothing was changed. */
    ALREADY_PRESENT,
    /** Nothing was changed; see {@link ScreenResult#getErrorCode()}. */
    FAILED,
    /** A write was started and its outcome was not confirmed; the screen may have been changed. Read the screen. */
    UNKNOWN,
    /** Not started: an earlier screen of this call ended with an unconfirmed or Jira failure, so the call stopped. */
    NOT_ATTEMPTED,
    /** {@code ensurePlacement} dry run: the field is on the screen but not where the rule puts it; it would be moved. */
    WOULD_MOVE,
    /** {@code ensurePlacement}: the field was moved to its place and the whole layout was read back. */
    MOVED,
    /** {@code ensurePlacement}: the field already stands where the rule puts it; nothing is written. */
    ALREADY_OK
}
