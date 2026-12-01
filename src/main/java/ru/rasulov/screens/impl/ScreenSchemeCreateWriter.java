package ru.rasulov.screens.impl;

import com.atlassian.jira.issue.fields.screen.FieldScreenFactory;
import com.atlassian.jira.issue.fields.screen.FieldScreenScheme;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeItem;
import com.atlassian.jira.issue.fields.screen.FieldScreenSchemeManager;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenScheme;
import com.atlassian.jira.issue.fields.screen.issuetype.IssueTypeScreenSchemeManager;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse.Status;
import ru.rasulov.screens.impl.ScreenSchemeCreatePlan.PlannedRow;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Writes one planned Screen Scheme: the scheme, then its rows (DEFAULT first). Forward-only: the outcome is decided only by
 * a fresh read after {@code refresh()}. A scheme that is left incomplete is deleted by this writer, but only when it is
 * confirmed that no Issue Type Screen Scheme uses it; otherwise it stays and the outcome is UNKNOWN with its id.
 */
@Named
public class ScreenSchemeCreateWriter {
    private static final Logger log = LoggerFactory.getLogger(ScreenSchemeCreateWriter.class);
    private final FieldScreenFactory factory;
    private final FieldScreenSchemeManager fields;
    private final IssueTypeScreenSchemeManager tops;

    @Inject
    public ScreenSchemeCreateWriter(@ComponentImport FieldScreenFactory factory,
            @ComponentImport FieldScreenSchemeManager fields, @ComponentImport IssueTypeScreenSchemeManager tops) {
        this.factory = factory; this.fields = fields; this.tops = tops;
    }

    CreateScreenSchemeResponse write(ScreenSchemeCreatePlan plan) {
        FieldScreenScheme scheme = factory.createFieldScreenScheme();
        scheme.setName(plan.name);
        scheme.setDescription(plan.description);
        String error = null;
        try { fields.createFieldScreenScheme(scheme); }
        catch (RuntimeException e) {
            log.error("Could not create Screen Scheme '" + plan.name + "'", e);
            error = message(e);
        }
        Long id = scheme.getId();
        if (error != null || id == null) return withoutId(plan, error);

        for (PlannedRow row : plan.rows) {
            try {
                FieldScreenSchemeItem item = factory.createFieldScreenSchemeItem();
                item.setFieldScreenScheme(scheme);
                item.setIssueOperation(ScreenSchemeOperationPlan.operation(row.operation));
                item.setFieldScreen(row.screen);
                fields.createFieldScreenSchemeItem(item);
            } catch (RuntimeException e) {
                log.error("Could not store the " + row.operation + " row of Screen Scheme " + id, e);
                error = "Jira failed while storing the " + row.operation + " row: " + message(e);
                break;
            }
        }

        // The outcome comes only from the scheme read back from Jira.
        FieldScreenScheme fresh = null;
        boolean matches = false;
        try {
            fields.refresh();
            fresh = fields.getFieldScreenScheme(id);
            if (fresh == null) throw new IllegalStateException("the scheme is gone");
            matches = equalsPlan(plan, fresh);
        } catch (RuntimeException e) {
            log.error("Could not read back Screen Scheme " + id, e);
            fresh = null;
        }
        boolean readBack = fresh != null;
        FieldScreenScheme current = readBack ? fresh : scheme;
        String name = "Screen Scheme " + id + " '" + plan.name + "'";
        String cause = error == null ? (readBack ? "the scheme read back differs from the preview" : "the scheme could not be read back") : error;

        List<Long> connected;
        try { connected = bindings(current); }
        catch (RuntimeException e) {
            log.error("Could not check which Issue Type Screen Schemes use Screen Scheme " + id, e);
            String text = matches
                    ? name + " was created and matches the preview, but whether it is connected to an Issue Type Screen Scheme could not be checked, so it is not confirmed as unconnected."
                    : name + " is incomplete (" + cause + "), and whether it is connected to an Issue Type Screen Scheme could not be checked, so it was not deleted. Check it in the Jira admin.";
            return plan.response.outcome(Status.UNKNOWN, id, readBack, null, text);
        }
        if (!connected.isEmpty()) {
            String text = name + (matches ? " was created" : " is incomplete (" + cause + ")")
                    + ", but it is already connected to Issue Type Screen Scheme(s) " + connected + ", so it was not deleted. Check it in the Jira admin.";
            return plan.response.outcome(Status.UNKNOWN, id, readBack, connected, text);
        }
        if (matches) {
            return plan.response.outcome(Status.CREATED, id, true, connected,
                    name + " was created; the rows were read back from Jira and it is connected to no Issue Type Screen Scheme.");
        }
        return delete(plan, current, id, name, cause, readBack);
    }

    /** The create call threw or returned no id: only a fresh read by name tells whether a scheme exists. */
    private CreateScreenSchemeResponse withoutId(ScreenSchemeCreatePlan plan, String error) {
        String problem = error == null ? "Jira returned no id for the new scheme" : error;
        Long found = null;
        boolean exists = false;
        try {
            fields.refresh();
            for (FieldScreenScheme candidate : fields.getFieldScreenSchemes()) {
                if (plan.name.equals(candidate.getName())) { exists = true; found = candidate.getId(); break; }
            }
        } catch (RuntimeException e) {
            log.error("Could not look for Screen Scheme '" + plan.name + "' after the failed creation", e);
            return plan.response.outcome(Status.UNKNOWN, null, false, null, problem + ". It could not be checked whether Screen Scheme '"
                    + plan.name + "' exists; nothing was deleted. Check it in the Jira admin.");
        }
        if (exists) {
            return plan.response.outcome(Status.UNKNOWN, found, true, null, problem + ", but a Screen Scheme named '" + plan.name
                    + "' exists in Jira; nothing was deleted. Check it in the Jira admin.");
        }
        return plan.response.outcome(Status.FAILED, null, true, null, problem + ". No Screen Scheme named '" + plan.name
                + "' exists (confirmed by reading Jira): nothing was created.");
    }

    /** The scheme is confirmed unconnected and incomplete: delete its rows and itself, then decide by a fresh read. */
    private CreateScreenSchemeResponse delete(ScreenSchemeCreatePlan plan, FieldScreenScheme scheme, Long id, String name,
            String cause, boolean readBack) {
        try { fields.removeFieldSchemeItems(scheme); }
        catch (RuntimeException e) { log.error("Could not remove the rows of Screen Scheme " + id, e); }
        try { fields.removeFieldScreenScheme(scheme); }
        catch (RuntimeException e) { log.error("Could not remove Screen Scheme " + id, e); }
        boolean gone;
        try {
            fields.refresh();
            gone = fields.getFieldScreenScheme(id) == null;
        } catch (RuntimeException e) {
            log.error("Could not read Screen Scheme " + id + " after its deletion", e);
            return plan.response.outcome(Status.UNKNOWN, id, false, null, name + " was incomplete (" + cause
                    + ") and its deletion was attempted, but Jira could not be read afterwards. Check it in the Jira admin.");
        }
        if (gone) {
            return plan.response.outcome(Status.FAILED, id, true, null, name + " was created and deleted: it was incomplete ("
                    + cause + "). Nothing is left in Jira. Run a new preview before retrying.");
        }
        return plan.response.outcome(Status.UNKNOWN, id, true, null, name + " is incomplete (" + cause
                + ") and still exists after the deletion attempt. Check it in the Jira admin and delete it there.");
    }

    private List<Long> bindings(FieldScreenScheme scheme) {
        List<Long> ids = new ArrayList<Long>();
        for (Object top : tops.getIssueTypeScreenSchemes(scheme)) ids.add(((IssueTypeScreenScheme) top).getId());
        return ids;
    }

    private static boolean equalsPlan(ScreenSchemeCreatePlan plan, FieldScreenScheme fresh) {
        Map<String, Long> table = new java.util.TreeMap<String, Long>();
        for (FieldScreenSchemeItem item : fresh.getFieldScreenSchemeItems()) {
            if (item.getFieldScreen() == null) return false;
            if (table.put(ScreenSchemeOperationPlan.keyOf(item), item.getFieldScreen().getId()) != null) return false;
        }
        return plan.name.equals(fresh.getName()) && blank(plan.description).equals(blank(fresh.getDescription()))
                && plan.expectedTable().equals(table);
    }

    private static String blank(String text) { return text == null ? "" : text; }

    private static String message(RuntimeException e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
}
