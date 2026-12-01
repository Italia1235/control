package ru.rasulov.common.impl.screen;

/** The one way a field id given by a caller is written down for screen tools: {@code customfield_N} or a system id. */
public final class ScreenFieldIds {

    private static final String CUSTOM = "customfield_";

    private ScreenFieldIds() {
    }

    /** Trims; a bare number {@code N} and any spelling of the prefix become {@code customfield_N}; {@code null} stays. */
    public static String normalize(String input) {
        if (input == null) return null;
        String id = input.trim();
        if (!id.isEmpty() && id.chars().allMatch(c -> c >= '0' && c <= '9')) return CUSTOM + id;
        if (id.regionMatches(true, 0, CUSTOM, 0, CUSTOM.length())) return CUSTOM + id.substring(CUSTOM.length());
        return id;
    }
}
