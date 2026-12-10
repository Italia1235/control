package ru.rasulov.screens.impl.layout;

import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.workflow.AssignableWorkflowScheme;
import com.atlassian.jira.workflow.JiraWorkflow;
import com.atlassian.jira.workflow.WorkflowManager;
import com.atlassian.jira.workflow.WorkflowSchemeManager;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.opensymphony.workflow.loader.ActionDescriptor;
import org.ofbiz.core.entity.GenericValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rasulov.common.api.dto.ProjectRef;
import ru.rasulov.screens.api.dto.layout.LayoutWarning;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage.Reason;
import ru.rasulov.screens.api.dto.layout.WorkflowUsage.Status;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Finds where screens are bound to workflow transitions ({@code jira.fieldscreen.id}) across live, inactive and draft
 * workflows, and which projects consume those workflows. One traversal serves every screen of one preview and nothing
 * is cached between requests: a stale cache would hide exactly what the preview must show.
 *
 * <p>The traversal is bounded by a count of examined transitions, not by time, so two traversals of unchanged Jira
 * return the same result and a plan fingerprint that includes it stays stable. The bound limits comparing transitions
 * and reading schemes; loading the workflows themselves ({@code getWorkflowsIncludingDrafts}) is not limited by it.
 * Any incompleteness is reported as {@code UNKNOWN}, never as {@code NOT_USED}.
 */
@Named
public class ScreenWorkflowUsageReader {
    static final int MAX_ACTIONS_EXAMINED = 100_000;
    static final int MAX_LISTED = 10;
    static final String SCREEN_ATTRIBUTE = "jira.fieldscreen.id";
    private static final int WARNING_NAMES = 3;
    private static final Logger LOG = LoggerFactory.getLogger(ScreenWorkflowUsageReader.class);

    private final WorkflowManager workflows;
    private final WorkflowSchemeManager schemes;
    private final ProjectManager projects;
    private final int actionLimit;

    @Inject
    public ScreenWorkflowUsageReader(@ComponentImport WorkflowManager workflows,
            @ComponentImport WorkflowSchemeManager schemes, @ComponentImport ProjectManager projects) {
        this(workflows, schemes, projects, MAX_ACTIONS_EXAMINED);
    }

    ScreenWorkflowUsageReader(WorkflowManager workflows, WorkflowSchemeManager schemes, ProjectManager projects,
                              int actionLimit) {
        this.workflows = workflows;
        this.schemes = schemes;
        this.projects = projects;
        this.actionLimit = actionLimit;
    }

    /** One entry per requested screen id; never throws for Jira read failures. */
    public Map<Long, WorkflowUsage> read(Collection<Long> screenIds) {
        Map<Long, WorkflowUsage> result = new LinkedHashMap<>();
        if (screenIds.isEmpty()) return result;
        long started = System.nanoTime();
        Scan scan = new Scan(screenIds);
        scan.run();
        for (Long id : screenIds) result.put(id, scan.usage(id));
        if (LOG.isDebugEnabled()) LOG.debug("Screen workflow usage: screens={} workflows={} actionsExamined={} found={} incomplete={} ms={}",
                screenIds.size(), scan.workflowsRead, scan.examined, scan.found(), scan.readError || scan.limited,
                (System.nanoTime() - started) / 1_000_000);
        return result;
    }

    /** Warnings for one screen's usage; the same text for every tool, empty when the screen is not on any transition. */
    public static List<LayoutWarning> warnings(WorkflowUsage usage) {
        List<LayoutWarning> result = new ArrayList<>();
        if (usage.getWorkflows() > 0) {
            StringBuilder text = new StringBuilder("This screen is used on ")
                    .append(count(usage.getTransitions(), "transition")).append(" of ")
                    .append(count(usage.getWorkflows(), "workflow")).append(", consumed by ")
                    .append(count(usage.getProjects(), "project")).append(". Changing it changes what users see on those transitions.");
            List<String> names = new ArrayList<>();
            for (WorkflowUsage.Item item : usage.getWorkflowItems()) {
                if (names.size() == WARNING_NAMES) break;
                List<String> transitions = new ArrayList<>();
                for (WorkflowUsage.Transition transition : item.getTransitions()) {
                    if (transitions.size() == WARNING_NAMES) break;
                    transitions.add(transition.getName());
                }
                names.add(item.getName() + (item.isDraft() ? " (draft)" : "") + " [" + String.join(", ", transitions)
                        + (item.getTransitionCount() > transitions.size() ? ", ..." : "") + "]");
            }
            text.append(" Workflows: ").append(String.join("; ", names)).append(usage.getWorkflows() > names.size() ? "; ..." : "").append('.');
            List<String> keys = new ArrayList<>();
            for (ProjectRef project : usage.getProjectNames()) { if (keys.size() == WARNING_NAMES) break; keys.add(project.getKey()); }
            if (!keys.isEmpty()) text.append(" Projects: ").append(String.join(", ", keys)).append(usage.getProjects() > keys.size() ? ", ..." : "").append('.');
            if (usage.isTruncated()) text.append(" The lists are truncated; the counts are exact for what was read.");
            result.add(new LayoutWarning("WORKFLOW_TRANSITION_SCREEN", text.toString()));
        }
        if (usage.getStatus() == Status.UNKNOWN) result.add(new LayoutWarning("WORKFLOW_USAGE_UNKNOWN",
                "Use of this screen on workflow transitions could not be fully determined (" + usage.getReason()
                        + "); anything reported is a lower bound. Check workflows before confirming."));
        return result;
    }

    private static String count(int n, String noun) { return n + " " + noun + (n == 1 ? "" : "s"); }

    private static String lower(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT); }

    /** A workflow version (live or draft) that has at least one transition on a target screen. */
    private static final class Version {
        final String name;
        final boolean draft;
        boolean active;
        List<Project> consumers = List.of();
        Version(String name, boolean draft) { this.name = name; this.draft = draft; }
    }

    private static final class Hit {
        final Version version;
        final TreeMap<Integer, String> transitions = new TreeMap<>();
        Hit(Version version) { this.version = version; }
    }

    private static final class Candidate {
        final JiraWorkflow workflow;
        final String name;
        final boolean draft;
        Candidate(JiraWorkflow workflow) {
            this.workflow = workflow; this.name = workflow.getName(); this.draft = workflow.isDraftWorkflow();
        }
    }

    /** State of one traversal. */
    private final class Scan {
        final Map<String, Long> targets = new HashMap<>();
        final Map<Long, List<Hit>> hits = new HashMap<>();
        final Map<String, List<Project>> consumersByName = new HashMap<>();
        Set<String> defaultSchemeWorkflows;
        List<Project> defaultSchemeProjects;
        int examined, workflowsRead;
        boolean readError, limited;

        Scan(Collection<Long> screenIds) {
            for (Long id : screenIds) { targets.put(String.valueOf(id), id); hits.put(id, new ArrayList<>()); }
        }

        void run() {
            List<Candidate> ordered = new ArrayList<>();
            try {
                for (JiraWorkflow workflow : workflows.getWorkflowsIncludingDrafts()) if (workflow != null) ordered.add(new Candidate(workflow));
                ordered.sort(Comparator.comparing((Candidate c) -> lower(c.name)).thenComparing(c -> c.name == null ? "" : c.name)
                        .thenComparing(c -> c.draft));
            } catch (RuntimeException e) {
                LOG.warn("Cannot list workflows to find screen usage on transitions", e);
                readError = true;
                return;
            }
            for (Candidate candidate : ordered) {
                if (examined >= actionLimit) { limited = true; return; }
                try { scan(candidate); }
                catch (RuntimeException e) {
                    LOG.warn("Cannot read workflow '{}' to find screen usage on transitions", candidate.name, e);
                    readError = true;
                }
            }
        }

        private void scan(Candidate candidate) {
            Map<Long, TreeMap<Integer, String>> found = new LinkedHashMap<>();
            for (ActionDescriptor action : candidate.workflow.getAllActions()) {
                examined++;
                Map<?, ?> meta = action.getMetaAttributes();
                Object value = meta == null ? null : meta.get(SCREEN_ATTRIBUTE);
                Long screen = value == null ? null : targets.get(String.valueOf(value).trim());
                if (screen != null) found.computeIfAbsent(screen, k -> new TreeMap<>()).put(action.getId(), action.getName());
            }
            workflowsRead++;
            if (found.isEmpty()) return;
            Version version = new Version(candidate.name, candidate.draft);
            JiraWorkflow live = candidate.draft ? workflows.getWorkflow(candidate.name) : candidate.workflow;
            try { version.active = live != null && live.isActive(); }
            catch (Exception e) { readError = true; LOG.warn("Cannot tell whether workflow '{}' is active", candidate.name, e); }
            version.consumers = consumers(candidate.name, live);
            for (Map.Entry<Long, TreeMap<Integer, String>> entry : found.entrySet()) {
                Hit hit = new Hit(version);
                hit.transitions.putAll(entry.getValue());
                hits.get(entry.getKey()).add(hit);
            }
        }

        private List<Project> consumers(String name, JiraWorkflow live) {
            List<Project> cached = consumersByName.get(name);
            if (cached != null) return cached;
            Map<Long, Project> distinct = new LinkedHashMap<>();
            try {
                if (live != null) for (GenericValue stored : schemes.getSchemesForWorkflow(live)) {
                    Long id = stored.getLong("id");
                    AssignableWorkflowScheme scheme = id == null ? null : schemes.getWorkflowSchemeObj(id);
                    if (scheme != null) for (Project project : schemes.getProjectsUsing(scheme)) add(distinct, project);
                }
                if (usedByDefaultScheme(name)) for (Project project : defaultSchemeProjects()) add(distinct, project);
            } catch (RuntimeException e) {
                LOG.warn("Cannot read the projects that use workflow '{}'", name, e);
                readError = true;
            }
            List<Project> sorted = new ArrayList<>(distinct.values());
            sorted.sort(Comparator.comparing(Project::getKey));
            consumersByName.put(name, sorted);
            return sorted;
        }

        private boolean usedByDefaultScheme(String name) {
            if (defaultSchemeWorkflows == null) {
                Set<String> names = new HashSet<>();
                AssignableWorkflowScheme scheme = schemes.getDefaultWorkflowScheme();
                if (scheme != null) {
                    names.add(scheme.getActualDefaultWorkflow());
                    Map<String, String> mappings = scheme.getMappings();
                    if (mappings != null) names.addAll(mappings.values());
                }
                defaultSchemeWorkflows = names;
            }
            return defaultSchemeWorkflows.contains(name);
        }

        /** Projects without a stored workflow scheme; read once, only when a hit workflow is on the default scheme. */
        private List<Project> defaultSchemeProjects() {
            if (defaultSchemeProjects == null) {
                List<Project> result = new ArrayList<>();
                for (Project project : projects.getProjects()) if (project != null && schemes.isUsingDefaultScheme(project)) result.add(project);
                defaultSchemeProjects = result;
            }
            return defaultSchemeProjects;
        }

        private void add(Map<Long, Project> distinct, Project project) {
            if (project != null && !project.isArchived()) distinct.put(project.getId(), project);
        }

        int found() {
            int total = 0;
            for (List<Hit> list : hits.values()) total += list.size();
            return total;
        }

        WorkflowUsage usage(Long screenId) {
            List<Hit> list = hits.get(screenId);
            Map<Long, Project> projectsById = new LinkedHashMap<>();
            List<WorkflowUsage.Item> items = new ArrayList<>();
            int transitions = 0;
            boolean truncated = list.size() > MAX_LISTED;
            for (Hit hit : list) {
                transitions += hit.transitions.size();
                truncated |= hit.transitions.size() > MAX_LISTED;
                for (Project project : hit.version.consumers) projectsById.put(project.getId(), project);
                if (items.size() < MAX_LISTED) {
                    List<WorkflowUsage.Transition> shown = new ArrayList<>();
                    for (Map.Entry<Integer, String> transition : hit.transitions.entrySet()) {
                        if (shown.size() == MAX_LISTED) break;
                        shown.add(new WorkflowUsage.Transition(transition.getKey(), transition.getValue()));
                    }
                    items.add(new WorkflowUsage.Item(hit.version.name, hit.version.draft, hit.version.active, hit.transitions.size(), shown));
                }
            }
            List<Project> sorted = new ArrayList<>(projectsById.values());
            sorted.sort(Comparator.comparing(Project::getKey));
            List<ProjectRef> refs = new ArrayList<>();
            for (Project project : sorted) { if (refs.size() == MAX_LISTED) break; refs.add(new ProjectRef(project.getKey(), project.getName())); }
            truncated |= sorted.size() > MAX_LISTED;
            Reason reason = readError ? Reason.READ_ERROR : limited ? Reason.ACTION_LIMIT_EXCEEDED : null;
            Status status = reason != null ? Status.UNKNOWN : list.isEmpty() ? Status.NOT_USED : Status.USED;
            return new WorkflowUsage(status, list.size(), transitions, sorted.size(), items, refs, truncated, reason);
        }
    }
}
