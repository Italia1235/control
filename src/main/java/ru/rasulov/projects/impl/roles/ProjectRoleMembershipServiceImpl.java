package ru.rasulov.projects.impl.roles;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.bc.projectroles.ProjectRoleService;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleActor;
import com.atlassian.jira.security.roles.ProjectRoleActors;
import com.atlassian.jira.security.roles.RoleActor;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.jira.util.ErrorCollection;
import com.atlassian.jira.util.SimpleErrorCollection;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rasulov.common.api.exception.ServiceException;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.ActionPlanStore;
import ru.rasulov.common.impl.AdministratorGuard;
import ru.rasulov.common.impl.NamedLock;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.undo.ChangeJournal;
import ru.rasulov.projects.api.ProjectRoleMembershipService;
import ru.rasulov.projects.api.dto.roles.AffectedRoleSummary;
import ru.rasulov.projects.api.dto.roles.GetProjectRolesRequest;
import ru.rasulov.projects.api.dto.roles.ProjectRef;
import ru.rasulov.projects.api.dto.roles.ProjectRoleActorsResponse;
import ru.rasulov.projects.api.dto.roles.ProjectRoleRef;
import ru.rasulov.projects.api.dto.roles.ProjectRoleSummary;
import ru.rasulov.projects.api.dto.roles.ProjectRolesResponse;
import ru.rasulov.projects.api.dto.roles.RoleActorChangeInput;
import ru.rasulov.projects.api.dto.roles.RoleActorChangeRow;
import ru.rasulov.projects.api.dto.roles.RoleActorView;
import ru.rasulov.projects.api.dto.roles.RoleActorWarning;
import ru.rasulov.projects.api.dto.roles.RoleMembershipView;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsRequest;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsResponse;
import ru.rasulov.projects.api.dto.roles.SubjectCandidate;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static ru.rasulov.projects.api.dto.roles.RoleActorChangeInput.ACTION_ADD;
import static ru.rasulov.projects.api.dto.roles.RoleActorChangeInput.ACTION_REMOVE;
import static ru.rasulov.projects.api.dto.roles.RoleActorChangeRow.*;
import static ru.rasulov.projects.api.dto.roles.RoleActorView.TYPE_GROUP;
import static ru.rasulov.projects.api.dto.roles.RoleActorView.TYPE_USER;
import static ru.rasulov.projects.api.dto.roles.RoleActorWarning.*;

/**
 * Read and targeted ADD/REMOVE management of Jira project role actors within a single project.
 * Never replaces full actor sets, never touches default actors, groups, users, or permission schemes.
 */
@Named
@ExportAsService(ProjectRoleMembershipService.class)
public class ProjectRoleMembershipServiceImpl implements ProjectRoleMembershipService {

    static final String OPERATION = "set_project_role_actors";
    static final String LOCK_NAME = "ru.rasulov.control.project-role-actors";
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_CHANGES = 50;

    private static final Logger log = LoggerFactory.getLogger(ProjectRoleMembershipServiceImpl.class);

    private static final Comparator<ProjectRole> ROLE_BY_NAME = new Comparator<ProjectRole>() {
        @Override
        public int compare(ProjectRole a, ProjectRole b) {
            String na = safe(a.getName());
            String nb = safe(b.getName());
            int cmp = String.CASE_INSENSITIVE_ORDER.compare(na, nb);
            if (cmp != 0) return cmp;
            cmp = na.compareTo(nb);
            if (cmp != 0) return cmp;
            return Long.compare(a.getId() == null ? 0L : a.getId(), b.getId() == null ? 0L : b.getId());
        }
    };

    private static final Comparator<RoleActorView.UserActor> USER_ACTOR_ORDER = new Comparator<RoleActorView.UserActor>() {
        @Override
        public int compare(RoleActorView.UserActor a, RoleActorView.UserActor b) {
            int cmp = compareNullableIgnoreCase(a.getUsername(), b.getUsername());
            if (cmp != 0) return cmp;
            cmp = compareNullableExact(a.getUsername(), b.getUsername());
            if (cmp != 0) return cmp;
            return safe(a.getUserKey()).compareTo(safe(b.getUserKey()));
        }
    };

    private static final Comparator<RoleActorView.GroupActor> GROUP_ACTOR_ORDER = new Comparator<RoleActorView.GroupActor>() {
        @Override
        public int compare(RoleActorView.GroupActor a, RoleActorView.GroupActor b) {
            int cmp = String.CASE_INSENSITIVE_ORDER.compare(safe(a.getName()), safe(b.getName()));
            if (cmp != 0) return cmp;
            return safe(a.getName()).compareTo(safe(b.getName()));
        }
    };

    private final ProjectRoleService projectRoleService;
    private final ProjectManager projectManager;
    private final UserManager userManager;
    private final GroupManager groupManager;
    private final AdministratorGuard guard;
    private final NamedLock lock;
    private final ActionPlanStore plans;
    private final PreviewPlanExecutor executor;
    private final ActionPlanCodec codec;
    private final ChangeJournal journal;

    @Inject
    public ProjectRoleMembershipServiceImpl(@ComponentImport ProjectRoleService projectRoleService,
                                            @ComponentImport ProjectManager projectManager,
                                            @ComponentImport UserManager userManager,
                                            @ComponentImport GroupManager groupManager,
                                            AdministratorGuard guard,
                                            NamedLock lock,
                                            ActionPlanStore plans,
                                            PreviewPlanExecutor executor,
                                            ActionPlanCodec codec,
                                            ChangeJournal journal) {
        this.projectRoleService = projectRoleService;
        this.projectManager = projectManager;
        this.userManager = userManager;
        this.groupManager = groupManager;
        this.guard = guard;
        this.lock = lock;
        this.plans = plans;
        this.executor = executor;
        this.codec = codec;
        this.journal = journal;
    }

    @Override
    public ProjectRolesResponse getProjectRoles(GetProjectRolesRequest request) {
        ApplicationUser actor = guard.requireAdministrator();
        ProjectRolesResponse validationError = validateReadRequest(request);
        if (validationError != null) return validationError;

        try {
            Project project = resolveProject(request.getProject().trim());
            if (project == null) {
                return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_UNKNOWN_PROJECT,
                        "No Jira project matches '" + request.getProject().trim() + "'.");
            }

            ApplicationUser targetUser = null;
            if (request.getUser() != null) {
                String username = request.getUser().trim();
                targetUser = userManager.getUserByName(username);
                if (targetUser == null) {
                    return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_UNKNOWN_USER,
                            "No Jira user has username '" + username + "'.");
                }
            } else if (request.getUserKey() != null) {
                String key = request.getUserKey().trim();
                targetUser = userManager.getUserByKey(key);
                if (targetUser == null) {
                    return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_UNKNOWN_USER,
                            "No Jira user has userKey '" + key + "'.");
                }
            }

            if (request.getRole() == null) {
                return readAllRoles(actor, project, targetUser);
            }
            return readSingleRole(actor, project, request.getRole().trim(), targetUser,
                    request.getStartAt(), request.getLimit());
        } catch (ServiceException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Could not read project roles for project {}", request.getProject(), e);
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_JIRA,
                    "Jira could not read project roles: " + safeMessage(e));
        }
    }

    @Override
    public SetProjectRoleActorsResponse setRoleActors(SetProjectRoleActorsRequest request) {
        ApplicationUser actor = guard.requireAdministrator();
        SetProjectRoleActorsResponse invalid = validateWriteRequest(request);
        if (invalid != null) return invalid;

        if (!Boolean.TRUE.equals(request.getDryRun())) {
            final String planId = request.getPlanId().trim();
            return journal.execute(OPERATION, actor.getKey(), () -> applyWithLock(planId, actor));
        }

        try {
            Prepared prepared = prepare(request, actor);
            if (!prepared.writable) return prepared.response;
            return executor.issue(OPERATION, actor.getKey(), request, prepared.fingerprint, prepared.response::withPlan);
        } catch (ServiceException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Could not preview project role actor changes for project {}", request.getProject(), e);
            return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_JIRA,
                    "Jira could not build the project role actors preview. Nothing was changed; retry preview.");
        }
    }

    private ProjectRolesResponse validateReadRequest(GetProjectRolesRequest request) {
        if (request == null || isBlank(request.getProject())) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION, "Provide a non-blank project key or numeric ID.");
        }
        if (request.getRole() != null && request.getRole().trim().isEmpty()) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION, "Argument 'role' must not be blank when provided.");
        }
        if (request.getUser() != null && request.getUserKey() != null) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION, "Specify either 'user' or 'userKey', not both.");
        }
        if (request.getUser() != null && request.getUser().trim().isEmpty()) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION, "Argument 'user' must not be blank when provided.");
        }
        if (request.getUserKey() != null && request.getUserKey().trim().isEmpty()) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION, "Argument 'userKey' must not be blank when provided.");
        }
        if (request.getRole() == null && (request.getStartAt() != null || request.getLimit() != null)) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION,
                    "Arguments 'startAt' and 'limit' are only allowed when 'role' is specified.");
        }
        if (request.getStartAt() != null && request.getStartAt() < 0) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION, "Argument 'startAt' must be >= 0.");
        }
        if (request.getLimit() != null && (request.getLimit() < 1 || request.getLimit() > MAX_LIMIT)) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_VALIDATION,
                    "Argument 'limit' must be between 1 and " + MAX_LIMIT + ".");
        }
        return null;
    }

    private ProjectRolesResponse readAllRoles(ApplicationUser actor, Project project, ApplicationUser targetUser) {
        SimpleErrorCollection rolesErrors = new SimpleErrorCollection();
        Collection<ProjectRole> rawRoles = projectRoleService.getProjectRoles(actor, rolesErrors);
        if (rolesErrors.hasAnyErrors() || rawRoles == null) {
            return ProjectRolesResponse.failed(ProjectRolesResponse.ERROR_JIRA, formatErrors("Could not list project roles.", rolesErrors));
        }

        List<ProjectRole> sortedRoles = new ArrayList<ProjectRole>(rawRoles);
        Collections.sort(sortedRoles, ROLE_BY_NAME);

        List<ProjectRoleSummary> summaries = new ArrayList<ProjectRoleSummary>(sortedRoles.size());
        for (ProjectRole role : sortedRoles) {
            ActorSnapshot snapshot = readRoleActors(actor, project, role);
            if (snapshot.errorCode != null) {
                return ProjectRolesResponse.failed(snapshot.errorCode, snapshot.errorMessage);
            }
            RoleMembershipView membership = targetUser == null ? null : computeMembership(targetUser, snapshot);
            summaries.add(new ProjectRoleSummary(
                    role.getId(),
                    role.getName(),
                    role.getDescription() == null ? "" : role.getDescription(),
                    snapshot.userKeys.size(),
                    snapshot.groupNames.size(),
                    membership
            ));
        }
        return ProjectRolesResponse.list(ProjectRef.of(project), summaries);
    }

    private ProjectRolesResponse readSingleRole(ApplicationUser actor, Project project, String roleInput,
                                                ApplicationUser targetUser, Integer startAtArg, Integer limitArg) {
        RoleResolution resolution = resolveRole(actor, roleInput, null);
        if (resolution.errorCode != null) {
            return ProjectRolesResponse.failed(resolution.errorCode, resolution.errorMessage);
        }

        ActorSnapshot snapshot = readRoleActors(actor, project, resolution.role);
        if (snapshot.errorCode != null) {
            return ProjectRolesResponse.failed(snapshot.errorCode, snapshot.errorMessage);
        }

        List<RoleActorView.UserActor> userViews = new ArrayList<RoleActorView.UserActor>(snapshot.userKeys.size());
        for (String userKey : snapshot.userKeys) {
            ApplicationUser user = userManager.getUserByKey(userKey);
            if (user != null) {
                userViews.add(RoleActorView.user(userKey, user.getUsername(), user.getDisplayName(),
                        Boolean.valueOf(user.isActive()), true));
            } else {
                userViews.add(RoleActorView.user(userKey, null, null, null, false));
            }
        }
        Collections.sort(userViews, USER_ACTOR_ORDER);

        List<RoleActorView.GroupActor> groupViews = new ArrayList<RoleActorView.GroupActor>(snapshot.groupNames.size());
        for (String groupName : snapshot.groupNames) {
            Group group = safeGetGroup(groupName);
            if (group != null) {
                groupViews.add(RoleActorView.group(groupName, true, safeGroupMemberCount(group)));
            } else {
                groupViews.add(RoleActorView.group(groupName, false, null));
            }
        }
        Collections.sort(groupViews, GROUP_ACTOR_ORDER);

        List<RoleActorView> allActors = new ArrayList<RoleActorView>(userViews.size() + groupViews.size());
        allActors.addAll(userViews);
        allActors.addAll(groupViews);

        int startAt = startAtArg == null ? 0 : startAtArg;
        int limit = limitArg == null ? DEFAULT_LIMIT : limitArg;
        int total = allActors.size();
        int from = Math.min(startAt, total);
        int to = Math.min(from + limit, total);
        List<RoleActorView> page = new ArrayList<RoleActorView>(allActors.subList(from, to));
        Integer nextStartAt = to < total ? Integer.valueOf(to) : null;

        RoleMembershipView membership = targetUser == null ? null : computeMembership(targetUser, snapshot);
        return new ProjectRoleActorsResponse(
                ProjectRef.of(project),
                ProjectRoleRef.of(resolution.role),
                page,
                total,
                startAt,
                limit,
                nextStartAt,
                membership
        );
    }

    private RoleMembershipView computeMembership(ApplicationUser targetUser, ActorSnapshot snapshot) {
        boolean direct = snapshot.userKeys.contains(targetUser.getKey());
        List<String> sortedGroups = new ArrayList<String>(snapshot.groupNames);
        Collections.sort(sortedGroups, String.CASE_INSENSITIVE_ORDER);

        List<String> viaGroups = new ArrayList<String>();
        List<String> unresolvedGroups = new ArrayList<String>();
        for (String groupName : sortedGroups) {
            try {
                if (groupManager.isUserInGroup(targetUser, groupName)) {
                    viaGroups.add(groupName);
                }
            } catch (RuntimeException e) {
                log.warn("Could not check group membership of user {} in group {}", targetUser.getKey(), groupName, e);
                unresolvedGroups.add(groupName);
            }
        }
        String effective;
        if (direct || !viaGroups.isEmpty()) {
            effective = RoleMembershipView.EFFECTIVE_YES;
        } else if (!unresolvedGroups.isEmpty()) {
            effective = RoleMembershipView.EFFECTIVE_UNKNOWN;
        } else {
            effective = RoleMembershipView.EFFECTIVE_NO;
        }
        return new RoleMembershipView(direct, viaGroups, unresolvedGroups, effective);
    }

    private SetProjectRoleActorsResponse validateWriteRequest(SetProjectRoleActorsRequest request) {
        if (request == null || request.getDryRun() == null) {
            return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                    "Send dryRun explicitly as true or false.");
        }
        if (Boolean.TRUE.equals(request.getDryRun())) {
            if (request.getPlanId() != null) {
                return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                        "Preview takes project and changes, not planId.");
            }
            if (isBlank(request.getProject())) {
                return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                        "Provide a non-blank project key or numeric ID.");
            }
            List<RoleActorChangeInput> changes = request.getChanges();
            if (changes == null || changes.isEmpty() || changes.size() > MAX_CHANGES) {
                return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                        "Provide between 1 and " + MAX_CHANGES + " change rows.");
            }
            for (int i = 0; i < changes.size(); i++) {
                RoleActorChangeInput row = changes.get(i);
                if (row == null) {
                    return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                            "Change row " + i + " must not be null.");
                }
                if (!ACTION_ADD.equals(row.getAction()) && !ACTION_REMOVE.equals(row.getAction())) {
                    return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                            "Change row " + i + ": action must be ADD or REMOVE.");
                }
                if (isBlank(row.getRole())) {
                    return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                            "Change row " + i + ": role must not be blank.");
                }
                int subjectFields = countNonNull(row.getSubject(), row.getUser(), row.getUserKey(), row.getGroup());
                if (subjectFields != 1) {
                    return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                            "Change row " + i + ": specify exactly one of subject, user, userKey, or group.");
                }
                String value = firstNonNull(row.getSubject(), row.getUser(), row.getUserKey(), row.getGroup());
                if (isBlank(value)) {
                    return SetProjectRoleActorsResponse.failed(true, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                            "Change row " + i + ": subject identifier must not be blank.");
                }
            }
            return null;
        }
        if (request.getProject() != null || request.getChanges() != null || isBlank(request.getPlanId())) {
            return SetProjectRoleActorsResponse.failed(false, SetProjectRoleActorsResponse.ERROR_VALIDATION,
                    "Apply takes only dryRun=false and the confirmed preview's planId.");
        }
        return null;
    }

    private SetProjectRoleActorsResponse applyWithLock(String planId, ApplicationUser actor) {
        try {
            ActionPlanStore.Plan peek = plans.find(OPERATION, actor.getKey(), planId);
            if (peek == null) return stale();
            SetProjectRoleActorsRequest savedRequest = codec.mode(peek.getRequest(), true, SetProjectRoleActorsRequest.class);
            String what = resolveLockLabel(savedRequest.getProject());
            final AtomicReference<SetProjectRoleActorsResponse> forbiddenRef = new AtomicReference<SetProjectRoleActorsResponse>();
            SetProjectRoleActorsResponse applied = lock.run(LOCK_NAME, what, () -> executor.apply(
                    OPERATION,
                    actor.getKey(),
                    planId,
                    SetProjectRoleActorsRequest.class,
                    ProjectRoleMembershipServiceImpl::stale,
                    req -> {
                        Prepared p = prepare(req, actor);
                        if (SetProjectRoleActorsResponse.ERROR_FORBIDDEN.equals(p.response.getErrorCode())) {
                            forbiddenRef.set(p.response);
                        }
                        return p;
                    },
                    p -> p.writable,
                    p -> p.fingerprint,
                    p -> write(p, actor)
            ));
            if (forbiddenRef.get() != null) {
                return SetProjectRoleActorsResponse.failed(false, SetProjectRoleActorsResponse.ERROR_FORBIDDEN,
                        forbiddenRef.get().getMessage());
            }
            return applied;
        } catch (ServiceException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Project role actor apply failed before write for plan {}", planId, e);
            return SetProjectRoleActorsResponse.failed(false, SetProjectRoleActorsResponse.ERROR_JIRA,
                    "Jira failed before applying project role actor changes: " + safeMessage(e));
        }
    }

    private String resolveLockLabel(String projectArg) {
        if (isBlank(projectArg)) return "project role actors";
        Project resolved = resolveProject(projectArg.trim());
        return resolved != null ? resolved.getKey() : projectArg.trim();
    }

    private Prepared prepare(SetProjectRoleActorsRequest request, ApplicationUser actor) {
        Project project = resolveProject(request.getProject().trim());
        if (project == null) {
            return Prepared.notWritable(SetProjectRoleActorsResponse.failed(true,
                    SetProjectRoleActorsResponse.ERROR_UNKNOWN_PROJECT,
                    "No Jira project matches '" + request.getProject().trim() + "'."));
        }

        boolean permitted = projectRoleService.hasProjectRolePermission(actor, project);
        if (!permitted) {
            return Prepared.notWritable(SetProjectRoleActorsResponse.failed(true,
                    SetProjectRoleActorsResponse.ERROR_FORBIDDEN,
                    "Caller does not have project role management permission for project " + project.getKey() + "."));
        }

        SimpleErrorCollection rolesErrors = new SimpleErrorCollection();
        Collection<ProjectRole> allRoles = projectRoleService.getProjectRoles(actor, rolesErrors);
        if (rolesErrors.hasAnyErrors() || allRoles == null) {
            return Prepared.notWritable(SetProjectRoleActorsResponse.failed(true,
                    SetProjectRoleActorsResponse.ERROR_JIRA,
                    formatErrors("Could not list project roles.", rolesErrors)));
        }

        Map<Long, ProjectRole> affectedRoles = new LinkedHashMap<Long, ProjectRole>();
        Map<Long, ActorSnapshot> snapshotsByRole = new LinkedHashMap<Long, ActorSnapshot>();
        List<PlannedRow> plannedRows = new ArrayList<PlannedRow>(request.getChanges().size());
        List<RoleActorWarning> warnings = new ArrayList<RoleActorWarning>();

        // Resolve each row independently
        for (int i = 0; i < request.getChanges().size(); i++) {
            RoleActorChangeInput input = request.getChanges().get(i);
            RoleResolution roleRes = resolveRole(actor, input.getRole().trim(), allRoles);
            if (roleRes.errorCode != null) {
                plannedRows.add(PlannedRow.error(i, input.getAction(), null, roleRes.errorCode, roleRes.errorMessage, null));
                continue;
            }
            ProjectRole role = roleRes.role;
            affectedRoles.put(role.getId(), role);
            ActorSnapshot snapshot = snapshotsByRole.get(role.getId());
            if (snapshot == null) {
                snapshot = readRoleActors(actor, project, role);
                if (snapshot.errorCode != null) {
                    return Prepared.notWritable(SetProjectRoleActorsResponse.failed(true,
                            snapshot.errorCode, snapshot.errorMessage));
                }
                snapshotsByRole.put(role.getId(), snapshot);
            }

            PlannedRow resolved = resolveSubjectRow(i, input, role, snapshot, warnings);
            plannedRows.add(resolved);
        }

        // Detect conflicts (ADD + REMOVE for same role+subject) and duplicates (same action for same role+subject)
        Map<String, List<PlannedRow>> byTargetKey = new LinkedHashMap<String, List<PlannedRow>>();
        for (PlannedRow row : plannedRows) {
            if (row.errorCode != null) continue;
            String key = row.role.getId() + ":" + row.subjectType + ":" + row.parameter;
            List<PlannedRow> group = byTargetKey.get(key);
            if (group == null) {
                group = new ArrayList<PlannedRow>();
                byTargetKey.put(key, group);
            }
            group.add(row);
        }
        for (List<PlannedRow> sameTarget : byTargetKey.values()) {
            if (sameTarget.size() <= 1) continue;
            boolean hasAdd = false;
            boolean hasRemove = false;
            for (PlannedRow r : sameTarget) {
                if (ACTION_ADD.equals(r.action)) hasAdd = true;
                if (ACTION_REMOVE.equals(r.action)) hasRemove = true;
            }
            if (hasAdd && hasRemove) {
                for (PlannedRow r : sameTarget) {
                    r.errorCode = SetProjectRoleActorsResponse.ROW_ERROR_CONFLICTING_CHANGES;
                    r.errorMessage = "Conflicting ADD and REMOVE changes for the same role and subject.";
                }
            } else {
                for (int k = 1; k < sameTarget.size(); k++) {
                    PlannedRow r = sameTarget.get(k);
                    r.errorCode = SetProjectRoleActorsResponse.ROW_ERROR_DUPLICATE_CHANGE;
                    r.errorMessage = "Duplicate change row for the same action, role, and subject.";
                }
            }
        }

        boolean anyRowFailed = false;
        for (PlannedRow row : plannedRows) {
            if (row.errorCode != null) {
                anyRowFailed = true;
                break;
            }
        }

        if (anyRowFailed) {
            List<RoleActorChangeRow> rowViews = new ArrayList<RoleActorChangeRow>(plannedRows.size());
            for (PlannedRow row : plannedRows) {
                rowViews.add(toPreviewRowView(row, snapshotsByRole));
            }
            return Prepared.notWritable(SetProjectRoleActorsResponse.failedRows(
                    ProjectRef.of(project),
                    rowViews,
                    warnings,
                    "One or more rows have validation or resolution errors. No plan was issued and nothing was changed."));
        }

        // Compute before/after, projected role state, and warnings
        Map<Long, Set<String>> projectedUsers = new LinkedHashMap<Long, Set<String>>();
        Map<Long, Set<String>> projectedGroups = new LinkedHashMap<Long, Set<String>>();
        for (Map.Entry<Long, ActorSnapshot> e : snapshotsByRole.entrySet()) {
            projectedUsers.put(e.getKey(), new LinkedHashSet<String>(e.getValue().userKeys));
            projectedGroups.put(e.getKey(), new LinkedHashSet<String>(e.getValue().groupNames));
        }

        boolean anyChange = false;
        for (PlannedRow row : plannedRows) {
            ActorSnapshot snapshot = snapshotsByRole.get(row.role.getId());
            boolean presentBefore = TYPE_USER.equals(row.subjectType)
                    ? snapshot.userKeys.contains(row.parameter)
                    : snapshot.groupNames.contains(row.parameter);
            row.before = presentBefore ? STATE_PRESENT : STATE_ABSENT;
            if (ACTION_ADD.equals(row.action)) {
                row.after = STATE_PRESENT;
                row.previewStatus = presentBefore ? STATUS_ALREADY_PRESENT : STATUS_WOULD_ADD;
                if (!presentBefore) {
                    anyChange = true;
                    if (TYPE_USER.equals(row.subjectType)) {
                        projectedUsers.get(row.role.getId()).add(row.parameter);
                    } else {
                        projectedGroups.get(row.role.getId()).add(row.parameter);
                    }
                }
            } else {
                row.after = STATE_ABSENT;
                row.previewStatus = presentBefore ? STATUS_WOULD_REMOVE : STATUS_ALREADY_ABSENT;
                if (presentBefore) {
                    anyChange = true;
                    if (TYPE_USER.equals(row.subjectType)) {
                        projectedUsers.get(row.role.getId()).remove(row.parameter);
                    } else {
                        projectedGroups.get(row.role.getId()).remove(row.parameter);
                    }
                }
            }
        }

        // Compute behavioral warnings after projected post-batch state is known
        for (PlannedRow row : plannedRows) {
            if (STATUS_WOULD_ADD.equals(row.previewStatus) && TYPE_GROUP.equals(row.subjectType)) {
                Group group = safeGetGroup(row.parameter);
                Integer count = group == null ? null : safeGroupMemberCount(group);
                warnings.add(RoleActorWarning.groupGrant(
                        row.index,
                        "Granting role '" + row.role.getName() + "' to group '" + row.parameter
                                + "' grants access to all members of that group.",
                        count));
            }
            if (STATUS_WOULD_REMOVE.equals(row.previewStatus) && TYPE_GROUP.equals(row.subjectType)) {
                warnings.add(RoleActorWarning.of(
                        CODE_GROUP_REMOVAL_SCOPE,
                        row.index,
                        "Removing group '" + row.parameter + "' from role '" + row.role.getName()
                                + "' does not change group membership or direct user role assignments."));
            }
            if (STATUS_WOULD_REMOVE.equals(row.previewStatus) && TYPE_USER.equals(row.subjectType) && row.resolvedUser != null) {
                List<String> remainingGroups = new ArrayList<String>(projectedGroups.get(row.role.getId()));
                Collections.sort(remainingGroups, String.CASE_INSENSITIVE_ORDER);
                List<String> retainedGroups = new ArrayList<String>();
                List<String> unresolvedGroups = new ArrayList<String>();
                for (String groupName : remainingGroups) {
                    try {
                        if (groupManager.isUserInGroup(row.resolvedUser, groupName)) {
                            retainedGroups.add(groupName);
                        }
                    } catch (RuntimeException e) {
                        log.warn("Could not check group retention for user {} in group {}", row.parameter, groupName, e);
                        unresolvedGroups.add(groupName);
                    }
                }
                if (!retainedGroups.isEmpty()) {
                    warnings.add(RoleActorWarning.withGroups(
                            CODE_ACCESS_RETAINED_VIA_GROUP,
                            row.index,
                            "User '" + row.username + "' will still have role '" + row.role.getName()
                                    + "' through group membership.",
                            retainedGroups));
                }
                if (!unresolvedGroups.isEmpty()) {
                    warnings.add(RoleActorWarning.withGroups(
                            CODE_ACCESS_RETENTION_UNKNOWN,
                            row.index,
                            "Could not verify whether user '" + row.username + "' retains access via remaining group(s).",
                            unresolvedGroups));
                }
            }
            if (affectsInitiator(actor, row)) {
                warnings.add(RoleActorWarning.of(
                        CODE_AFFECTS_INITIATOR,
                        row.index,
                        "This change affects the current initiator's own role membership."));
            }
        }

        List<RoleActorChangeRow> rowViews = new ArrayList<RoleActorChangeRow>(plannedRows.size());
        for (PlannedRow row : plannedRows) {
            rowViews.add(toPreviewRowView(row, snapshotsByRole));
        }

        List<ProjectRole> sortedAffected = new ArrayList<ProjectRole>(affectedRoles.values());
        Collections.sort(sortedAffected, ROLE_BY_NAME);
        List<AffectedRoleSummary> roleSummaries = new ArrayList<AffectedRoleSummary>(sortedAffected.size());
        for (ProjectRole role : sortedAffected) {
            ActorSnapshot beforeSnap = snapshotsByRole.get(role.getId());
            roleSummaries.add(new AffectedRoleSummary(
                    role.getId(),
                    role.getName(),
                    beforeSnap.userKeys.size(),
                    Integer.valueOf(projectedUsers.get(role.getId()).size()),
                    beforeSnap.groupNames.size(),
                    Integer.valueOf(projectedGroups.get(role.getId()).size())
            ));
        }

        if (!anyChange) {
            SetProjectRoleActorsResponse noChange = new SetProjectRoleActorsResponse(
                    true, SetProjectRoleActorsResponse.STATUS_NO_CHANGE, null,
                    "All requested role actor assignments are already in the target state. No changes required.",
                    null, null, ProjectRef.of(project), rowViews, roleSummaries, warnings);
            return Prepared.notWritable(noChange);
        }

        String fingerprint = buildFingerprint(project, sortedAffected, snapshotsByRole, plannedRows, permitted);
        SetProjectRoleActorsResponse previewResponse = new SetProjectRoleActorsResponse(
                true, SetProjectRoleActorsResponse.STATUS_WOULD_CHANGE, null,
                "Preview ready. Batch execution is not atomic: rows are applied one by one through Jira APIs.",
                null, null, ProjectRef.of(project), rowViews, roleSummaries, warnings);
        return new Prepared(true, previewResponse, fingerprint, project, sortedAffected, snapshotsByRole, plannedRows);
    }

    private PlannedRow resolveSubjectRow(int index, RoleActorChangeInput input, ProjectRole role,
                                         ActorSnapshot snapshot, List<RoleActorWarning> warnings) {
        String action = input.getAction();
        if (input.getUser() != null) {
            String username = input.getUser().trim();
            ApplicationUser u = userManager.getUserByName(username);
            ApplicationUser otherByKey = userManager.getUserByKey(username);
            boolean otherUserCollision = otherByKey != null && (u == null || !otherByKey.getKey().equals(u.getKey()));
            boolean groupCollision = safeGetGroup(username) != null || (u != null && safeGetGroup(u.getKey()) != null);
            if (groupCollision || otherUserCollision) {
                warnings.add(RoleActorWarning.of(CODE_SAME_NAME_OTHER_TYPE, index,
                        "Identifier '" + username + "' also matches another Jira group or userKey; explicit user selector was used."));
            }
            if (u == null) {
                return PlannedRow.error(index, action, role, SetProjectRoleActorsResponse.ROW_ERROR_UNKNOWN_SUBJECT,
                        "No Jira user has username '" + username + "'.", null);
            }
            return finalizeUserRow(index, action, role, u.getKey(), u, true);
        }

        if (input.getUserKey() != null) {
            String key = input.getUserKey().trim();
            ApplicationUser u = userManager.getUserByKey(key);
            ApplicationUser otherByName = userManager.getUserByName(key);
            boolean otherUserCollision = otherByName != null && (u == null || !otherByName.getKey().equals(u.getKey()));
            boolean groupCollision = safeGetGroup(key) != null || (u != null && safeGetGroup(u.getUsername()) != null);
            if (groupCollision || otherUserCollision) {
                warnings.add(RoleActorWarning.of(CODE_SAME_NAME_OTHER_TYPE, index,
                        "Identifier '" + key + "' also matches another Jira group or username; explicit userKey selector was used."));
            }
            if (u != null) {
                return finalizeUserRow(index, action, role, u.getKey(), u, true);
            }
            if (ACTION_REMOVE.equals(action) && snapshot.userKeys.contains(key)) {
                warnings.add(RoleActorWarning.of(CODE_STALE_ASSIGNMENT, index,
                        "User key '" + key + "' no longer exists in the directory; removing stale role assignment."));
                return finalizeUserRow(index, action, role, key, null, false);
            }
            return PlannedRow.error(index, action, role, SetProjectRoleActorsResponse.ROW_ERROR_UNKNOWN_SUBJECT,
                    "No Jira user has userKey '" + key + "'.", null);
        }

        if (input.getGroup() != null) {
            String groupName = input.getGroup().trim();
            Group g = safeGetGroup(groupName);
            if (userManager.getUserByName(groupName) != null || userManager.getUserByKey(groupName) != null) {
                warnings.add(RoleActorWarning.of(CODE_SAME_NAME_OTHER_TYPE, index,
                        "A Jira user also exists with identifier '" + groupName + "'; explicit group selector was used."));
            }
            if (g != null) {
                return PlannedRow.group(index, action, role, g.getName(), true);
            }
            if (ACTION_REMOVE.equals(action) && snapshot.groupNames.contains(groupName)) {
                warnings.add(RoleActorWarning.of(CODE_STALE_ASSIGNMENT, index,
                        "Group '" + groupName + "' no longer exists in the directory; removing stale role assignment."));
                return PlannedRow.group(index, action, role, groupName, false);
            }
            return PlannedRow.error(index, action, role, SetProjectRoleActorsResponse.ROW_ERROR_UNKNOWN_SUBJECT,
                    "No Jira group is named '" + groupName + "'.", null);
        }

        // Free-form subject: check username, userKey, and group simultaneously
        String typed = input.getSubject().trim();
        ApplicationUser byName = userManager.getUserByName(typed);
        ApplicationUser byKey = userManager.getUserByKey(typed);
        Group byGroup = safeGetGroup(typed);

        List<SubjectCandidate> candidates = new ArrayList<SubjectCandidate>();
        Map<String, ApplicationUser> matchedUsersByKey = new LinkedHashMap<String, ApplicationUser>();
        boolean staleUserCandidate = false;
        boolean staleGroupCandidate = false;

        if (byName != null) {
            matchedUsersByKey.put(byName.getKey(), byName);
        }
        if (byKey != null && !matchedUsersByKey.containsKey(byKey.getKey())) {
            matchedUsersByKey.put(byKey.getKey(), byKey);
        }
        for (ApplicationUser u : matchedUsersByKey.values()) {
            candidates.add(SubjectCandidate.user(u.getKey(), u.getUsername()));
        }
        if (ACTION_REMOVE.equals(action) && !matchedUsersByKey.containsKey(typed) && snapshot.userKeys.contains(typed)) {
            staleUserCandidate = true;
            candidates.add(SubjectCandidate.user(typed, null));
        }
        if (byGroup != null) {
            candidates.add(SubjectCandidate.group(byGroup.getName()));
        } else if (ACTION_REMOVE.equals(action) && snapshot.groupNames.contains(typed)) {
            staleGroupCandidate = true;
            candidates.add(SubjectCandidate.group(typed));
        }

        if (candidates.isEmpty()) {
            return PlannedRow.error(index, action, role, SetProjectRoleActorsResponse.ROW_ERROR_UNKNOWN_SUBJECT,
                    "No Jira user or group matches '" + typed + "'.", null);
        }
        if (candidates.size() > 1) {
            return PlannedRow.error(index, action, role, SetProjectRoleActorsResponse.ROW_ERROR_AMBIGUOUS_SUBJECT,
                    "Subject '" + typed + "' matches multiple Jira users/groups; specify userKey or group explicitly.",
                    candidates);
        }

        SubjectCandidate sole = candidates.get(0);
        if (TYPE_USER.equals(sole.getSubjectType())) {
            if (staleUserCandidate) {
                warnings.add(RoleActorWarning.of(CODE_STALE_ASSIGNMENT, index,
                        "User key '" + typed + "' no longer exists in the directory; removing stale role assignment."));
                return finalizeUserRow(index, action, role, typed, null, false);
            }
            ApplicationUser u = matchedUsersByKey.get(sole.getUserKey());
            return finalizeUserRow(index, action, role, u.getKey(), u, true);
        }
        if (staleGroupCandidate) {
            warnings.add(RoleActorWarning.of(CODE_STALE_ASSIGNMENT, index,
                    "Group '" + typed + "' no longer exists in the directory; removing stale role assignment."));
            return PlannedRow.group(index, action, role, typed, false);
        }
        return PlannedRow.group(index, action, role, sole.getGroup(), true);
    }

    private PlannedRow finalizeUserRow(int index, String action, ProjectRole role, String userKey,
                                       ApplicationUser user, boolean exists) {
        if (ACTION_ADD.equals(action) && user != null && !user.isActive()) {
            PlannedRow failed = PlannedRow.user(index, action, role, userKey, user, exists);
            failed.errorCode = SetProjectRoleActorsResponse.ROW_ERROR_INACTIVE_USER;
            failed.errorMessage = "Cannot grant a project role to inactive user '" + user.getUsername() + "'.";
            return failed;
        }
        return PlannedRow.user(index, action, role, userKey, user, exists);
    }

    private boolean affectsInitiator(ApplicationUser actor, PlannedRow row) {
        if (actor == null) return false;
        if (TYPE_USER.equals(row.subjectType)) {
            return actor.getKey() != null && actor.getKey().equals(row.parameter);
        }
        if (TYPE_GROUP.equals(row.subjectType)) {
            try {
                return groupManager.isUserInGroup(actor, row.parameter);
            } catch (RuntimeException e) {
                log.warn("Could not check whether initiator {} belongs to group {}", actor.getKey(), row.parameter, e);
                return false;
            }
        }
        return false;
    }

    private SetProjectRoleActorsResponse write(Prepared current, ApplicationUser actor) {
        List<RowOutcome> outcomes = new ArrayList<RowOutcome>(current.rows.size());
        boolean unknownOccurred = false;

        for (PlannedRow row : current.rows) {
            if (STATUS_ALREADY_PRESENT.equals(row.previewStatus) || STATUS_ALREADY_ABSENT.equals(row.previewStatus)) {
                outcomes.add(new RowOutcome(row, row.previewStatus, null));
                continue;
            }
            if (unknownOccurred) {
                outcomes.add(new RowOutcome(row, STATUS_NOT_ATTEMPTED,
                        "Skipped because a previous row ended with an unknown exception."));
                continue;
            }

            SimpleErrorCollection errors = new SimpleErrorCollection();
            String actorType = TYPE_USER.equals(row.subjectType)
                    ? ProjectRoleActor.USER_ROLE_ACTOR_TYPE
                    : ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE;
            Collection<String> singleActor = Collections.singletonList(row.parameter);

            try {
                if (ACTION_ADD.equals(row.action)) {
                    projectRoleService.addActorsToProjectRole(actor, singleActor, row.role, current.project, actorType, errors);
                } else {
                    projectRoleService.removeActorsFromProjectRole(actor, singleActor, row.role, current.project, actorType, errors);
                }
                if (errors.hasAnyErrors()) {
                    outcomes.add(new RowOutcome(row, STATUS_FAILED, formatErrors("Jira rejected role actor change.", errors)));
                } else {
                    outcomes.add(new RowOutcome(row, ACTION_ADD.equals(row.action) ? STATUS_ADDED : STATUS_REMOVED, null));
                }
            } catch (RuntimeException e) {
                log.error("Exception applying project role actor row {} ({} {} {})",
                        row.index, row.action, row.role.getName(), row.parameter, e);
                unknownOccurred = true;
                outcomes.add(new RowOutcome(row, STATUS_UNKNOWN, "Jira threw an exception: " + safeMessage(e)));
            }
        }

        // Re-read every affected role to confirm actual Jira state
        Map<Long, ActorSnapshot> refreshedByRole = new LinkedHashMap<Long, ActorSnapshot>();
        for (ProjectRole role : current.affectedRoles) {
            try {
                ActorSnapshot snap = readRoleActors(actor, current.project, role);
                if (snap.errorCode == null) {
                    refreshedByRole.put(role.getId(), snap);
                } else {
                    refreshedByRole.put(role.getId(), null);
                }
            } catch (RuntimeException e) {
                log.error("Could not re-read project role {} after apply", role.getId(), e);
                refreshedByRole.put(role.getId(), null);
            }
        }

        List<RoleActorChangeRow> finalRows = new ArrayList<RoleActorChangeRow>(outcomes.size());
        int writtenCount = 0;
        int failedOrNotAttemptedCount = 0;
        int unknownCount = 0;

        for (RowOutcome outcome : outcomes) {
            PlannedRow row = outcome.row;
            ActorSnapshot refreshed = refreshedByRole.get(row.role.getId());
            Boolean actuallyPresent = null;
            if (refreshed != null) {
                actuallyPresent = Boolean.valueOf(TYPE_USER.equals(row.subjectType)
                        ? refreshed.userKeys.contains(row.parameter)
                        : refreshed.groupNames.contains(row.parameter));
            }
            boolean targetPresent = ACTION_ADD.equals(row.action);
            boolean confirmed = actuallyPresent != null && actuallyPresent.booleanValue() == targetPresent;

            String finalStatus = outcome.interimStatus;
            String message = outcome.message;
            if (STATUS_FAILED.equals(finalStatus) && confirmed) {
                finalStatus = targetPresent ? STATUS_ALREADY_PRESENT : STATUS_ALREADY_ABSENT;
            } else if ((STATUS_ADDED.equals(finalStatus) || STATUS_REMOVED.equals(finalStatus)) && !confirmed) {
                if (actuallyPresent == null) {
                    finalStatus = STATUS_UNKNOWN;
                    message = "Write returned without error, but re-reading the role failed to confirm state.";
                } else {
                    finalStatus = STATUS_FAILED;
                    message = "Write returned without error, but re-reading the role did not reflect the expected state.";
                }
            }

            if (STATUS_ADDED.equals(finalStatus) || STATUS_REMOVED.equals(finalStatus)) {
                writtenCount++;
            } else if (STATUS_UNKNOWN.equals(finalStatus)) {
                unknownCount++;
            } else if (STATUS_FAILED.equals(finalStatus) || STATUS_NOT_ATTEMPTED.equals(finalStatus)) {
                failedOrNotAttemptedCount++;
            }

            finalRows.add(new RoleActorChangeRow(
                    row.index,
                    row.action,
                    ProjectRoleRef.shortOf(row.role),
                    row.subjectType,
                    TYPE_USER.equals(row.subjectType) ? row.parameter : null,
                    TYPE_USER.equals(row.subjectType) ? row.username : null,
                    TYPE_USER.equals(row.subjectType) ? row.displayName : null,
                    TYPE_GROUP.equals(row.subjectType) ? row.parameter : null,
                    row.before,
                    row.after,
                    finalStatus,
                    Boolean.valueOf(confirmed),
                    null,
                    message,
                    null
            ));
        }

        List<AffectedRoleSummary> roleSummaries = new ArrayList<AffectedRoleSummary>(current.affectedRoles.size());
        for (ProjectRole role : current.affectedRoles) {
            ActorSnapshot beforeSnap = current.beforeSnapshots.get(role.getId());
            ActorSnapshot afterSnap = refreshedByRole.get(role.getId());
            roleSummaries.add(new AffectedRoleSummary(
                    role.getId(),
                    role.getName(),
                    beforeSnap.userKeys.size(),
                    afterSnap == null ? null : Integer.valueOf(afterSnap.userKeys.size()),
                    beforeSnap.groupNames.size(),
                    afterSnap == null ? null : Integer.valueOf(afterSnap.groupNames.size())
            ));
        }

        String overallStatus;
        String overallMessage;
        if (failedOrNotAttemptedCount == 0 && unknownCount == 0) {
            overallStatus = SetProjectRoleActorsResponse.STATUS_CHANGED;
            overallMessage = "All requested project role actor changes were applied and confirmed.";
        } else if (writtenCount > 0) {
            overallStatus = SetProjectRoleActorsResponse.STATUS_PARTIALLY_CHANGED;
            overallMessage = "Some project role actor changes were applied, while others failed or were not confirmed. Inspect per-row statuses.";
        } else if (unknownCount > 0) {
            overallStatus = SetProjectRoleActorsResponse.STATUS_UNKNOWN;
            overallMessage = "No row was confirmed written, and at least one row ended in an unknown state. Re-read the project roles before retrying.";
        } else {
            overallStatus = SetProjectRoleActorsResponse.STATUS_FAILED;
            overallMessage = "None of the requested project role actor changes were applied. Inspect per-row errors.";
        }

        return new SetProjectRoleActorsResponse(
                false,
                overallStatus,
                null,
                overallMessage,
                null,
                null,
                ProjectRef.of(current.project),
                finalRows,
                roleSummaries,
                null
        );
    }

    private String buildFingerprint(Project project, List<ProjectRole> sortedRoles,
                                    Map<Long, ActorSnapshot> snapshotsByRole,
                                    List<PlannedRow> rows, boolean hasPermission) {
        Map<String, Object> state = new LinkedHashMap<String, Object>();
        state.put("projectId", project.getId());
        state.put("hasProjectRolePermission", Boolean.valueOf(hasPermission));

        Map<String, List<String>> roleActorTokens = new TreeMap<String, List<String>>();
        for (ProjectRole role : sortedRoles) {
            ActorSnapshot snap = snapshotsByRole.get(role.getId());
            roleActorTokens.put(String.valueOf(role.getId()), new ArrayList<String>(snap.rawTokens));
        }
        state.put("roleActors", roleActorTokens);

        List<Map<String, Object>> rowStates = new ArrayList<Map<String, Object>>(rows.size());
        for (PlannedRow row : rows) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("index", Integer.valueOf(row.index));
            item.put("action", row.action);
            item.put("roleId", row.role.getId());
            item.put("subjectType", row.subjectType);
            item.put("parameter", row.parameter);
            item.put("exists", Boolean.valueOf(row.exists));
            item.put("active", row.active);
            rowStates.add(item);
        }
        state.put("rows", rowStates);
        return codec.fingerprint(state);
    }

    private RoleActorChangeRow toPreviewRowView(PlannedRow row, Map<Long, ActorSnapshot> snapshotsByRole) {
        if (row.errorCode != null) {
            return new RoleActorChangeRow(
                    row.index,
                    row.action,
                    row.role == null ? null : ProjectRoleRef.shortOf(row.role),
                    row.subjectType,
                    TYPE_USER.equals(row.subjectType) ? row.parameter : null,
                    TYPE_USER.equals(row.subjectType) ? row.username : null,
                    TYPE_USER.equals(row.subjectType) ? row.displayName : null,
                    TYPE_GROUP.equals(row.subjectType) ? row.parameter : null,
                    null,
                    null,
                    STATUS_FAILED,
                    null,
                    row.errorCode,
                    row.errorMessage,
                    row.candidates
            );
        }
        String before = row.before;
        String after = row.after;
        String status = row.previewStatus;
        if (status == null && row.role != null && snapshotsByRole.containsKey(row.role.getId())) {
            ActorSnapshot snap = snapshotsByRole.get(row.role.getId());
            boolean present = TYPE_USER.equals(row.subjectType)
                    ? snap.userKeys.contains(row.parameter)
                    : snap.groupNames.contains(row.parameter);
            before = present ? STATE_PRESENT : STATE_ABSENT;
            after = ACTION_ADD.equals(row.action) ? STATE_PRESENT : STATE_ABSENT;
            status = ACTION_ADD.equals(row.action)
                    ? (present ? STATUS_ALREADY_PRESENT : STATUS_WOULD_ADD)
                    : (present ? STATUS_WOULD_REMOVE : STATUS_ALREADY_ABSENT);
        }
        return new RoleActorChangeRow(
                row.index,
                row.action,
                ProjectRoleRef.shortOf(row.role),
                row.subjectType,
                TYPE_USER.equals(row.subjectType) ? row.parameter : null,
                TYPE_USER.equals(row.subjectType) ? row.username : null,
                TYPE_USER.equals(row.subjectType) ? row.displayName : null,
                TYPE_GROUP.equals(row.subjectType) ? row.parameter : null,
                before,
                after,
                status,
                null,
                null,
                null,
                null
        );
    }

    private Project resolveProject(String keyOrId) {
        if (keyOrId.matches("[0-9]+")) {
            try {
                Project byId = projectManager.getProjectObj(Long.valueOf(keyOrId));
                if (byId != null) return byId;
            } catch (NumberFormatException ignored) {
                // fall through to key lookup
            }
        }
        return projectManager.getProjectByCurrentKeyIgnoreCase(keyOrId);
    }

    private RoleResolution resolveRole(ApplicationUser actor, String typed, Collection<ProjectRole> preloadedRoles) {
        if (typed.matches("[0-9]+")) {
            ProjectRole byId = null;
            try {
                SimpleErrorCollection errors = new SimpleErrorCollection();
                byId = projectRoleService.getProjectRole(actor, Long.valueOf(typed), errors);
            } catch (NumberFormatException ignored) {
                byId = null;
            }
            if (byId == null) {
                return RoleResolution.error(SetProjectRoleActorsResponse.ROW_ERROR_UNKNOWN_ROLE, "No project role has ID " + typed + ".");
            }
            return RoleResolution.found(byId);
        }
        Collection<ProjectRole> catalog = preloadedRoles;
        if (catalog == null) {
            SimpleErrorCollection errors = new SimpleErrorCollection();
            catalog = projectRoleService.getProjectRoles(actor, errors);
            if (errors.hasAnyErrors() || catalog == null) {
                return RoleResolution.error(ProjectRolesResponse.ERROR_JIRA, formatErrors("Could not list project roles.", errors));
            }
        }
        List<ProjectRole> matches = new ArrayList<ProjectRole>();
        for (ProjectRole role : catalog) {
            if (typed.equals(role.getName())) {
                matches.add(role);
            }
        }
        if (matches.isEmpty()) {
            return RoleResolution.error(SetProjectRoleActorsResponse.ROW_ERROR_UNKNOWN_ROLE, "No project role is named '" + typed + "'.");
        }
        if (matches.size() > 1) {
            return RoleResolution.error(SetProjectRoleActorsResponse.ROW_ERROR_AMBIGUOUS_ROLE,
                    "Several project roles have name '" + typed + "'; specify a numeric role ID.");
        }
        return RoleResolution.found(matches.get(0));
    }

    private ActorSnapshot readRoleActors(ApplicationUser actor, Project project, ProjectRole role) {
        SimpleErrorCollection errors = new SimpleErrorCollection();
        ProjectRoleActors actors = projectRoleService.getProjectRoleActors(actor, role, project, errors);
        if (errors.hasAnyErrors() || actors == null) {
            if (!projectRoleService.hasProjectRolePermission(actor, project)) {
                return ActorSnapshot.error(ProjectRolesResponse.ERROR_FORBIDDEN,
                        formatErrors("Caller lacks permission to read project role actors.", errors));
            }
            return ActorSnapshot.error(ProjectRolesResponse.ERROR_JIRA,
                    formatErrors("Could not read actors of project role '" + role.getName() + "'.", errors));
        }
        Set<String> userKeys = new LinkedHashSet<String>();
        Set<String> groupNames = new LinkedHashSet<String>();
        Set<String> rawTokens = new TreeSet<String>();
        Set<RoleActor> roleActors = actors.getRoleActors();
        if (roleActors != null) {
            for (RoleActor ra : roleActors) {
                if (ra == null || ra.getType() == null || ra.getParameter() == null) continue;
                rawTokens.add(ra.getType() + ":" + ra.getParameter());
                if (ProjectRoleActor.USER_ROLE_ACTOR_TYPE.equals(ra.getType())) {
                    userKeys.add(ra.getParameter());
                } else if (ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE.equals(ra.getType())) {
                    groupNames.add(ra.getParameter());
                }
            }
        }
        return new ActorSnapshot(userKeys, groupNames, rawTokens, null, null);
    }

    private Group safeGetGroup(String name) {
        try {
            return groupManager.getGroup(name);
        } catch (RuntimeException e) {
            log.warn("Could not look up group '{}'", name, e);
            return null;
        }
    }

    private Integer safeGroupMemberCount(Group group) {
        try {
            return Integer.valueOf(groupManager.getUsersInGroupCount(group));
        } catch (RuntimeException e) {
            log.warn("Could not read member count for group '{}'", group.getName(), e);
            return null;
        }
    }

    private static SetProjectRoleActorsResponse stale() {
        return SetProjectRoleActorsResponse.failed(false, SetProjectRoleActorsResponse.ERROR_PREVIEW_STALE,
                "Preview is missing, expired, consumed, belongs to another administrator, or project role/subject state changed. "
                        + "Build a fresh preview and obtain confirmation.");
    }

    private static String formatErrors(String fallback, ErrorCollection errors) {
        if (errors == null) return fallback;
        List<String> parts = new ArrayList<String>();
        if (errors.getErrorMessages() != null) {
            for (String msg : errors.getErrorMessages()) {
                if (msg != null && !msg.trim().isEmpty()) parts.add(msg.trim());
            }
        }
        if (errors.getErrors() != null) {
            for (Map.Entry<String, String> entry : errors.getErrors().entrySet()) {
                if (entry.getValue() != null && !entry.getValue().trim().isEmpty()) {
                    parts.add(entry.getKey() + ": " + entry.getValue().trim());
                }
            }
        }
        return parts.isEmpty() ? fallback : String.join("; ", parts);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String safeMessage(Throwable e) {
        return e.getMessage() == null || e.getMessage().trim().isEmpty()
                ? e.getClass().getSimpleName() : e.getMessage().trim();
    }

    private static int countNonNull(Object... values) {
        int count = 0;
        for (Object v : values) {
            if (v != null) count++;
        }
        return count;
    }

    private static String firstNonNull(String... values) {
        for (String v : values) {
            if (v != null) return v;
        }
        return null;
    }

    private static int compareNullableIgnoreCase(String a, String b) {
        if (a == null && b == null) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        return String.CASE_INSENSITIVE_ORDER.compare(a, b);
    }

    private static int compareNullableExact(String a, String b) {
        if (a == null && b == null) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        return a.compareTo(b);
    }

    private static final class RoleResolution {
        final ProjectRole role;
        final String errorCode;
        final String errorMessage;

        private RoleResolution(ProjectRole role, String errorCode, String errorMessage) {
            this.role = role;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }

        static RoleResolution found(ProjectRole role) {
            return new RoleResolution(role, null, null);
        }

        static RoleResolution error(String code, String message) {
            return new RoleResolution(null, code, message);
        }
    }

    private static final class ActorSnapshot {
        final Set<String> userKeys;
        final Set<String> groupNames;
        final Set<String> rawTokens;
        final String errorCode;
        final String errorMessage;

        ActorSnapshot(Set<String> userKeys, Set<String> groupNames, Set<String> rawTokens,
                      String errorCode, String errorMessage) {
            this.userKeys = userKeys;
            this.groupNames = groupNames;
            this.rawTokens = rawTokens;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }

        static ActorSnapshot error(String code, String message) {
            return new ActorSnapshot(Collections.<String>emptySet(), Collections.<String>emptySet(),
                    Collections.<String>emptySet(), code, message);
        }
    }

    private static final class PlannedRow {
        final int index;
        final String action;
        final ProjectRole role;
        final String subjectType;
        final String parameter;
        final ApplicationUser resolvedUser;
        final String username;
        final String displayName;
        final boolean exists;
        final Boolean active;
        final List<SubjectCandidate> candidates;

        String errorCode;
        String errorMessage;
        String before;
        String after;
        String previewStatus;

        private PlannedRow(int index, String action, ProjectRole role, String subjectType, String parameter,
                           ApplicationUser resolvedUser, String username, String displayName,
                           boolean exists, Boolean active, String errorCode, String errorMessage,
                           List<SubjectCandidate> candidates) {
            this.index = index;
            this.action = action;
            this.role = role;
            this.subjectType = subjectType;
            this.parameter = parameter;
            this.resolvedUser = resolvedUser;
            this.username = username;
            this.displayName = displayName;
            this.exists = exists;
            this.active = active;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
            this.candidates = candidates;
        }

        static PlannedRow user(int index, String action, ProjectRole role, String userKey,
                               ApplicationUser user, boolean exists) {
            return new PlannedRow(index, action, role, TYPE_USER, userKey, user,
                    user == null ? null : user.getUsername(),
                    user == null ? null : user.getDisplayName(),
                    exists,
                    user == null ? null : Boolean.valueOf(user.isActive()),
                    null, null, null);
        }

        static PlannedRow group(int index, String action, ProjectRole role, String groupName, boolean exists) {
            return new PlannedRow(index, action, role, TYPE_GROUP, groupName, null,
                    null, null, exists, null, null, null, null);
        }

        static PlannedRow error(int index, String action, ProjectRole role, String errorCode, String errorMessage,
                                List<SubjectCandidate> candidates) {
            return new PlannedRow(index, action, role, null, null, null,
                    null, null, false, null, errorCode, errorMessage, candidates);
        }
    }

    private static final class RowOutcome {
        final PlannedRow row;
        final String interimStatus;
        final String message;

        RowOutcome(PlannedRow row, String interimStatus, String message) {
            this.row = row;
            this.interimStatus = interimStatus;
            this.message = message;
        }
    }

    private static final class Prepared {
        final boolean writable;
        final SetProjectRoleActorsResponse response;
        final String fingerprint;
        final Project project;
        final List<ProjectRole> affectedRoles;
        final Map<Long, ActorSnapshot> beforeSnapshots;
        final List<PlannedRow> rows;

        Prepared(boolean writable, SetProjectRoleActorsResponse response, String fingerprint, Project project,
                 List<ProjectRole> affectedRoles, Map<Long, ActorSnapshot> beforeSnapshots, List<PlannedRow> rows) {
            this.writable = writable;
            this.response = response;
            this.fingerprint = fingerprint;
            this.project = project;
            this.affectedRoles = affectedRoles;
            this.beforeSnapshots = beforeSnapshots;
            this.rows = rows;
        }

        static Prepared notWritable(SetProjectRoleActorsResponse response) {
            return new Prepared(false, response, null, null, Collections.<ProjectRole>emptyList(),
                    Collections.<Long, ActorSnapshot>emptyMap(), Collections.<PlannedRow>emptyList());
        }
    }
}
