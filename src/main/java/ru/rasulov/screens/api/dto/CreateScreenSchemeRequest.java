package ru.rasulov.screens.api.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Preview input of {@code create_screen_scheme}: the name, an optional description and the screens of the rows
 * ({@code DEFAULT} required; {@code CREATE}, {@code EDIT}, {@code VIEW} optional). Apply carries only {@code dryRun=false}
 * and {@code planId}. The operation keys stay plain text so that a bad key is answered with {@code VALIDATION_ERROR}.
 */
public final class CreateScreenSchemeRequest {
    private final Boolean dryRun;
    private final String name;
    private final String description;
    private final Map<String, String> screens;
    private final String planId;

    @JsonCreator
    public CreateScreenSchemeRequest(@JsonProperty("dryRun") Boolean dryRun,
                                     @JsonProperty("name") String name,
                                     @JsonProperty("description") String description,
                                     @JsonProperty("screens") Map<String, String> screens,
                                     @JsonProperty("planId") String planId) {
        this.dryRun = dryRun;
        this.name = name;
        this.description = description;
        this.screens = screens == null ? null : Collections.unmodifiableMap(new LinkedHashMap<String, String>(screens));
        this.planId = planId;
    }

    @JsonProperty("dryRun") public Boolean isDryRun() { return dryRun; }
    /** The name of the new scheme; trimmed, 1-255 characters. */
    @JsonProperty("name") public String getName() { return name; }
    @JsonProperty("description") public String getDescription() { return description; }
    /** Operation (DEFAULT, CREATE, EDIT, VIEW) to the id or exact name of an existing screen. */
    @JsonProperty("screens") public Map<String, String> getScreens() { return screens; }
    @JsonProperty("planId") public String getPlanId() { return planId; }
}
