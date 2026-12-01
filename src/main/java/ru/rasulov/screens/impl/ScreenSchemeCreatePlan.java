package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreen;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.ErrorCode;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Resolution;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One planned creation of a Screen Scheme: the saved name and description, the explicit rows in write order (DEFAULT first),
 * the preview and its fingerprint.
 */
final class ScreenSchemeCreatePlan {
    final String name;
    final String description;
    final List<PlannedRow> rows;
    final CreateScreenSchemeResponse response;
    final String fingerprint;

    ScreenSchemeCreatePlan(String name, String description, List<PlannedRow> rows, CreateScreenSchemeResponse response,
            String fingerprint) {
        this.name = name; this.description = description; this.rows = rows; this.response = response;
        this.fingerprint = fingerprint;
    }

    /** The operation to screen id table the scheme must hold after the write. */
    Map<String, Long> expectedTable() {
        Map<String, Long> table = new TreeMap<String, Long>();
        for (PlannedRow row : rows) table.put(row.operation, row.screen.getId());
        return table;
    }

    /** An explicit row: the operation, the screen and how the screen was found. */
    static final class PlannedRow {
        final String operation;
        final FieldScreen screen;
        final Resolution resolution;

        PlannedRow(String operation, FieldScreen screen, Resolution resolution) {
            this.operation = operation; this.screen = screen; this.resolution = resolution;
        }
    }

    /** A request that cannot be planned; {@code existingId} is the Screen Scheme that holds a taken name. */
    static final class Failure extends RuntimeException {
        final ErrorCode code;
        final Long existingId;

        Failure(ErrorCode code, String message) { this(code, message, null); }

        Failure(ErrorCode code, String message, Long existingId) {
            super(message);
            this.code = code; this.existingId = existingId;
        }
    }
}
