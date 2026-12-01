package ru.rasulov.customfields.api.dto.screen;

/** Where the field stands on a screen compared with the rule "right after the anchor, else first on the first tab". */
public enum PlacementStatus {
    /** The field is not on the screen. */
    MISSING,
    /** The anchor is on the screen and the field is the next one after it on the same tab. */
    OK_AFTER_ANCHOR,
    /** The anchor is not on the screen and the field is the first one on the first tab. */
    OK_FIRST_NO_ANCHOR,
    /** Every other case, including the field on another tab than the anchor. */
    MISPLACED
}
