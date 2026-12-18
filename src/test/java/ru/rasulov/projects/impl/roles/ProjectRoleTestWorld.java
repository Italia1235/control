package ru.rasulov.projects.impl.roles;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.bc.projectroles.ProjectRoleService;
import com.atlassian.jira.project.Project;
import com.atlassian.jira.project.ProjectManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.security.roles.ProjectRole;
import com.atlassian.jira.security.roles.ProjectRoleActor;
import com.atlassian.jira.security.roles.ProjectRoleActors;
import com.atlassian.jira.security.roles.ProjectRoleManager;
import com.atlassian.jira.security.roles.RoleActor;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.jira.util.ErrorCollection;
import ru.rasulov.common.impl.ActionPlanCodec;
import ru.rasulov.common.impl.PreviewPlanExecutor;
import ru.rasulov.common.impl.undo.UndoTestFixture;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Stateful in-memory double of Jira's project roles, users, groups and memberships.
 * Fails immediately if any forbidden replacement/default-actor/directory-mutation method is called.
 */
public final class ProjectRoleTestWorld implements AutoCloseable {

    public final UndoTestFixture fixture;
    public final ProjectRoleService projectRoleService = mock(ProjectRoleService.class);
    public final ProjectRoleManager projectRoleManager = mock(ProjectRoleManager.class);
    public final ProjectManager projectManager = mock(ProjectManager.class);
    public final UserManager userManager = mock(UserManager.class);
    public final GroupManager groupManager = mock(GroupManager.class, inv -> {
        throw new AssertionError("Forbidden or unexpected GroupManager call: " + inv.getMethod().getName());
    });
    public final ActionPlanCodec codec = new ActionPlanCodec();
    public final PreviewPlanExecutor executor;
    public final ProjectRoleMembershipServiceImpl service;

    public final Map<Long, Project> projectsById = new LinkedHashMap<Long, Project>();
    public final Map<String, Project> projectsByKey = new LinkedHashMap<String, Project>();
    public final Map<Long, ProjectRole> rolesById = new LinkedHashMap<Long, ProjectRole>();
    public final Map<String, ApplicationUser> usersByKey = new LinkedHashMap<String, ApplicationUser>();
    public final Map<String, ApplicationUser> usersByName = new LinkedHashMap<String, ApplicationUser>();
    public final Map<String, Boolean> userActive = new LinkedHashMap<String, Boolean>();
    public final Map<String, Group> groupsByName = new LinkedHashMap<String, Group>();
    public final Map<String, Set<String>> groupMembersByUserKey = new LinkedHashMap<String, Set<String>>();
    public final Map<String, RuntimeException> groupMembershipFailures = new HashMap<String, RuntimeException>();
    public final Map<String, RuntimeException> groupCountFailures = new HashMap<String, RuntimeException>();
    public final Set<Long> forbiddenProjects = new HashSet<Long>();

    // Key: projectId + ":" + roleId -> set of "type:parameter"
    private final Map<String, Set<String>> roleActors = new LinkedHashMap<String, Set<String>>();

    // Error / exception injection for add/remove: key = action + ":" + roleId + ":" + type + ":" + param
    public final Map<String, String> writeErrors = new HashMap<String, String>();
    public final Map<String, RuntimeException> writeExceptions = new HashMap<String, RuntimeException>();

    public int addCalls;
    public int removeCalls;

    public ProjectRoleTestWorld() {
        this("admin");
    }

    public ProjectRoleTestWorld(String adminUsername) {
        fixture = UndoTestFixture.create(adminUsername);
        executor = new PreviewPlanExecutor(fixture.plans, codec);
        addUser(fixture.currentActor.get().getKey(), adminUsername, "Jira Admin", "admin@example.invalid", true);
        wireMocks();
        service = new ProjectRoleMembershipServiceImpl(
                projectRoleService, projectManager, userManager, groupManager,
                fixture.guard, fixture.locks, fixture.plans, executor, codec, fixture.journal);
    }

    public Project addProject(long id, String key, String name) {
        Project project = mock(Project.class);
        when(project.getId()).thenReturn(id);
        when(project.getKey()).thenReturn(key);
        when(project.getName()).thenReturn(name);
        projectsById.put(id, project);
        projectsByKey.put(key.toUpperCase(Locale.ROOT), project);
        return project;
    }

    public ProjectRole addRole(long id, String name, String description) {
        ProjectRole role = mock(ProjectRole.class);
        when(role.getId()).thenReturn(id);
        when(role.getName()).thenReturn(name);
        when(role.getDescription()).thenReturn(description);
        rolesById.put(id, role);
        return role;
    }

    public ApplicationUser addUser(String userKey, String username, String displayName, String email, boolean active) {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getKey()).thenReturn(userKey);
        when(user.getUsername()).thenReturn(username);
        when(user.getName()).thenReturn(username);
        when(user.getDisplayName()).thenReturn(displayName);
        when(user.getEmailAddress()).thenReturn(email);
        when(user.isActive()).thenAnswer(inv -> Boolean.TRUE.equals(userActive.get(userKey)));
        usersByKey.put(userKey, user);
        usersByName.put(username, user);
        userActive.put(userKey, active);
        return user;
    }

    public void setUserActive(String userKey, boolean active) {
        userActive.put(userKey, active);
    }

    public Group addGroup(String name, String... memberUserKeys) {
        Group group = mock(Group.class);
        when(group.getName()).thenReturn(name);
        groupsByName.put(name, group);
        Set<String> members = new LinkedHashSet<String>();
        for (String key : memberUserKeys) {
            members.add(key);
        }
        groupMembersByUserKey.put(name, members);
        return group;
    }

    public void seedActor(long projectId, long roleId, String actorType, String parameter) {
        actorSet(projectId, roleId).add(actorType + ":" + parameter);
    }

    public Set<String> directUserKeys(long projectId, long roleId) {
        Set<String> result = new TreeSet<String>();
        String prefix = ProjectRoleActor.USER_ROLE_ACTOR_TYPE + ":";
        for (String entry : actorSet(projectId, roleId)) {
            if (entry.startsWith(prefix)) result.add(entry.substring(prefix.length()));
        }
        return result;
    }

    public Set<String> groupNames(long projectId, long roleId) {
        Set<String> result = new TreeSet<String>();
        String prefix = ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE + ":";
        for (String entry : actorSet(projectId, roleId)) {
            if (entry.startsWith(prefix)) result.add(entry.substring(prefix.length()));
        }
        return result;
    }

    public int totalWriteCalls() {
        return addCalls + removeCalls;
    }

    private Set<String> actorSet(long projectId, long roleId) {
        String key = projectId + ":" + roleId;
        Set<String> set = roleActors.get(key);
        if (set == null) {
            set = new LinkedHashSet<String>();
            roleActors.put(key, set);
        }
        return set;
    }

    private ProjectRoleActors buildProjectRoleActors(Project project, ProjectRole role) {
        final Long projectId = project.getId();
        final Long roleId = role.getId();
        final Set<RoleActor> actors = new LinkedHashSet<RoleActor>();
        for (String entry : actorSet(projectId, roleId)) {
            int sep = entry.indexOf(':');
            final String type = entry.substring(0, sep);
            final String param = entry.substring(sep + 1);
            actors.add(new RoleActor() {
                @Override public Long getId() { return null; }
                @Override public Long getProjectRoleId() { return roleId; }
                @Override public String getDescriptor() { return param; }
                @Override public String getType() { return type; }
                @Override public String getParameter() { return param; }
                @Override public Set<ApplicationUser> getUsers() { return Collections.emptySet(); }
                @Override public boolean contains(ApplicationUser user) { return false; }
                @Override public boolean isActive() { return true; }
            });
        }
        return new ProjectRoleActors() {
            @Override public Long getProjectId() { return projectId; }
            @Override public Long getProjectRoleId() { return roleId; }
            @Override public Set<RoleActor> getRoleActors() { return Collections.unmodifiableSet(actors); }
            @Override public Set<ApplicationUser> getUsers() { return Collections.emptySet(); }
            @Override public Set<ApplicationUser> getApplicationUsers() { return Collections.emptySet(); }
            @Override public Set<RoleActor> getRoleActorsByType(String type) {
                Set<RoleActor> filtered = new LinkedHashSet<RoleActor>();
                for (RoleActor ra : actors) {
                    if (type.equals(ra.getType())) filtered.add(ra);
                }
                return filtered;
            }
            @Override public com.atlassian.jira.security.roles.DefaultRoleActors addRoleActor(RoleActor roleActor) {
                throw new UnsupportedOperationException();
            }
            @Override public com.atlassian.jira.security.roles.DefaultRoleActors addRoleActors(Collection<? extends RoleActor> roleActors) {
                throw new UnsupportedOperationException();
            }
            @Override public com.atlassian.jira.security.roles.DefaultRoleActors removeRoleActor(RoleActor roleActor) {
                throw new UnsupportedOperationException();
            }
            @Override public com.atlassian.jira.security.roles.DefaultRoleActors removeRoleActors(Collection<? extends RoleActor> roleActors) {
                throw new UnsupportedOperationException();
            }
            @Override public boolean contains(ApplicationUser user) { return false; }
        };
    }

    private void wireMocks() {
        // ProjectManager
        when(projectManager.getProjectObj(any(Long.class))).thenAnswer(inv -> projectsById.get(inv.<Long>getArgument(0)));
        when(projectManager.getProjectByCurrentKeyIgnoreCase(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return key == null ? null : projectsByKey.get(key.toUpperCase(Locale.ROOT));
        });
        when(projectManager.getProjectObjByKeyIgnoreCase(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return key == null ? null : projectsByKey.get(key.toUpperCase(Locale.ROOT));
        });

        // UserManager
        when(userManager.getUserByKey(anyString())).thenAnswer(inv -> usersByKey.get(inv.<String>getArgument(0)));
        when(userManager.getUserByName(anyString())).thenAnswer(inv -> usersByName.get(inv.<String>getArgument(0)));

        // GroupManager (strict default answer rejects any unstubbed/mutating method)
        doAnswer(inv -> groupsByName.get(inv.<String>getArgument(0)))
                .when(groupManager).getGroup(anyString());
        doAnswer(inv -> groupsByName.containsKey(inv.<String>getArgument(0)))
                .when(groupManager).groupExists(anyString());
        doAnswer(inv -> {
            Group g = inv.getArgument(0);
            RuntimeException failure = groupCountFailures.get(g.getName());
            if (failure != null) throw failure;
            Set<String> members = groupMembersByUserKey.get(g.getName());
            return members == null ? 0 : members.size();
        }).when(groupManager).getUsersInGroupCount(any(Group.class));
        doAnswer(inv -> {
            String name = inv.getArgument(0);
            RuntimeException failure = groupCountFailures.get(name);
            if (failure != null) throw failure;
            Set<String> members = groupMembersByUserKey.get(name);
            return members == null ? 0 : members.size();
        }).when(groupManager).getUsersInGroupCount(anyString());
        doAnswer(inv -> {
            ApplicationUser u = inv.getArgument(0);
            String groupName = inv.getArgument(1);
            RuntimeException failure = groupMembershipFailures.get(groupName);
            if (failure != null) throw failure;
            Set<String> members = groupMembersByUserKey.get(groupName);
            return u != null && members != null && members.contains(u.getKey());
        }).when(groupManager).isUserInGroup(any(ApplicationUser.class), anyString());
        doAnswer(inv -> {
            ApplicationUser u = inv.getArgument(0);
            Group g = inv.getArgument(1);
            if (g == null) return false;
            RuntimeException failure = groupMembershipFailures.get(g.getName());
            if (failure != null) throw failure;
            Set<String> members = groupMembersByUserKey.get(g.getName());
            return u != null && members != null && members.contains(u.getKey());
        }).when(groupManager).isUserInGroup(any(ApplicationUser.class), any(Group.class));

        // ProjectRoleManager (read-only)
        when(projectRoleManager.getProjectRoles()).thenAnswer(inv -> new ArrayList<ProjectRole>(rolesById.values()));
        when(projectRoleManager.getProjectRole(any(Long.class))).thenAnswer(inv -> rolesById.get(inv.<Long>getArgument(0)));
        when(projectRoleManager.getProjectRoleActors(any(ProjectRole.class), any(Project.class))).thenAnswer(inv ->
                buildProjectRoleActors(inv.getArgument(1), inv.getArgument(0)));

        // ProjectRoleService
        when(projectRoleService.hasProjectRolePermission(any(ApplicationUser.class), any(Project.class))).thenAnswer(inv -> {
            Project project = inv.getArgument(1);
            return project != null && !forbiddenProjects.contains(project.getId());
        });
        when(projectRoleService.getProjectRoles(any(ApplicationUser.class), any(ErrorCollection.class)))
                .thenAnswer(inv -> new ArrayList<ProjectRole>(rolesById.values()));
        when(projectRoleService.getProjectRole(any(ApplicationUser.class), any(Long.class), any(ErrorCollection.class)))
                .thenAnswer(inv -> rolesById.get(inv.<Long>getArgument(1)));
        when(projectRoleService.getProjectRoleActors(any(ApplicationUser.class), any(ProjectRole.class),
                any(Project.class), any(ErrorCollection.class))).thenAnswer(inv ->
                buildProjectRoleActors(inv.getArgument(2), inv.getArgument(1)));

        doAnswer(inv -> {
            addCalls++;
            @SuppressWarnings("unchecked")
            Collection<String> actors = inv.getArgument(1);
            ProjectRole role = inv.getArgument(2);
            Project project = inv.getArgument(3);
            String type = inv.getArgument(4);
            ErrorCollection errors = inv.getArgument(5);
            for (String param : actors) {
                String k = "ADD:" + role.getId() + ":" + type + ":" + param;
                if (writeExceptions.containsKey(k)) throw writeExceptions.get(k);
                if (writeErrors.containsKey(k)) {
                    errors.addErrorMessage(writeErrors.get(k));
                    continue;
                }
                Set<String> set = actorSet(project.getId(), role.getId());
                String token = type + ":" + param;
                if (set.contains(token)) {
                    errors.addErrorMessage("Actor '" + param + "' already exists in role " + role.getName());
                } else {
                    set.add(token);
                }
            }
            return null;
        }).when(projectRoleService).addActorsToProjectRole(any(ApplicationUser.class), anyCollection(),
                any(ProjectRole.class), any(Project.class), anyString(), any(ErrorCollection.class));

        doAnswer(inv -> {
            removeCalls++;
            @SuppressWarnings("unchecked")
            Collection<String> actors = inv.getArgument(1);
            ProjectRole role = inv.getArgument(2);
            Project project = inv.getArgument(3);
            String type = inv.getArgument(4);
            ErrorCollection errors = inv.getArgument(5);
            for (String param : actors) {
                String k = "REMOVE:" + role.getId() + ":" + type + ":" + param;
                if (writeExceptions.containsKey(k)) throw writeExceptions.get(k);
                if (writeErrors.containsKey(k)) {
                    errors.addErrorMessage(writeErrors.get(k));
                    continue;
                }
                Set<String> set = actorSet(project.getId(), role.getId());
                String token = type + ":" + param;
                if (!set.remove(token)) {
                    errors.addErrorMessage("Actor '" + param + "' is not in role " + role.getName());
                }
            }
            return null;
        }).when(projectRoleService).removeActorsFromProjectRole(any(ApplicationUser.class), anyCollection(),
                any(ProjectRole.class), any(Project.class), anyString(), any(ErrorCollection.class));

        // Guard invariants: forbidden replacement/default-actor/directory-mutation methods MUST NEVER be called
        doAnswer(inv -> { throw new AssertionError("setActorsForProjectRole is forbidden"); })
                .when(projectRoleService).setActorsForProjectRole(any(ApplicationUser.class), anyMap(),
                        any(ProjectRole.class), any(Project.class), any(ErrorCollection.class));
        doAnswer(inv -> { throw new AssertionError("setActorsForProjectRole is forbidden"); })
                .when(projectRoleService).setActorsForProjectRole(anyMap(),
                        any(ProjectRole.class), any(Project.class), any(ErrorCollection.class));
        doAnswer(inv -> { throw new AssertionError("addDefaultActorsToProjectRole is forbidden"); })
                .when(projectRoleService).addDefaultActorsToProjectRole(any(ApplicationUser.class), anyCollection(),
                        any(ProjectRole.class), anyString(), any(ErrorCollection.class));
        doAnswer(inv -> { throw new AssertionError("removeDefaultActorsFromProjectRole is forbidden"); })
                .when(projectRoleService).removeDefaultActorsFromProjectRole(any(ApplicationUser.class), anyCollection(),
                        any(ProjectRole.class), anyString(), any(ErrorCollection.class));
        doAnswer(inv -> { throw new AssertionError("removeAllRoleActorsByNameAndType is forbidden"); })
                .when(projectRoleService).removeAllRoleActorsByNameAndType(any(ApplicationUser.class), anyString(),
                        anyString(), any(ErrorCollection.class));
        doAnswer(inv -> { throw new AssertionError("removeAllRoleActorsByProject is forbidden"); })
                .when(projectRoleService).removeAllRoleActorsByProject(any(ApplicationUser.class), any(Project.class),
                        any(ErrorCollection.class));
    }

    @Override
    public void close() throws Exception {
        fixture.close();
    }
}
