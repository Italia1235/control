package ru.rasulov.common.impl.lookup;

import com.atlassian.jira.config.ConstantsManager;
import com.atlassian.jira.event.type.EventType;
import com.atlassian.jira.event.type.EventTypeManager;
import com.atlassian.jira.issue.fields.config.FieldConfig;
import com.atlassian.jira.issue.fields.config.FieldConfigScheme;
import com.atlassian.jira.issue.fields.config.manager.PrioritySchemeManager;
import com.atlassian.jira.issue.link.IssueLinkManager;
import com.atlassian.jira.issue.link.IssueLinkTypeManager;
import com.atlassian.jira.issue.priority.Priority;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.api.LookupLimits;
import ru.rasulov.common.api.dto.GroundingDtos;
import ru.rasulov.common.api.exception.InvalidRequestException;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Read-only reference facts a script needs from the live Jira: priorities, issue link types, event types and the
 * existence of explicitly named logins, groups and project roles. Bounded, never a dump of a catalog or a directory.
 */
@Named
public class GroundingCatalog {

    static final int MAX_NAME_LENGTH = 256;

    private final ConstantsManager constantsManager;
    private final IssueLinkTypeManager linkTypeManager;
    private final IssueLinkManager linkManager;
    private final EventTypeManager eventTypeManager;
    private final UserManager userManager;
    private final GroupManager groupManager;
    private final ProjectRoleManager projectRoleManager;
    private final ProjectManager projectManager;
    private final PrioritySchemeManager prioritySchemeManager;

    @Inject
    public GroundingCatalog(@ComponentImport ConstantsManager constantsManager,
                            @ComponentImport IssueLinkTypeManager linkTypeManager,
                            @ComponentImport IssueLinkManager linkManager,
                            @ComponentImport EventTypeManager eventTypeManager,
                            @ComponentImport UserManager userManager,
                            @ComponentImport GroupManager groupManager,
                            @ComponentImport ProjectRoleManager projectRoleManager,
                            @ComponentImport ProjectManager projectManager,
                            @ComponentImport PrioritySchemeManager prioritySchemeManager) {
        this.constantsManager = constantsManager;
        this.linkTypeManager = linkTypeManager;
        this.linkManager = linkManager;
        this.eventTypeManager = eventTypeManager;
        this.userManager = userManager;
        this.groupManager = groupManager;
        this.projectRoleManager = projectRoleManager;
        this.projectManager = projectManager;
        this.prioritySchemeManager = prioritySchemeManager;
    }

    public GroundingDtos.PriorityList priorities(String query, Integer limit) {
        return priorities(query, limit, null);
    }

    public GroundingDtos.PriorityList priorities(String query, Integer limit, String projectKey) {
        int size = size(limit);
        String needle = needle(query);
        String trimmedProject = projectKey == null ? "" : projectKey.trim();
        boolean projectScoped = !trimmedProject.isEmpty();
        Collection<Priority> source;
        if (projectScoped) {
            Project project = projectManager.getProjectObjByKeyIgnoreCase(trimmedProject);
            if (project == null) {
                throw new InvalidRequestException("No project has key '" + trimmedProject + "'.");
            }
            FieldConfigScheme scheme = prioritySchemeManager.getScheme(project);
            FieldConfig config = scheme == null ? null : prioritySchemeManager.getFieldConfigForDefaultMapping(scheme);
            List<String> optionIds = config == null ? null : prioritySchemeManager.getOptions(config);
            source = optionIds == null ? constantsManager.getPriorities()
                    : prioritySchemeManager.getPrioritiesFromIds(optionIds);
        } else {
            source = constantsManager.getPriorities();
        }
        List<GroundingDtos.Priority> matching = new ArrayList<GroundingDtos.Priority>();
        for (Priority priority : safe(source)) {
            if (priority == null) continue;
            if (contains(priority.getId(), needle) || contains(priority.getName(), needle)) {
                matching.add(new GroundingDtos.Priority(priority.getId(), priority.getName(), priority.getSequence()));
            }
        }
        if (!projectScoped) {
            Collections.sort(matching, new Comparator<GroundingDtos.Priority>() {
                @Override
                public int compare(GroundingDtos.Priority a, GroundingDtos.Priority b) {
                    if (a.getSequence() == null || b.getSequence() == null) {
                        if (a.getSequence() != null) return -1;
                        if (b.getSequence() != null) return 1;
                    } else {
                        int bySequence = a.getSequence().compareTo(b.getSequence());
                        if (bySequence != 0) return bySequence;
                    }
                    return String.valueOf(a.getId()).compareTo(String.valueOf(b.getId()));
                }
            });
        }
        return new GroundingDtos.PriorityList(matching.size(), head(matching, size));
    }

    public GroundingDtos.IssueLinkTypeList issueLinkTypes(String query, Integer limit) {
        int size = size(limit);
        String needle = needle(query);
        List<GroundingDtos.IssueLinkType> matching = new ArrayList<GroundingDtos.IssueLinkType>();
        for (com.atlassian.jira.issue.link.IssueLinkType type : safe(linkTypeManager.getIssueLinkTypes(false))) {
            if (type == null) continue;
            if (contains(idText(type.getId()), needle) || contains(type.getName(), needle)
                    || contains(type.getInward(), needle) || contains(type.getOutward(), needle)) {
                String style = type.getStyle();
                matching.add(new GroundingDtos.IssueLinkType(type.getId(), type.getName(), type.getInward(),
                        type.getOutward(), style == null || style.isEmpty() ? null : style));
            }
        }
        Collections.sort(matching, new Comparator<GroundingDtos.IssueLinkType>() {
            @Override
            public int compare(GroundingDtos.IssueLinkType a, GroundingDtos.IssueLinkType b) {
                int byName = String.valueOf(a.getName()).compareToIgnoreCase(String.valueOf(b.getName()));
                return byName != 0 ? byName : compareLong(a.getId(), b.getId());
            }
        });
        return new GroundingDtos.IssueLinkTypeList(linkManager.isLinkingEnabled(), matching.size(),
                head(matching, size));
    }

    public GroundingDtos.IssueEventList issueEvents(String query, Integer limit) {
        int size = size(limit);
        String needle = needle(query);
        List<GroundingDtos.IssueEvent> matching = new ArrayList<GroundingDtos.IssueEvent>();
        for (EventType event : safe(eventTypeManager.getEventTypes())) {
            if (event == null) continue;
            if (contains(idText(event.getId()), needle) || contains(event.getName(), needle)) {
                matching.add(new GroundingDtos.IssueEvent(event.getId(), event.getName(), event.isSystemEventType()));
            }
        }
        Collections.sort(matching, new Comparator<GroundingDtos.IssueEvent>() {
            @Override
            public int compare(GroundingDtos.IssueEvent a, GroundingDtos.IssueEvent b) {
                return compareLong(a.getId(), b.getId());
            }
        });
        return new GroundingDtos.IssueEventList(matching.size(), head(matching, size));
    }

    public GroundingDtos.PrincipalLookup principals(List<String> usernames, List<String> groups,
                                                    List<String> projectRoles) {
        List<String> users = names("usernames", usernames);
        List<String> groupNames = names("groups", groups);
        List<String> roleNames = names("projectRoles", projectRoles);
        int count = users.size() + groupNames.size() + roleNames.size();
        if (count < 1 || count > LookupLimits.MAX_PRINCIPAL_LOOKUP_ITEMS) {
            throw new InvalidRequestException("Give from 1 to " + LookupLimits.MAX_PRINCIPAL_LOOKUP_ITEMS
                    + " names in total in usernames, groups and projectRoles; got " + count + ".");
        }
        List<GroundingDtos.PrincipalUser> userResult = new ArrayList<GroundingDtos.PrincipalUser>();
        for (String name : users) {
            ApplicationUser user = userManager.getUserByName(name);
            userResult.add(user == null ? new GroundingDtos.PrincipalUser(name, false, null)
                    : new GroundingDtos.PrincipalUser(user.getName(), true, user.isActive()));
        }
        List<GroundingDtos.PrincipalGroup> groupResult = new ArrayList<GroundingDtos.PrincipalGroup>();
        for (String name : groupNames) {
            Group group = groupManager.getGroup(name);
            groupResult.add(group == null ? new GroundingDtos.PrincipalGroup(name, false)
                    : new GroundingDtos.PrincipalGroup(group.getName(), true));
        }
        List<GroundingDtos.PrincipalRole> roleResult = new ArrayList<GroundingDtos.PrincipalRole>();
        if (!roleNames.isEmpty()) {
            Collection<ProjectRole> roles = safe(projectRoleManager.getProjectRoles());
            for (String name : roleNames) {
                ProjectRole found = null;
                for (ProjectRole role : roles) {
                    if (role != null && role.getName() != null && role.getName().equalsIgnoreCase(name)) {
                        found = role;
                        break;
                    }
                }
                roleResult.add(found == null ? new GroundingDtos.PrincipalRole(null, name, false)
                        : new GroundingDtos.PrincipalRole(found.getId(), found.getName(), true));
            }
        }
        return new GroundingDtos.PrincipalLookup(userResult, groupResult, roleResult);
    }

    /** Trimmed names of one array: not blank, 1..256 characters, no duplicate ignoring case. */
    private static List<String> names(String argument, List<String> given) {
        List<String> result = new ArrayList<String>();
        if (given == null) return result;
        Set<String> seen = new HashSet<String>();
        for (String raw : given) {
            String trimmed = raw == null ? "" : raw.trim();
            if (trimmed.isEmpty()) {
                throw new InvalidRequestException("The argument '" + argument + "' must not contain blank names.");
            }
            if (trimmed.length() > MAX_NAME_LENGTH) {
                throw new InvalidRequestException("A name in '" + argument + "' is longer than " + MAX_NAME_LENGTH
                        + " characters.");
            }
            if (!seen.add(trimmed.toLowerCase(Locale.ROOT))) {
                throw new InvalidRequestException("The argument '" + argument + "' names '" + trimmed
                        + "' more than once (ignoring case).");
            }
            result.add(trimmed);
        }
        return result;
    }

    private static int size(Integer limit) {
        if (limit == null) return LookupLimits.DEFAULT_REFERENCE_LIST_SIZE;
        if (limit < 1 || limit > LookupLimits.MAX_REFERENCE_LIST_SIZE) {
            throw new InvalidRequestException("The argument 'limit' must be a whole number from 1 to "
                    + LookupLimits.MAX_REFERENCE_LIST_SIZE + ".");
        }
        return limit;
    }

    private static String needle(String query) {
        return query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean contains(String value, String needle) {
        return needle.isEmpty() || (value != null && value.toLowerCase(Locale.ROOT).contains(needle));
    }

    private static String idText(Long id) {
        return id == null ? null : id.toString();
    }

    private static int compareLong(Long a, Long b) {
        if (a == null || b == null) {
            if (a != null) return -1;
            if (b != null) return 1;
            return 0;
        }
        return a.compareTo(b);
    }

    private static <T> Collection<T> safe(Collection<T> values) {
        return values == null ? Collections.<T>emptyList() : values;
    }

    private static <T> List<T> head(List<T> list, int size) {
        return list.subList(0, Math.min(size, list.size()));
    }
}
