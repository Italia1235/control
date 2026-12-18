package ru.rasulov.projects.impl.roles;

import com.atlassian.jira.security.roles.ProjectRoleActor;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.projects.api.dto.roles.GetProjectRolesRequest;
import ru.rasulov.projects.api.dto.roles.ProjectRoleActorsResponse;
import ru.rasulov.projects.api.dto.roles.ProjectRoleSummary;
import ru.rasulov.projects.api.dto.roles.ProjectRolesResponse;
import ru.rasulov.projects.api.dto.roles.RoleActorChangeInput;
import ru.rasulov.projects.api.dto.roles.RoleActorChangeRow;
import ru.rasulov.projects.api.dto.roles.RoleActorView;
import ru.rasulov.projects.api.dto.roles.RoleActorWarning;
import ru.rasulov.projects.api.dto.roles.RoleMembershipView;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsRequest;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsResponse;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.when;

/** Behavioral tests for AC-1 through AC-5 of GH-57 using a stateful in-memory Jira role world. */
public class ProjectRoleMembershipServiceImplTest {

    private static final ObjectMapper MCP_MAPPER = new ObjectMapper()
            .configure(MapperFeature.AUTO_DETECT_GETTERS, false)
            .configure(MapperFeature.AUTO_DETECT_IS_GETTERS, false)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    // --- AC-1: Read-only lookup, pagination, sorting, stale records, membership YES/NO/UNKNOWN, no email ---

    @Test
    public void ac1_readRolesActorsPaginationMembershipAndNoEmails() throws Exception {
        try (ProjectRoleTestWorld w = new ProjectRoleTestWorld()) {
            w.addProject(10001L, "PPU", "Payments Project");
            w.addRole(10100L, "Tester", "QA role");
            w.addRole(10101L, "Developers", "Dev role");

            w.addUser("uk-u1", "zoe", "Zoe QA", "zoe@secret.invalid", true);
            w.addUser("uk-u2", "bob", "Bob QA", "bob@secret.invalid", true);
            w.addGroup("ppu-qa", "uk-u1", "uk-u2");

            // Tester has: direct u1, deleted user uk-ghost, group ppu-qa, deleted group old-qa
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u1");
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-ghost");
            w.seedActor(10001L, 10100L, ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE, "ppu-qa");
            w.seedActor(10001L, 10100L, ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE, "old-qa");

            // 1. All roles without role parameter
            ProjectRolesResponse listResp = w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", null, null, null, null, null));
            assertEquals("READ", listResp.getStatus());
            assertEquals("PPU", listResp.getProject().getKey());
            assertEquals(2, listResp.getRoles().size());
            assertEquals("Developers", listResp.getRoles().get(0).getName());
            assertEquals(0, listResp.getRoles().get(0).getDirectUserCount());
            assertEquals(0, listResp.getRoles().get(0).getGroupCount());
            ProjectRoleSummary tester = listResp.getRoles().get(1);
            assertEquals("Tester", tester.getName());
            assertEquals(2, tester.getDirectUserCount());
            assertEquals(2, tester.getGroupCount());
            assertNull(tester.getMembership());
            assertNoEmailInJson(listResp);

            // 2. Single role with pagination & deterministic ordering (USER first, then GROUP)
            ProjectRolesResponse page1Raw = w.service.getProjectRoles(
                    new GetProjectRolesRequest("10001", "Tester", null, null, 0, 2));
            assertTrue(page1Raw instanceof ProjectRoleActorsResponse);
            ProjectRoleActorsResponse page1 = (ProjectRoleActorsResponse) page1Raw;
            assertEquals("READ", page1.getStatus());
            assertEquals(4, page1.getTotal());
            assertEquals(0, page1.getStartAt());
            assertEquals(2, page1.getLimit());
            assertEquals(Integer.valueOf(2), page1.getNextStartAt());
            assertEquals(2, page1.getActors().size());
            RoleActorView.UserActor a0 = (RoleActorView.UserActor) page1.getActors().get(0);
            assertEquals("USER", a0.getType());
            assertEquals("uk-u1", a0.getUserKey());
            assertEquals("zoe", a0.getUsername());
            assertTrue(a0.isExists());
            assertEquals(Boolean.TRUE, a0.getActive());
            RoleActorView.UserActor a1 = (RoleActorView.UserActor) page1.getActors().get(1);
            assertEquals("USER", a1.getType());
            assertEquals("uk-ghost", a1.getUserKey());
            assertFalse(a1.isExists());
            assertNull(a1.getUsername());
            assertNull(a1.getDisplayName());
            assertNull(a1.getActive());
            JsonNode page1Json = MCP_MAPPER.readTree(MCP_MAPPER.writeValueAsString(page1));
            assertTrue("deleted user serializes username:null explicitly", page1Json.path("actors").get(1).has("username"));
            assertTrue(page1Json.path("actors").get(1).get("username").isNull());
            assertTrue(page1Json.path("actors").get(1).has("active"));
            assertTrue(page1Json.path("actors").get(1).get("active").isNull());
            assertNoEmailInJson(page1);

            ProjectRoleActorsResponse page2 = (ProjectRoleActorsResponse) w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "10100", null, null, 2, 2));
            assertEquals(4, page2.getTotal());
            assertNull(page2.getNextStartAt());
            JsonNode page2Json = MCP_MAPPER.readTree(MCP_MAPPER.writeValueAsString(page2));
            assertTrue("last page serializes nextStartAt:null explicitly", page2Json.has("nextStartAt"));
            assertTrue(page2Json.get("nextStartAt").isNull());
            assertEquals(2, page2.getActors().size());
            RoleActorView.GroupActor g0 = (RoleActorView.GroupActor) page2.getActors().get(0);
            assertEquals("GROUP", g0.getType());
            assertEquals("old-qa", g0.getName());
            assertFalse(g0.isExists());
            assertNull(g0.getMemberCount());
            assertTrue(page2Json.path("actors").get(0).has("memberCount"));
            assertTrue(page2Json.path("actors").get(0).get("memberCount").isNull());
            RoleActorView.GroupActor g1 = (RoleActorView.GroupActor) page2.getActors().get(1);
            assertEquals("GROUP", g1.getType());
            assertEquals("ppu-qa", g1.getName());
            assertTrue(g1.isExists());
            assertEquals(Integer.valueOf(2), g1.getMemberCount());
            assertNoEmailInJson(page2);

            // 3. Membership for u1 (direct + group) and u2 (group only)
            ProjectRoleActorsResponse u1Resp = (ProjectRoleActorsResponse) w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", "zoe", null, null, null));
            assertTrue(u1Resp.getMembership().isDirect());
            assertEquals(Collections.singletonList("ppu-qa"), u1Resp.getMembership().getViaGroups());
            assertEquals(Collections.emptyList(), u1Resp.getMembership().getUnresolvedGroups());
            assertEquals(RoleMembershipView.EFFECTIVE_YES, u1Resp.getMembership().getEffective());

            ProjectRoleActorsResponse u2Resp = (ProjectRoleActorsResponse) w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", null, "uk-u2", null, null));
            assertFalse(u2Resp.getMembership().isDirect());
            assertEquals(Collections.singletonList("ppu-qa"), u2Resp.getMembership().getViaGroups());
            assertEquals(RoleMembershipView.EFFECTIVE_YES, u2Resp.getMembership().getEffective());

            // 4. Unresolved group membership -> effective UNKNOWN (never claims NO)
            w.groupMembershipFailures.put("ppu-qa", new RuntimeException("Crowd timeout"));
            ProjectRoleActorsResponse unknownResp = (ProjectRoleActorsResponse) w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", "bob", null, null, null));
            assertFalse(unknownResp.getMembership().isDirect());
            assertEquals(Collections.emptyList(), unknownResp.getMembership().getViaGroups());
            assertEquals(Collections.singletonList("ppu-qa"), unknownResp.getMembership().getUnresolvedGroups());
            assertEquals(RoleMembershipView.EFFECTIVE_UNKNOWN, unknownResp.getMembership().getEffective());

            // 5. Unknown project, role, user and validation errors
            assertEquals("UNKNOWN_PROJECT", w.service.getProjectRoles(
                    new GetProjectRolesRequest("NOPE", null, null, null, null, null)).getErrorCode());
            assertEquals("UNKNOWN_ROLE", w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "NoSuchRole", null, null, null, null)).getErrorCode());
            assertEquals("UNKNOWN_USER", w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", "nobody", null, null, null)).getErrorCode());
            assertEquals("VALIDATION_ERROR", w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", null, null, null, 0, 10)).getErrorCode());
            assertEquals("VALIDATION_ERROR", w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", "zoe", "uk-u1", null, null)).getErrorCode());
            assertEquals("VALIDATION_ERROR", w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", null, null, 0, 101)).getErrorCode());
        }
    }

    // --- AC-2: Grant group & user, isolation across roles/projects, idempotency on repeat ---

    @Test
    public void ac2_grantGroupAndUserIsIsolatedAndIdempotentOnRepeat() throws Exception {
        try (ProjectRoleTestWorld w = new ProjectRoleTestWorld()) {
            w.addProject(10001L, "PPU", "Payments");
            w.addProject(10002L, "OTHER", "Other Project");
            w.addRole(10100L, "Tester", "QA");
            w.addRole(10101L, "Developers", "Dev");

            w.addUser("uk-u1", "alice", "Alice QA", "alice@secret.invalid", true);
            w.addUser("uk-u2", "bob", "Bob Dev", "bob@secret.invalid", true);
            w.addGroup("ppu-qa", "uk-u1", "uk-u2");

            // Seed unrelated actors that must not be touched
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u2");
            w.seedActor(10001L, 10101L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u2");
            w.seedActor(10002L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u2");

            List<RoleActorChangeInput> changes = Arrays.asList(
                    RoleActorChangeInput.byGroup("ADD", "Tester", "ppu-qa"),
                    RoleActorChangeInput.byUser("ADD", "Tester", "alice")
            );
            SetProjectRoleActorsResponse preview = w.service.setRoleActors(
                    SetProjectRoleActorsRequest.preview("PPU", changes));

            assertEquals("WOULD_CHANGE", preview.getStatus());
            assertNotNull(preview.getPlanId());
            assertNotNull(preview.getPlanExpiresAt());
            assertTrue("message mentions non-atomic row-by-row execution",
                    preview.getMessage() != null && preview.getMessage().toLowerCase().contains("atomic"));
            assertEquals(0, w.totalWriteCalls());
            assertEquals(2, preview.getRows().size());
            assertEquals(RoleActorChangeRow.STATUS_WOULD_ADD, preview.getRows().get(0).getStatus());
            assertEquals("ABSENT", preview.getRows().get(0).getBefore());
            assertEquals("PRESENT", preview.getRows().get(0).getAfter());
            assertEquals(RoleActorChangeRow.STATUS_WOULD_ADD, preview.getRows().get(1).getStatus());
            assertEquals("uk-u1", preview.getRows().get(1).getUserKey());
            assertTrue(hasWarning(preview, RoleActorWarning.CODE_GROUP_GRANT));
            RoleActorWarning grantWarn = findWarning(preview, RoleActorWarning.CODE_GROUP_GRANT);
            assertEquals(Integer.valueOf(2), grantWarn.getMemberCount());
            assertEquals(1, preview.getRoles().size());
            assertEquals(1, preview.getRoles().get(0).getDirectUsersBefore());
            assertEquals(Integer.valueOf(2), preview.getRoles().get(0).getDirectUsersAfter());
            assertEquals(0, preview.getRoles().get(0).getGroupsBefore());
            assertEquals(Integer.valueOf(1), preview.getRoles().get(0).getGroupsAfter());
            assertNoEmailInJson(preview);

            // Apply
            SetProjectRoleActorsResponse applied = w.service.setRoleActors(
                    SetProjectRoleActorsRequest.apply(preview.getPlanId()));
            assertEquals("CHANGED", applied.getStatus());
            assertEquals(2, applied.getRows().size());
            assertEquals(RoleActorChangeRow.STATUS_ADDED, applied.getRows().get(0).getStatus());
            assertEquals(Boolean.TRUE, applied.getRows().get(0).getConfirmed());
            assertEquals(RoleActorChangeRow.STATUS_ADDED, applied.getRows().get(1).getStatus());
            assertEquals(Boolean.TRUE, applied.getRows().get(1).getConfirmed());
            assertNoEmailInJson(applied);

            // Verify actual state in world (user stored by userKey, existing/other roles/projects untouched)
            assertEquals(new HashSet<String>(Arrays.asList("uk-u1", "uk-u2")), w.directUserKeys(10001L, 10100L));
            assertEquals(Collections.singleton("ppu-qa"), w.groupNames(10001L, 10100L));
            assertEquals(Collections.singleton("uk-u2"), w.directUserKeys(10001L, 10101L));
            assertEquals(Collections.emptySet(), w.groupNames(10001L, 10101L));
            assertEquals(Collections.singleton("uk-u2"), w.directUserKeys(10002L, 10100L));
            assertEquals(Collections.emptySet(), w.groupNames(10002L, 10100L));

            // Repeat same preview -> NO_CHANGE, ALREADY_PRESENT, no planId, zero new write calls
            int writesBefore = w.totalWriteCalls();
            SetProjectRoleActorsResponse repeat = w.service.setRoleActors(
                    SetProjectRoleActorsRequest.preview("PPU", changes));
            assertEquals("NO_CHANGE", repeat.getStatus());
            assertNull(repeat.getPlanId());
            assertEquals(RoleActorChangeRow.STATUS_ALREADY_PRESENT, repeat.getRows().get(0).getStatus());
            assertEquals(RoleActorChangeRow.STATUS_ALREADY_PRESENT, repeat.getRows().get(1).getStatus());
            assertEquals(writesBefore, w.totalWriteCalls());
        }
    }

    // --- AC-3: Revoke direct user while retaining group access, revoke group keeping direct users, remove stale ---

    @Test
    public void ac3_revokeDirectUserGroupAndStaleAssignments() throws Exception {
        try (ProjectRoleTestWorld w = new ProjectRoleTestWorld()) {
            w.addProject(10001L, "PPU", "Payments");
            w.addRole(10100L, "Tester", "QA");
            w.addUser("uk-u1", "alice", "Alice QA", "alice@secret.invalid", true);
            w.addUser("uk-u2", "bob", "Bob QA", "bob@secret.invalid", true);
            w.addGroup("ppu-qa", "uk-u1");

            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u1");
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u2");
            w.seedActor(10001L, 10100L, ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE, "ppu-qa");
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-deleted");
            w.seedActor(10001L, 10100L, ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE, "deleted-group");

            // 1. Remove direct assignment of u1 while u1 is in ppu-qa
            SetProjectRoleActorsResponse p1 = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("REMOVE", "Tester", "alice"))));
            assertEquals("WOULD_CHANGE", p1.getStatus());
            assertEquals(RoleActorChangeRow.STATUS_WOULD_REMOVE, p1.getRows().get(0).getStatus());
            RoleActorWarning retained = findWarning(p1, RoleActorWarning.CODE_ACCESS_RETAINED_VIA_GROUP);
            assertNotNull(retained);
            assertEquals(Collections.singletonList("ppu-qa"), retained.getGroups());

            SetProjectRoleActorsResponse a1 = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(p1.getPlanId()));
            assertEquals("CHANGED", a1.getStatus());
            assertEquals(RoleActorChangeRow.STATUS_REMOVED, a1.getRows().get(0).getStatus());
            assertEquals(Boolean.TRUE, a1.getRows().get(0).getConfirmed());
            assertFalse(w.directUserKeys(10001L, 10100L).contains("uk-u1"));
            assertTrue(w.groupNames(10001L, 10100L).contains("ppu-qa"));

            ProjectRoleActorsResponse readAfter = (ProjectRoleActorsResponse) w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "Tester", "alice", null, null, null));
            assertFalse(readAfter.getMembership().isDirect());
            assertEquals(Collections.singletonList("ppu-qa"), readAfter.getMembership().getViaGroups());
            assertEquals(RoleMembershipView.EFFECTIVE_YES, readAfter.getMembership().getEffective());

            // 2. Remove group ppu-qa -> keeps direct user uk-u2, emits GROUP_REMOVAL_SCOPE, no group mutations
            SetProjectRoleActorsResponse p2 = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byGroup("REMOVE", "Tester", "ppu-qa"))));
            assertEquals("WOULD_CHANGE", p2.getStatus());
            assertTrue(hasWarning(p2, RoleActorWarning.CODE_GROUP_REMOVAL_SCOPE));
            SetProjectRoleActorsResponse a2 = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(p2.getPlanId()));
            assertEquals("CHANGED", a2.getStatus());
            assertFalse(w.groupNames(10001L, 10100L).contains("ppu-qa"));
            assertTrue(w.directUserKeys(10001L, 10100L).contains("uk-u2"));

            // 3. Remove stale deleted userKey and deleted group -> STALE_ASSIGNMENT warning and removes both
            SetProjectRoleActorsResponse p3 = w.service.setRoleActors(SetProjectRoleActorsRequest.preview("PPU",
                    Arrays.asList(
                            RoleActorChangeInput.byUserKey("REMOVE", "Tester", "uk-deleted"),
                            RoleActorChangeInput.byGroup("REMOVE", "Tester", "deleted-group")
                    )));
            assertEquals("WOULD_CHANGE", p3.getStatus());
            assertEquals(2, countWarnings(p3, RoleActorWarning.CODE_STALE_ASSIGNMENT));
            SetProjectRoleActorsResponse a3 = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(p3.getPlanId()));
            assertEquals("CHANGED", a3.getStatus());
            assertFalse(w.directUserKeys(10001L, 10100L).contains("uk-deleted"));
            assertFalse(w.groupNames(10001L, 10100L).contains("deleted-group"));
        }
    }

    // --- AC-4: Refusals without write (ambiguous, inactive, conflict, duplicate, unknown, forbidden, initiator warning) ---

    @Test
    public void ac4_refusalsNeverWriteAndSameNameDisambiguationWorks() throws Exception {
        try (ProjectRoleTestWorld w = new ProjectRoleTestWorld()) {
            w.addProject(10001L, "PPU", "Payments");
            w.addRole(10100L, "Tester", "QA");
            w.addUser("uk-qa", "qa-team", "QA User", "qa@secret.invalid", true);
            w.addGroup("qa-team", w.fixture.currentActor.get().getKey());
            w.addUser("uk-inactive", "olduser", "Old User", "old@secret.invalid", false);
            w.addUser("uk-collide", "othername", "Key Collide", "k@secret.invalid", true);
            w.addUser("uk-real", "uk-collide", "Username Collide", "u@secret.invalid", true);

            // 1. Ambiguous subject: username == group name
            SetProjectRoleActorsResponse ambGroup = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.bySubject("ADD", "Tester", "qa-team"))));
            assertEquals("FAILED", ambGroup.getStatus());
            assertEquals("ROW_ERRORS", ambGroup.getErrorCode());
            assertNull(ambGroup.getPlanId());
            assertEquals("AMBIGUOUS_SUBJECT", ambGroup.getRows().get(0).getErrorCode());
            assertEquals(2, ambGroup.getRows().get(0).getCandidates().size());

            // 2. Ambiguous subject: username of one user == userKey of another user
            SetProjectRoleActorsResponse ambUser = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.bySubject("ADD", "Tester", "uk-collide"))));
            assertEquals("FAILED", ambUser.getStatus());
            assertEquals("AMBIGUOUS_SUBJECT", ambUser.getRows().get(0).getErrorCode());
            assertEquals(2, ambUser.getRows().get(0).getCandidates().size());

            // 3. Explicit group passes with SAME_NAME_OTHER_TYPE and AFFECTS_INITIATOR (admin is in qa-team)
            SetProjectRoleActorsResponse explicitGroup = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byGroup("ADD", "Tester", "qa-team"))));
            assertEquals("WOULD_CHANGE", explicitGroup.getStatus());
            assertNotNull(explicitGroup.getPlanId());
            assertTrue(hasWarning(explicitGroup, RoleActorWarning.CODE_SAME_NAME_OTHER_TYPE));
            assertTrue(hasWarning(explicitGroup, RoleActorWarning.CODE_AFFECTS_INITIATOR));

            // 3b. Explicit userKey / user on username-vs-userKey collision passes with SAME_NAME_OTHER_TYPE
            SetProjectRoleActorsResponse explicitKey = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUserKey("ADD", "Tester", "uk-collide"))));
            assertEquals("WOULD_CHANGE", explicitKey.getStatus());
            assertNotNull(explicitKey.getPlanId());
            assertEquals("uk-collide", explicitKey.getRows().get(0).getUserKey());
            assertTrue(hasWarning(explicitKey, RoleActorWarning.CODE_SAME_NAME_OTHER_TYPE));

            SetProjectRoleActorsResponse explicitUser = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("ADD", "Tester", "uk-collide"))));
            assertEquals("WOULD_CHANGE", explicitUser.getStatus());
            assertEquals("uk-real", explicitUser.getRows().get(0).getUserKey());
            assertTrue(hasWarning(explicitUser, RoleActorWarning.CODE_SAME_NAME_OTHER_TYPE));

            // 3c. Direct initiator row emits AFFECTS_INITIATOR
            SetProjectRoleActorsResponse directInitiator = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("ADD", "Tester", "admin"))));
            assertEquals("WOULD_CHANGE", directInitiator.getStatus());
            assertTrue(hasWarning(directInitiator, RoleActorWarning.CODE_AFFECTS_INITIATOR));

            // 4. ADD inactive user -> INACTIVE_USER
            SetProjectRoleActorsResponse inactiveAdd = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("ADD", "Tester", "olduser"))));
            assertEquals("FAILED", inactiveAdd.getStatus());
            assertNull(inactiveAdd.getPlanId());
            assertEquals("INACTIVE_USER", inactiveAdd.getRows().get(0).getErrorCode());

            // 5. Conflicting ADD + REMOVE for same (role, subject)
            SetProjectRoleActorsResponse conflict = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Arrays.asList(
                            RoleActorChangeInput.byUser("ADD", "Tester", "qa-team"),
                            RoleActorChangeInput.byUserKey("REMOVE", "Tester", "uk-qa"))));
            assertEquals("FAILED", conflict.getStatus());
            assertNull(conflict.getPlanId());
            assertEquals("CONFLICTING_CHANGES", conflict.getRows().get(1).getErrorCode());

            // 6. Duplicate change
            SetProjectRoleActorsResponse dup = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Arrays.asList(
                            RoleActorChangeInput.byUser("ADD", "Tester", "qa-team"),
                            RoleActorChangeInput.byUserKey("ADD", "Tester", "uk-qa"))));
            assertEquals("FAILED", dup.getStatus());
            assertNull(dup.getPlanId());
            assertEquals("DUPLICATE_CHANGE", dup.getRows().get(1).getErrorCode());

            // 7. Unknown project, role, subject
            assertEquals("UNKNOWN_PROJECT", w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "MISSING", Collections.singletonList(RoleActorChangeInput.byGroup("ADD", "Tester", "qa-team")))).getErrorCode());
            SetProjectRoleActorsResponse badRole = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byGroup("ADD", "NoRole", "qa-team"))));
            assertEquals("UNKNOWN_ROLE", badRole.getRows().get(0).getErrorCode());
            SetProjectRoleActorsResponse badSubj = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.bySubject("ADD", "Tester", "ghost"))));
            assertEquals("UNKNOWN_SUBJECT", badSubj.getRows().get(0).getErrorCode());

            // 8. Project role permission denied -> FORBIDDEN
            w.forbiddenProjects.add(10001L);
            SetProjectRoleActorsResponse forbidden = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byGroup("ADD", "Tester", "qa-team"))));
            assertEquals("FAILED", forbidden.getStatus());
            assertEquals("FORBIDDEN", forbidden.getErrorCode());
            assertNull(forbidden.getPlanId());
            w.forbiddenProjects.remove(10001L);

            // 9. Non-administrator -> AccessException
            when(w.fixture.guard.requireAdministrator()).thenThrow(new AccessException("Jira administrator permission is required.", false));
            try {
                w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                        "PPU", Collections.singletonList(RoleActorChangeInput.byGroup("ADD", "Tester", "qa-team"))));
                fail("Expected AccessException for non-administrator");
            } catch (AccessException expected) {
                // expected
            }

            assertEquals("zero write calls across all refusals", 0, w.totalWriteCalls());
        }
    }

    // --- AC-5: PREVIEW_STALE on concurrent change or user deactivation, partial failure PARTIALLY_CHANGED ---

    @Test
    public void ac5_stalePreviewRefusesWriteAndPartialErrorReportsPerRowAndConfirmedState() throws Exception {
        try (ProjectRoleTestWorld w = new ProjectRoleTestWorld()) {
            w.addProject(10001L, "PPU", "Payments");
            w.addRole(10100L, "Tester", "QA");
            w.addUser("uk-u1", "alice", "Alice", "alice@secret.invalid", true);
            w.addUser("uk-u2", "bob", "Bob", "bob@secret.invalid", true);
            w.addUser("uk-u3", "carol", "Carol", "carol@secret.invalid", true);
            w.addGroup("ppu-qa", "uk-u1");

            // 1. Concurrent role membership change -> PREVIEW_STALE, 0 writes, bystander preserved
            SetProjectRoleActorsResponse p1 = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("ADD", "Tester", "alice"))));
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u3"); // concurrent edit
            SetProjectRoleActorsResponse stale1 = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(p1.getPlanId()));
            assertEquals("FAILED", stale1.getStatus());
            assertEquals("PREVIEW_STALE", stale1.getErrorCode());
            assertEquals(0, w.totalWriteCalls());
            assertEquals(Collections.singleton("uk-u3"), w.directUserKeys(10001L, 10100L));

            // 2. User deactivated between preview and apply -> PREVIEW_STALE, 0 writes
            SetProjectRoleActorsResponse p2 = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("ADD", "Tester", "alice"))));
            w.setUserActive("uk-u1", false);
            SetProjectRoleActorsResponse stale2 = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(p2.getPlanId()));
            assertEquals("FAILED", stale2.getStatus());
            assertEquals("PREVIEW_STALE", stale2.getErrorCode());
            assertEquals(0, w.totalWriteCalls());
            w.setUserActive("uk-u1", true);

            // 3. Partial batch error (1 of 3 fails with ErrorCollection) -> PARTIALLY_CHANGED
            SetProjectRoleActorsResponse p3 = w.service.setRoleActors(SetProjectRoleActorsRequest.preview("PPU",
                    Arrays.asList(
                            RoleActorChangeInput.byUser("ADD", "Tester", "alice"),
                            RoleActorChangeInput.byUser("ADD", "Tester", "bob"),
                            RoleActorChangeInput.byGroup("ADD", "Tester", "ppu-qa")
                    )));
            w.writeErrors.put("ADD:10100:" + ProjectRoleActor.USER_ROLE_ACTOR_TYPE + ":uk-u2", "Directory rejected bob");
            SetProjectRoleActorsResponse partial = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(p3.getPlanId()));
            assertEquals("PARTIALLY_CHANGED", partial.getStatus());
            assertEquals(RoleActorChangeRow.STATUS_ADDED, partial.getRows().get(0).getStatus());
            assertEquals(Boolean.TRUE, partial.getRows().get(0).getConfirmed());
            assertEquals(RoleActorChangeRow.STATUS_FAILED, partial.getRows().get(1).getStatus());
            assertEquals(Boolean.FALSE, partial.getRows().get(1).getConfirmed());
            assertTrue(partial.getRows().get(1).getMessage().contains("Directory rejected bob"));
            assertEquals(RoleActorChangeRow.STATUS_ADDED, partial.getRows().get(2).getStatus());
            assertEquals(Boolean.TRUE, partial.getRows().get(2).getConfirmed());
            assertTrue(w.directUserKeys(10001L, 10100L).contains("uk-u1"));
            assertFalse(w.directUserKeys(10001L, 10100L).contains("uk-u2"));
            assertTrue(w.groupNames(10001L, 10100L).contains("ppu-qa"));
        }
    }

    @Test
    public void edgeCases_inactiveRemoveRetentionUnknownMidBatchExceptionRaceReconcileAndPermissionRevoked() throws Exception {
        try (ProjectRoleTestWorld w = new ProjectRoleTestWorld()) {
            w.addProject(10001L, "PPU", "Payments");
            w.addRole(10100L, "Tester", "QA");
            w.addRole(10101L, "DupRole", "First");
            w.addRole(10102L, "DupRole", "Second");
            w.addUser("uk-u1", "alice", "Alice", "alice@secret.invalid", true);
            w.addUser("uk-u2", "bob", "Bob", "bob@secret.invalid", true);
            w.addUser("uk-inactive", "old", "Old", "old@secret.invalid", false);
            w.addGroup("ppu-qa", "uk-u1");

            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-inactive");
            w.seedActor(10001L, 10100L, ProjectRoleActor.USER_ROLE_ACTOR_TYPE, "uk-u1");
            w.seedActor(10001L, 10100L, ProjectRoleActor.GROUP_ROLE_ACTOR_TYPE, "ppu-qa");

            // 1. Validation errors before Jira calls
            assertEquals("VALIDATION_ERROR", w.service.setRoleActors(
                    SetProjectRoleActorsRequest.preview("PPU", Collections.<RoleActorChangeInput>emptyList())).getErrorCode());
            RoleActorChangeInput twoSubjects = RoleActorChangeInput.byUser("ADD", "Tester", "alice");
            twoSubjects.setGroup("ppu-qa");
            assertEquals("VALIDATION_ERROR", w.service.setRoleActors(
                    SetProjectRoleActorsRequest.preview("PPU", Collections.singletonList(twoSubjects))).getErrorCode());

            // 2. Ambiguous role name -> AMBIGUOUS_ROLE
            assertEquals("AMBIGUOUS_ROLE", w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", "DupRole", null, null, null, null)).getErrorCode());

            // 3. REMOVE of inactive user is allowed
            SetProjectRoleActorsResponse pInactive = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("REMOVE", "Tester", "old"))));
            assertEquals("WOULD_CHANGE", pInactive.getStatus());
            SetProjectRoleActorsResponse aInactive = w.service.setRoleActors(
                    SetProjectRoleActorsRequest.apply(pInactive.getPlanId()));
            assertEquals("CHANGED", aInactive.getStatus());
            assertFalse(w.directUserKeys(10001L, 10100L).contains("uk-inactive"));

            // 4. Removing BOTH user and group does NOT emit ACCESS_RETAINED_VIA_GROUP
            SetProjectRoleActorsResponse pBoth = w.service.setRoleActors(SetProjectRoleActorsRequest.preview("PPU",
                    Arrays.asList(
                            RoleActorChangeInput.byUser("REMOVE", "Tester", "alice"),
                            RoleActorChangeInput.byGroup("REMOVE", "Tester", "ppu-qa"))));
            assertFalse(hasWarning(pBoth, RoleActorWarning.CODE_ACCESS_RETAINED_VIA_GROUP));

            // 5. Group lookup failure during REMOVE emits ACCESS_RETENTION_UNKNOWN
            w.groupMembershipFailures.put("ppu-qa", new RuntimeException("LDAP error"));
            SetProjectRoleActorsResponse pUnkRet = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("REMOVE", "Tester", "alice"))));
            assertTrue(hasWarning(pUnkRet, RoleActorWarning.CODE_ACCESS_RETENTION_UNKNOWN));
            w.groupMembershipFailures.remove("ppu-qa");

            // 6. Permission revoked between preview and apply -> FORBIDDEN, 0 writes
            SetProjectRoleActorsResponse pPerm = w.service.setRoleActors(SetProjectRoleActorsRequest.preview(
                    "PPU", Collections.singletonList(RoleActorChangeInput.byUser("ADD", "Tester", "bob"))));
            int writesBeforeForbidden = w.totalWriteCalls();
            w.forbiddenProjects.add(10001L);
            SetProjectRoleActorsResponse aPerm = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(pPerm.getPlanId()));
            assertEquals("FAILED", aPerm.getStatus());
            assertEquals("FORBIDDEN", aPerm.getErrorCode());
            assertEquals(writesBeforeForbidden, w.totalWriteCalls());
            w.forbiddenProjects.remove(10001L);

            // 7. Mid-batch runtime exception -> UNKNOWN + NOT_ATTEMPTED; first row threw -> overall UNKNOWN
            SetProjectRoleActorsResponse pExc = w.service.setRoleActors(SetProjectRoleActorsRequest.preview("PPU",
                    Arrays.asList(
                            RoleActorChangeInput.byUser("ADD", "Tester", "bob"),
                            RoleActorChangeInput.byUser("REMOVE", "Tester", "alice"))));
            w.writeExceptions.put("ADD:10100:" + ProjectRoleActor.USER_ROLE_ACTOR_TYPE + ":uk-u2",
                    new RuntimeException("DB connection lost"));
            SetProjectRoleActorsResponse aExc = w.service.setRoleActors(SetProjectRoleActorsRequest.apply(pExc.getPlanId()));
            assertEquals("UNKNOWN", aExc.getStatus());
            assertEquals(RoleActorChangeRow.STATUS_UNKNOWN, aExc.getRows().get(0).getStatus());
            assertEquals(RoleActorChangeRow.STATUS_NOT_ATTEMPTED, aExc.getRows().get(1).getStatus());
            w.writeExceptions.clear();

            // 8. List-all-roles with user evaluates membership per role (YES and NO)
            ProjectRolesResponse listWithUser = w.service.getProjectRoles(
                    new GetProjectRolesRequest("PPU", null, "alice", null, null, null));
            assertEquals("READ", listWithUser.getStatus());
            ProjectRoleSummary testerSummary = listWithUser.getRoles().stream()
                    .filter(r -> "Tester".equals(r.getName())).findFirst().get();
            assertEquals(RoleMembershipView.EFFECTIVE_YES, testerSummary.getMembership().getEffective());
            ProjectRoleSummary otherSummary = listWithUser.getRoles().stream()
                    .filter(r -> r.getId().equals(10101L)).findFirst().get();
            assertEquals(RoleMembershipView.EFFECTIVE_NO, otherSummary.getMembership().getEffective());
        }
    }

    private static boolean hasWarning(SetProjectRoleActorsResponse response, String code) {
        return findWarning(response, code) != null;
    }

    private static RoleActorWarning findWarning(SetProjectRoleActorsResponse response, String code) {
        if (response.getWarnings() == null) return null;
        for (RoleActorWarning w : response.getWarnings()) {
            if (code.equals(w.getCode())) return w;
        }
        return null;
    }

    private static int countWarnings(SetProjectRoleActorsResponse response, String code) {
        int count = 0;
        if (response.getWarnings() != null) {
            for (RoleActorWarning w : response.getWarnings()) {
                if (code.equals(w.getCode())) count++;
            }
        }
        return count;
    }

    private static void assertNoEmailInJson(Object payload) throws Exception {
        String json = MCP_MAPPER.writeValueAsString(payload);
        assertFalse("email key leaked: " + json, json.contains("\"email\""));
        assertFalse("emailAddress key leaked: " + json, json.contains("\"emailAddress\""));
        assertFalse("secret email value leaked: " + json, json.contains("@secret.invalid"));
    }
}
