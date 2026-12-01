package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.issue.fields.screen.FieldScreenScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeManager;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.screens.api.dto.CreateScreenSchemeRequest;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.ErrorCode;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Resolution;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Row;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.ScreenRef;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Source;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Status;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Warning;
import ru.rasulov.screens.impl.ScreenSchemeCreatePlan.Failure;
import ru.rasulov.screens.impl.ScreenSchemeCreatePlan.PlannedRow;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ru.rasulov.screens.impl.ScreenSchemeOperationPlan.DEFAULT;
import static ru.rasulov.screens.impl.ScreenSchemeOperationPlan.OPERATIONS;

/**
 * Plans the creation of one Screen Scheme: validates the request, checks that no Screen Scheme has exactly the name,
 * resolves every screen (an id when the text is a positive id of an existing screen, else the one screen with that name
 * ignoring case) and fixes the rows in write order. The fingerprint covers the saved name and description and, per row,
 * the screen's id and name and how it was found; whether a screen chosen by id has a namesake is irrelevant.
 */
@Named
public class ScreenSchemeCreatePlanner {
    static final int MAX_LENGTH = 255;
    private final FieldScreenSchemeManager schemes;
    private final FieldScreenManager screens;
    private final ActionPlanCodec codec;

    @Inject
    public ScreenSchemeCreatePlanner(@ComponentImport FieldScreenSchemeManager schemes,
            @ComponentImport FieldScreenManager screens, ActionPlanCodec codec) {
        this.schemes = schemes; this.screens = screens; this.codec = codec;
    }

    ScreenSchemeCreatePlan plan(CreateScreenSchemeRequest request) {
        String name = request.getName() == null ? null : request.getName().trim();
        if (name == null || name.isEmpty() || name.length() > MAX_LENGTH || hasControl(name)) {
            throw new Failure(ErrorCode.VALIDATION_ERROR, "name must be 1-" + MAX_LENGTH + " characters after trimming, without control characters.");
        }
        String description = request.getDescription();
        if (description != null && (description.length() > MAX_LENGTH || hasControl(description))) {
            throw new Failure(ErrorCode.VALIDATION_ERROR, "description must be at most " + MAX_LENGTH + " characters, without control characters.");
        }
        Map<String, String> references = references(request.getScreens());
        for (FieldScreenScheme existing : schemes.getFieldScreenSchemes()) {
            if (name.equals(existing.getName())) throw new Failure(ErrorCode.NAME_TAKEN,
                    "Screen Scheme " + existing.getId() + " is already named '" + name + "'. Choose another name; "
                            + "set_screen_scheme_operations edits the rows of an existing scheme.", existing.getId());
        }

        Map<String, Resolved> resolved = new HashMap<String, Resolved>();
        List<PlannedRow> rows = new ArrayList<PlannedRow>();
        for (String operation : OPERATIONS) {
            String reference = references.get(operation);
            if (reference == null) continue;
            Resolved screen = resolved.get(reference);
            if (screen == null) { screen = resolve(reference, operation); resolved.put(reference, screen); }
            rows.add(new PlannedRow(operation, screen.screen, screen.resolution));
        }

        FieldScreen fallback = rows.get(0).screen;
        List<Row> view = new ArrayList<Row>();
        List<List<Object>> state = new ArrayList<List<Object>>();
        for (String operation : OPERATIONS) {
            PlannedRow own = null;
            for (PlannedRow row : rows) if (row.operation.equals(operation)) own = row;
            FieldScreen shown = own == null ? fallback : own.screen;
            view.add(new Row(operation, new ScreenRef(shown.getId(), shown.getName()),
                    own == null ? Source.VIA_DEFAULT : Source.EXPLICIT, own == null ? null : own.resolution));
            state.add(Arrays.<Object>asList(operation, shown.getId(), shown.getName(), own == null ? "VIA_DEFAULT" : own.resolution.name()));
        }
        List<Warning> warnings = Collections.singletonList(new Warning("NOT_ASSIGNED",
                "The scheme is not assigned to any Issue Type Screen Scheme or project; connect it with set_issue_type_screen_scheme_mappings."));
        String message = "Preview: one new Screen Scheme '" + name + "' with " + rows.size() + " stored row(s) will be created; "
                + "an operation without a row uses the DEFAULT screen. Nothing else is changed.";
        CreateScreenSchemeResponse response = new CreateScreenSchemeResponse(Status.WOULD_CREATE, true, null, name, description,
                view, warnings, null, null, null, message, null, null, null);
        String fingerprint = codec.fingerprint(Arrays.<Object>asList(name, description, state));
        return new ScreenSchemeCreatePlan(name, description, rows, response, fingerprint);
    }

    /** Operation to trimmed screen text; only DEFAULT, CREATE, EDIT, VIEW are accepted and DEFAULT is required. */
    private static Map<String, String> references(Map<String, String> requested) {
        Map<String, String> references = new HashMap<String, String>();
        if (requested != null) {
            for (Map.Entry<String, String> entry : requested.entrySet()) {
                String operation = entry.getKey();
                if (!OPERATIONS.contains(operation)) throw new Failure(ErrorCode.VALIDATION_ERROR,
                        "screens accepts only DEFAULT, CREATE, EDIT and VIEW, not '" + operation + "'.");
                String text = entry.getValue() == null ? "" : entry.getValue().trim();
                if (text.isEmpty()) {
                    if (DEFAULT.equals(operation)) continue;
                    throw new Failure(ErrorCode.VALIDATION_ERROR, "screens." + operation + " must be a screen id or name; leave the operation out to use DEFAULT.");
                }
                references.put(operation, text);
            }
        }
        if (!references.containsKey(DEFAULT)) throw new Failure(ErrorCode.DEFAULT_ROW_REQUIRED,
                "screens.DEFAULT is required: it is the screen of every operation that has no row of its own.");
        return references;
    }

    private Resolved resolve(String text, String operation) {
        Long id = positiveId(text);
        if (id != null) {
            FieldScreen byId = screens.getFieldScreen(id);
            if (byId != null) return new Resolved(byId, Resolution.BY_ID);
        }
        FieldScreen found = null;
        List<Long> ids = new ArrayList<Long>();
        for (FieldScreen candidate : screens.getFieldScreens()) {
            if (candidate.getName() != null && candidate.getName().equalsIgnoreCase(text)) {
                if (found == null) found = candidate;
                ids.add(candidate.getId());
            }
        }
        if (ids.size() > 1) throw new Failure(ErrorCode.SCREEN_AMBIGUOUS,
                "screens." + operation + ": several screens are named '" + text + "' (ids " + ids + "). Use the exact id.");
        if (found == null) throw new Failure(ErrorCode.SCREEN_NOT_FOUND,
                "screens." + operation + ": no screen has the id or name '" + text + "'. Only existing screens can be used; create_screen makes a new one.");
        return new Resolved(found, Resolution.BY_NAME);
    }

    private static Long positiveId(String text) {
        if (text.length() > 18) return null;
        for (int i = 0; i < text.length(); i++) if (!Character.isDigit(text.charAt(i))) return null;
        long id = Long.parseLong(text);
        return id > 0 ? Long.valueOf(id) : null;
    }

    private static boolean hasControl(String text) {
        for (int i = 0; i < text.length(); i++) if (Character.isISOControl(text.charAt(i))) return true;
        return false;
    }

    private static final class Resolved {
        final FieldScreen screen;
        final Resolution resolution;
        Resolved(FieldScreen screen, Resolution resolution) { this.screen = screen; this.resolution = resolution; }
    }
}
