package ru.rasulov.common.impl.settings;

import com.atlassian.crowd.embedded.api.Group;
import com.atlassian.jira.avatar.Avatar;
import com.atlassian.jira.avatar.AvatarService;
import com.atlassian.jira.issue.fields.screen.FieldScreen;
import com.atlassian.jira.issue.fields.screen.FieldScreenManager;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.api.exception.InvalidRequestException;
import ru.rasulov.common.impl.settings.ControlSettingsService.AdminCandidate;
import ru.rasulov.common.impl.settings.ControlSettingsService.CommentScreenPageState;
import ru.rasulov.common.impl.settings.ControlSettingsService.CommentScreenPageStatus;
import ru.rasulov.common.impl.settings.ControlSettingsService.CommentScreenSnapshot;
import ru.rasulov.common.impl.settings.ControlSettingsService.PageState;
import ru.rasulov.common.impl.settings.ControlSettingsService.PolicySnapshot;
import ru.rasulov.common.impl.settings.ControlSettingsService.PolicyStatus;
import ru.rasulov.common.impl.settings.ControlSettingsService.ScreenOption;
import ru.rasulov.common.impl.settings.ControlSettingsService.ScreenSettingStatus;
import ru.rasulov.common.impl.settings.ControlSettingsService.SettingsValidationException;
import ru.rasulov.common.impl.settings.ControlSettingsService.StorageUnavailableException;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class ControlSettingsServiceTest {

    private PluginSettingsFactory settingsFactory;
    private PluginSettings pluginSettings;
    private GlobalPermissionManager permissions;
    private GroupManager groupManager;
    private UserManager userManager;
    private AvatarService avatarService;
    private FieldScreenManager fieldScreenManager;
    private ControlSettingsService service;

    @Before
    public void setUp() {
        settingsFactory = mock(PluginSettingsFactory.class);
        pluginSettings = mock(PluginSettings.class);
        permissions = mock(GlobalPermissionManager.class);
        groupManager = mock(GroupManager.class);
        userManager = mock(UserManager.class);
        avatarService = mock(AvatarService.class);
        fieldScreenManager = mock(FieldScreenManager.class);
        when(settingsFactory.createGlobalSettings()).thenReturn(pluginSettings);
        when(avatarService.getAvatarURL(any(), any(ApplicationUser.class), any(Avatar.Size.class)))
                .thenReturn(URI.create("/jira/secure/useravatar?size=small"));
        service = new ControlSettingsService(
                settingsFactory, permissions, groupManager, userManager, avatarService, fieldScreenManager);
    }

    private FieldScreen mockScreen(long id, String name) {
        FieldScreen screen = mock(FieldScreen.class);
        when(screen.getId()).thenReturn(id);
        when(screen.getName()).thenReturn(name);
        when(fieldScreenManager.getFieldScreen(id)).thenReturn(screen);
        return screen;
    }

    private ApplicationUser mockUser(String key, String username, String displayName,
                                     boolean active, boolean admin, boolean sysAdmin) {
        ApplicationUser u = mock(ApplicationUser.class);
        when(u.getKey()).thenReturn(key);
        when(u.getName()).thenReturn(username);
        when(u.getDisplayName()).thenReturn(displayName);
        when(u.isActive()).thenReturn(active);
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, u)).thenReturn(admin);
        when(permissions.hasPermission(GlobalPermissionKey.SYSTEM_ADMIN, u)).thenReturn(sysAdmin);
        when(userManager.getUserByKey(key)).thenReturn(u);
        return u;
    }

    private Group mockGroup(String name) {
        Group g = mock(Group.class);
        when(g.getName()).thenReturn(name);
        return g;
    }

    // --- AC-6: Parsing, absence, corruption, failures ---

    @Test
    public void absentSettingMeansDisabledAndAllowsAnyKey() {
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);
        PolicySnapshot policy = service.readPolicy();
        assertEquals(PolicyStatus.ABSENT, policy.status());
        assertFalse(policy.enabled());
        assertTrue(policy.keys().isEmpty());
        assertTrue(policy.isAllowed("JIRAUSER1"));
        verify(pluginSettings, times(1)).get(ControlSettingsService.STORAGE_KEY);
        verifyNoInteractions(groupManager, userManager);
    }

    @Test
    public void validJsonV1ParsesEnabledAndDisabledPolicies() {
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\",\"JIRAUSER2\"]}");
        PolicySnapshot enabled = service.readPolicy();
        assertEquals(PolicyStatus.VALID, enabled.status());
        assertTrue(enabled.enabled());
        assertEquals(Arrays.asList("JIRAUSER1", "JIRAUSER2"), enabled.keys());
        assertTrue(enabled.isAllowed("JIRAUSER1"));
        assertFalse(enabled.isAllowed("JIRAUSER3"));

        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":false,\"keys\":[]}");
        PolicySnapshot disabled = service.readPolicy();
        assertEquals(PolicyStatus.VALID, disabled.status());
        assertFalse(disabled.enabled());
        assertTrue(disabled.isAllowed("JIRAUSER3"));
    }

    @Test
    public void malformedOrSchemaViolatingValuesAreCorruptedAndFailClosed() {
        Object[] corruptedValues = new Object[] {
                12345,
                Collections.singletonMap("v", 1),
                "",
                "not-json",
                "null",
                "[]",
                "{}",
                "{\"v\":1,\"enabled\":false}",
                "{\"v\":1,\"enabled\":false,\"keys\":[],\"extra\":1}",
                "{\"v\":1,\"v\":1,\"enabled\":false,\"keys\":[]}",
                "{\"v\":2,\"enabled\":false,\"keys\":[]}",
                "{\"v\":\"1\",\"enabled\":false,\"keys\":[]}",
                "{\"v\":1.0,\"enabled\":false,\"keys\":[]}",
                "{\"v\":1,\"enabled\":\"true\",\"keys\":[\"k1\"]}",
                "{\"v\":1,\"enabled\":true,\"keys\":\"k1\"}",
                "{\"v\":1,\"enabled\":true,\"keys\":[123]}",
                "{\"v\":1,\"enabled\":true,\"keys\":[\"\"]}",
                "{\"v\":1,\"enabled\":true,\"keys\":[\"   \"]}",
                "{\"v\":1,\"enabled\":true,\"keys\":[null]}",
                "{\"v\":1,\"enabled\":true,\"keys\":[]}",
                "{\"v\":1,\"enabled\":false,\"keys\":[]} trailing",
                "{\"v\":1,\"enabled\":false,\"keys\":[]}{\"v\":1,\"enabled\":false,\"keys\":[]}"
        };
        for (Object raw : corruptedValues) {
            when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(raw);
            PolicySnapshot policy = service.readPolicy();
            assertEquals("Expected CORRUPTED for: " + raw, PolicyStatus.CORRUPTED, policy.status());
            assertFalse("Must fail-closed for: " + raw, policy.isAllowed("k1"));
        }
    }

    @Test
    public void salReadExceptionReturnsUnavailableAndFailsClosed() {
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenThrow(new RuntimeException("DB error"));
        PolicySnapshot policy = service.readPolicy();
        assertEquals(PolicyStatus.UNAVAILABLE, policy.status());
        assertFalse(policy.isAllowed("JIRAUSER1"));
    }

    @Test
    public void savedPolicyIsVisibleOnSameAndRecreatedServiceInstanceWithoutRestart() {
        Map<String, Object> backing = new HashMap<>();
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenAnswer(inv -> backing.get(ControlSettingsService.STORAGE_KEY));
        when(pluginSettings.put(eq(ControlSettingsService.STORAGE_KEY), any()))
                .thenAnswer(inv -> backing.put(ControlSettingsService.STORAGE_KEY, inv.getArgument(1)));

        ApplicationUser sysAdmin = mockUser("JIRAUSER1", "sysadmin", "Sys Admin", true, true, true);
        service.save(sysAdmin, true, Collections.singletonList("JIRAUSER1"));

        assertTrue(service.readPolicy().enabled());
        assertTrue(service.readPolicy().isAllowed("JIRAUSER1"));
        assertFalse(service.readPolicy().isAllowed("JIRAUSER2"));

        ControlSettingsService recreated = new ControlSettingsService(
                settingsFactory, permissions, groupManager, userManager, avatarService);
        assertEquals(PolicyStatus.VALID, recreated.readPolicy().status());
        assertTrue(recreated.readPolicy().enabled());
        assertEquals(Collections.singletonList("JIRAUSER1"), recreated.readPolicy().keys());
    }

    @Test
    public void concurrentSavesNeverMixModeAndKeysLastSuccessfulWriteWinsWhole() throws Exception {
        AtomicReference<Object> stored = new AtomicReference<>(null);
        CountDownLatch firstEnteredPut = new CountDownLatch(1);
        CountDownLatch allowFirstToFinish = new CountDownLatch(1);

        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenAnswer(inv -> stored.get());
        when(pluginSettings.put(eq(ControlSettingsService.STORAGE_KEY), any())).thenAnswer(inv -> {
            String value = inv.getArgument(1);
            if (value.contains("\"JIRAUSER1\"") && value.contains("\"enabled\":true")) {
                firstEnteredPut.countDown();
                allowFirstToFinish.await(5, TimeUnit.SECONDS);
            }
            stored.set(value);
            return null;
        });

        ApplicationUser sys1 = mockUser("JIRAUSER1", "sys1", "Sys 1", true, true, true);
        ApplicationUser sys2 = mockUser("JIRAUSER2", "sys2", "Sys 2", true, true, true);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<PolicySnapshot> f1 = pool.submit(() -> service.save(sys1, true, Collections.singletonList("JIRAUSER1")));
            assertTrue(firstEnteredPut.await(5, TimeUnit.SECONDS));
            Future<PolicySnapshot> f2 = pool.submit(() -> service.save(sys2, false, Collections.singletonList("JIRAUSER2")));
            f2.get(5, TimeUnit.SECONDS);
            allowFirstToFinish.countDown();
            f1.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // First call wrote last -> whole snapshot must be (enabled=true, keys=[JIRAUSER1]), never mixed
        PolicySnapshot finalPolicy = service.readPolicy();
        assertEquals(PolicyStatus.VALID, finalPolicy.status());
        assertTrue(finalPolicy.enabled());
        assertEquals(Collections.singletonList("JIRAUSER1"), finalPolicy.keys());
    }

    // --- AC-4: Candidate search and page state ---

    @Test
    public void searchUnionsAdminAndSysAdminGroupsDeduplicatesFiltersAndFindsBeyondFirst20() {
        Group gAdmin = mockGroup("jira-administrators");
        Group gSys = mockGroup("jira-system-administrators");
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.ADMINISTER))
                .thenReturn(Collections.singletonList(gAdmin));
        when(permissions.getGroupsWithPermission(GlobalPermissionKey.SYSTEM_ADMIN))
                .thenReturn(Arrays.asList(gAdmin, gSys));

        List<ApplicationUser> adminMembers = new ArrayList<>();
        for (int i = 1; i <= 22; i++) {
            String num = String.format("%02d", i);
            adminMembers.add(mockUser("K" + num, "admin" + num, "Admin User " + num, true, true, false));
        }
        ApplicationUser targetBeyond20 = mockUser("KZ99", "ztarget", "Special Match User", true, true, false);
        ApplicationUser inactive = mockUser("KINACT", "ztarget-inact", "Special Inactive", false, true, false);
        ApplicationUser revoked = mockUser("KREV", "ztarget-rev", "Special Revoked", true, false, false);
        adminMembers.add(targetBeyond20);
        adminMembers.add(inactive);
        adminMembers.add(revoked);

        ApplicationUser sysOnly = mockUser("KSYS", "aa_sys", "Alpha SysAdmin", true, true, true);
        ApplicationUser dupMember = adminMembers.get(0);

        when(groupManager.getUsersInGroup("jira-administrators", Boolean.FALSE)).thenReturn(adminMembers);
        when(groupManager.getUsersInGroup("jira-system-administrators", Boolean.FALSE))
                .thenReturn(Arrays.asList(sysOnly, dupMember));

        ApplicationUser viewer = sysOnly;

        // Empty query -> first 20 sorted by username then key
        List<AdminCandidate> top20 = service.searchAdmins(viewer, "");
        assertEquals(20, top20.size());
        assertEquals("aa_sys", top20.get(0).username());
        assertEquals("admin01", top20.get(1).username());

        // Substring query matching beyond first 20, case-insensitive, excluding inactive and non-admin
        List<AdminCandidate> matched = service.searchAdmins(viewer, "SPECIAL");
        assertEquals(1, matched.size());
        assertEquals("KZ99", matched.get(0).key());
        assertEquals("ztarget", matched.get(0).username());
        assertEquals("Special Match User", matched.get(0).displayName());
        assertNotNull(matched.get(0).avatarUrl());
        assertTrue(matched.get(0).valid());
    }

    @Test
    public void loadPageStateResolvesAllSavedKeysRegardlessOfLimitAndMarksInvalidEntries() {
        ApplicationUser validAdmin = mockUser("K1", "alice", "Alice", true, true, false);
        mockUser("K2", "inactive", "Inactive Admin", false, true, false);
        mockUser("K3", "revoked", "Revoked Admin", true, false, false);
        when(userManager.getUserByKey("K4")).thenReturn(null);

        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"K1\",\"K2\",\"K3\",\"K4\"]}");

        PageState state = service.loadPageState(validAdmin);
        assertEquals(PolicyStatus.VALID, state.status());
        assertTrue(state.enabled());
        assertEquals(4, state.selected().size());
        assertTrue(state.selected().get(0).valid());
        assertFalse(state.selected().get(1).valid());
        assertFalse(state.selected().get(2).valid());
        assertFalse(state.selected().get(3).valid());
    }

    @Test
    public void loadPageStateReportsCorruptedAndUnavailableWithoutFakingDisabled() {
        ApplicationUser viewer = mockUser("KSYS", "sys", "Sys", true, true, true);

        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn("{bad");
        PageState corrupted = service.loadPageState(viewer);
        assertEquals(PolicyStatus.CORRUPTED, corrupted.status());

        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenThrow(new RuntimeException("SAL down"));
        PageState unavailable = service.loadPageState(viewer);
        assertEquals(PolicyStatus.UNAVAILABLE, unavailable.status());
    }

    // --- AC-5: Save validation, cleanup on disable, corrupted replacement, SAL read/write failure ---

    @Test
    public void saveEnabledRejectsEmptyMissingSelfUnknownInactiveOrRevokedKeysWithoutWriting() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        mockUser("KOTHER", "other", "Other", true, true, false);
        mockUser("KINACT", "inact", "Inact", false, true, false);
        mockUser("KREV", "rev", "Rev", true, false, false);
        when(userManager.getUserByKey("KUNKNOWN")).thenReturn(null);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);

        List<List<String>> invalidSets = Arrays.asList(
                Collections.emptyList(),
                Collections.singletonList("KOTHER"),
                Arrays.asList("KSYS", "KUNKNOWN"),
                Arrays.asList("KSYS", "KINACT"),
                Arrays.asList("KSYS", "KREV")
        );
        for (List<String> keys : invalidSets) {
            try {
                service.save(sys, true, keys);
                fail("Expected InvalidRequestException for keys: " + keys);
            } catch (InvalidRequestException expected) {
                assertNotNull(expected.getMessage());
            }
        }
        verify(pluginSettings, never()).put(any(), any());
    }

    @Test
    public void saveEnabledDeduplicatesValidKeysAndReplacesCorruptedRecord() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        mockUser("K1", "admin1", "Admin 1", true, true, false);
        Map<String, Object> backing = new HashMap<>();
        backing.put(ControlSettingsService.STORAGE_KEY, "{corrupted-record");
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenAnswer(inv -> backing.get(ControlSettingsService.STORAGE_KEY));
        when(pluginSettings.put(eq(ControlSettingsService.STORAGE_KEY), any()))
                .thenAnswer(inv -> backing.put(ControlSettingsService.STORAGE_KEY, inv.getArgument(1)));

        PolicySnapshot saved = service.save(sys, true, Arrays.asList("KSYS", "K1", "KSYS"));
        assertEquals(PolicyStatus.VALID, saved.status());
        assertTrue(saved.enabled());
        assertEquals(Arrays.asList("KSYS", "K1"), saved.keys());
        assertTrue(service.readPolicy().isAllowed("KSYS"));
        assertTrue(service.readPolicy().isAllowed("K1"));
    }

    @Test
    public void saveDisabledStripsInvalidKeysWithoutErrorEvenWhenResultIsEmpty() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        mockUser("KVALID", "valid", "Valid", true, true, false);
        mockUser("KINACT", "inact", "Inact", false, true, false);
        mockUser("KREV", "rev", "Rev", true, false, false);
        when(userManager.getUserByKey("KMISSING")).thenReturn(null);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);

        PolicySnapshot mixed = service.save(sys, false,
                Arrays.asList("KVALID", "KINACT", "KREV", "KMISSING", "KVALID"));
        assertFalse(mixed.enabled());
        assertEquals(Collections.singletonList("KVALID"), mixed.keys());

        PolicySnapshot allInvalid = service.save(sys, false, Arrays.asList("KINACT", "KMISSING"));
        assertFalse(allInvalid.enabled());
        assertTrue(allInvalid.keys().isEmpty());
    }

    @Test
    public void saveRefusesToWriteWhenSalReadFailsAndThrowsOnWriteFailure() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);

        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenThrow(new RuntimeException("SAL read error"));
        try {
            service.save(sys, true, Collections.singletonList("KSYS"));
            fail("Expected StorageUnavailableException on SAL read failure");
        } catch (StorageUnavailableException expected) {
            assertNotNull(expected.getMessage());
        }
        verify(pluginSettings, never()).put(any(), any());

        reset(pluginSettings);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);
        when(pluginSettings.put(eq(ControlSettingsService.STORAGE_KEY), any()))
                .thenThrow(new RuntimeException("SAL write error"));
        try {
            service.save(sys, true, Collections.singletonList("KSYS"));
            fail("Expected StorageUnavailableException on SAL write failure");
        } catch (StorageUnavailableException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void saveRejectsNonSysAdminAndDoesNotStripKeysOnDirectoryFailure() {
        ApplicationUser plainAdmin = mockUser("KADMIN", "admin", "Admin", true, true, false);
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);

        try {
            service.save(plainAdmin, false, Collections.emptyList());
            fail("Expected AccessException for plain admin");
        } catch (AccessException expected) {
            assertFalse(expected.isAnonymous());
        }
        verify(pluginSettings, never()).put(any(), any());

        when(userManager.getUserByKey("KDIRERR")).thenThrow(new RuntimeException("LDAP timeout"));
        try {
            service.save(sys, false, Collections.singletonList("KDIRERR"));
            fail("Expected directory failure to abort save without stripping key");
        } catch (RuntimeException expected) {
            assertEquals("LDAP timeout", expected.getMessage());
        }
        verify(pluginSettings, never()).put(any(), any());
    }

    @Test
    public void loadPageStateReturnsMoreThanSearchLimitSavedKeys() {
        ApplicationUser viewer = mockUser("KSYS", "sys", "Sys", true, true, true);
        StringBuilder keysJson = new StringBuilder();
        for (int i = 1; i <= 25; i++) {
            String key = String.format("K%02d", i);
            mockUser(key, "user" + i, "User " + i, true, true, false);
            if (i > 1) {
                keysJson.append(',');
            }
            keysJson.append('"').append(key).append('"');
        }
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[" + keysJson + "]}");

        PageState state = service.loadPageState(viewer);
        assertEquals(PolicyStatus.VALID, state.status());
        assertEquals(25, state.selected().size());
    }

    // --- GH-66: comment_required screen setting ---

    @Test
    public void readCommentRequiredScreenHandlesAbsentValidCorruptedAndUnavailable() {
        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn(null);
        CommentScreenSnapshot absent = service.readCommentRequiredScreen();
        assertEquals(ScreenSettingStatus.ABSENT, absent.status());
        assertNull(absent.screenId());
        assertNull(absent.rawValue());

        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn("10200");
        CommentScreenSnapshot valid = service.readCommentRequiredScreen();
        assertEquals(ScreenSettingStatus.VALID, valid.status());
        assertEquals(Long.valueOf(10200L), valid.screenId());
        assertEquals("10200", valid.rawValue());

        for (Object bad : Arrays.<Object>asList("", " ", "0", "-5", "010", "10.5", "abc", " 10 ",
                "9999999999999999999999", Integer.valueOf(10200))) {
            when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn(bad);
            CommentScreenSnapshot corrupted = service.readCommentRequiredScreen();
            assertEquals("Expected CORRUPTED for " + bad, ScreenSettingStatus.CORRUPTED, corrupted.status());
            assertNull(corrupted.screenId());
        }

        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY))
                .thenThrow(new RuntimeException("SAL down"));
        CommentScreenSnapshot unavailable = service.readCommentRequiredScreen();
        assertEquals(ScreenSettingStatus.UNAVAILABLE, unavailable.status());
        assertNull(unavailable.screenId());
    }

    @Test
    public void loadCommentScreenPageStateResolvesExistingMissingCorruptedAndUnavailable() {
        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn(null);
        assertEquals(CommentScreenPageStatus.ABSENT, service.loadCommentScreenPageState().status());

        mockScreen(15L, "Comment Transition Screen");
        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn("15");
        CommentScreenPageState valid = service.loadCommentScreenPageState();
        assertEquals(CommentScreenPageStatus.VALID, valid.status());
        assertEquals(Long.valueOf(15L), valid.screenId());
        assertEquals("Comment Transition Screen", valid.screenName());

        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn("999");
        when(fieldScreenManager.getFieldScreen(999L)).thenReturn(null);
        CommentScreenPageState missing = service.loadCommentScreenPageState();
        assertEquals(CommentScreenPageStatus.MISSING, missing.status());
        assertEquals(Long.valueOf(999L), missing.screenId());
        assertNull(missing.screenName());

        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY)).thenReturn("not-a-number");
        CommentScreenPageState corrupted = service.loadCommentScreenPageState();
        assertEquals(CommentScreenPageStatus.CORRUPTED, corrupted.status());
        assertEquals("not-a-number", corrupted.rawValue());

        when(pluginSettings.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY))
                .thenThrow(new RuntimeException("SAL down"));
        assertEquals(CommentScreenPageStatus.UNAVAILABLE, service.loadCommentScreenPageState().status());
    }

    @Test
    public void searchScreensFiltersByNameAndIdSortsByNameThenIdAndCapsAt20() {
        List<FieldScreen> all = new ArrayList<>();
        all.add(mockScreen(50L, "beta screen"));
        all.add(mockScreen(30L, "Alpha Screen"));
        all.add(mockScreen(10L, "alpha screen"));
        for (int i = 1; i <= 25; i++) {
            all.add(mockScreen(1000L + i, String.format("Screen %02d", i)));
        }
        when(fieldScreenManager.getFieldScreens()).thenReturn(all);

        List<ScreenOption> empty = service.searchScreens("");
        assertEquals(20, empty.size());
        assertEquals(10L, empty.get(0).id());
        assertEquals(30L, empty.get(1).id());
        assertEquals(50L, empty.get(2).id());

        List<ScreenOption> byName = service.searchScreens("ALPHA");
        assertEquals(2, byName.size());
        assertEquals(10L, byName.get(0).id());
        assertEquals(30L, byName.get(1).id());

        List<ScreenOption> byId = service.searchScreens("1025");
        assertEquals(1, byId.size());
        assertEquals(1025L, byId.get(0).id());
        assertEquals("Screen 25", byId.get(0).name());
    }

    @Test
    public void saveCommentRequiredScreenValidatesSavesClearsAndEnforcesSysAdmin() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        ApplicationUser plainAdmin = mockUser("KADMIN", "admin", "Admin", true, true, false);
        mockScreen(42L, "Comment Screen");

        CommentScreenSnapshot saved = service.saveCommentRequiredScreen(sys, "42");
        assertEquals(ScreenSettingStatus.VALID, saved.status());
        assertEquals(Long.valueOf(42L), saved.screenId());
        verify(pluginSettings).put(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY, "42");

        CommentScreenSnapshot cleared = service.saveCommentRequiredScreen(sys, "");
        assertEquals(ScreenSettingStatus.ABSENT, cleared.status());
        verify(pluginSettings).remove(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY);

        reset(pluginSettings);
        for (String bad : Arrays.asList("0", "-1", "abc", "042", "99999")) {
            try {
                service.saveCommentRequiredScreen(sys, bad);
                fail("Expected SettingsValidationException for: " + bad);
            } catch (SettingsValidationException expected) {
                assertTrue(expected.i18nSuffix().startsWith("commentScreen.error."));
            }
        }
        verify(pluginSettings, never()).put(any(), any());
        verify(pluginSettings, never()).remove(any());

        try {
            service.saveCommentRequiredScreen(plainAdmin, "42");
            fail("Expected AccessException for regular admin");
        } catch (AccessException expected) {
            assertFalse(expected.isAnonymous());
        }
        verify(pluginSettings, never()).put(any(), any());
    }

    @Test
    public void whitelistAndCommentScreenSettingsAreIndependentInBothDirections() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        mockScreen(42L, "Comment Screen");
        Map<String, Object> store = new HashMap<>();
        when(pluginSettings.get(any(String.class))).thenAnswer(inv -> store.get(inv.getArgument(0)));
        when(pluginSettings.put(any(String.class), any())).thenAnswer(inv -> store.put(inv.getArgument(0), inv.getArgument(1)));
        when(pluginSettings.remove(any(String.class))).thenAnswer(inv -> store.remove(inv.getArgument(0)));

        service.save(sys, true, Collections.singletonList("KSYS"));
        String whitelistBefore = (String) store.get(ControlSettingsService.STORAGE_KEY);
        assertNotNull(whitelistBefore);

        service.saveCommentRequiredScreen(sys, "42");
        assertEquals(whitelistBefore, store.get(ControlSettingsService.STORAGE_KEY));
        assertEquals("42", store.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));

        service.save(sys, false, Collections.emptyList());
        assertEquals("42", store.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));

        service.saveCommentRequiredScreen(sys, "");
        assertNull(store.get(ControlSettingsService.COMMENT_REQUIRED_SCREEN_KEY));
        assertNotNull(store.get(ControlSettingsService.STORAGE_KEY));
    }

    @Test
    public void saveCommentRequiredScreenRejectsNullWithoutClearing() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        try {
            service.saveCommentRequiredScreen(sys, null);
            fail("Expected SettingsValidationException for null screenId");
        } catch (SettingsValidationException expected) {
            assertEquals("commentScreen.error.invalidId", expected.i18nSuffix());
        }
        verify(pluginSettings, never()).remove(any());
        verify(pluginSettings, never()).put(any(), any());
    }

    @Test
    public void saveCommentRequiredScreenRejectsWhitespaceWithoutClearing() {
        ApplicationUser sys = mockUser("KSYS", "sys", "Sys", true, true, true);
        mockScreen(42L, "Comment Screen");
        for (String bad : Arrays.asList(" ", "\t", "  \r\n ", " 42 ")) {
            try {
                service.saveCommentRequiredScreen(sys, bad);
                fail("Expected SettingsValidationException for whitespace screenId: '" + bad + "'");
            } catch (SettingsValidationException expected) {
                assertEquals("commentScreen.error.invalidId", expected.i18nSuffix());
            }
        }
        verify(pluginSettings, never()).remove(any());
        verify(pluginSettings, never()).put(any(), any());
    }
}
