package ru.rasulov.common.impl;

import com.atlassian.jira.avatar.AvatarService;
import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import org.junit.Before;
import org.junit.Test;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.settings.ControlSettingsService;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class AdministratorGuardTest {

    private JiraAuthenticationContext auth;
    private GlobalPermissionManager permissions;
    private PluginSettingsFactory settingsFactory;
    private PluginSettings pluginSettings;
    private GroupManager groupManager;
    private UserManager userManager;
    private AvatarService avatarService;
    private ControlSettingsService settingsService;
    private AdministratorGuard guard;

    @Before
    public void setUp() {
        auth = mock(JiraAuthenticationContext.class);
        permissions = mock(GlobalPermissionManager.class);
        settingsFactory = mock(PluginSettingsFactory.class);
        pluginSettings = mock(PluginSettings.class);
        groupManager = mock(GroupManager.class);
        userManager = mock(UserManager.class);
        avatarService = mock(AvatarService.class);
        when(settingsFactory.createGlobalSettings()).thenReturn(pluginSettings);
        settingsService = new ControlSettingsService(
                settingsFactory, permissions, groupManager, userManager, avatarService);
        guard = new AdministratorGuard(auth, permissions, settingsService);
    }

    private ApplicationUser user(String key, String username, boolean active, boolean admin, boolean sysAdmin) {
        ApplicationUser u = mock(ApplicationUser.class);
        when(u.getKey()).thenReturn(key);
        when(u.getName()).thenReturn(username);
        when(u.getDisplayName()).thenReturn(username);
        when(u.isActive()).thenReturn(active);
        when(permissions.hasPermission(GlobalPermissionKey.ADMINISTER, u)).thenReturn(admin);
        when(permissions.hasPermission(GlobalPermissionKey.SYSTEM_ADMIN, u)).thenReturn(sysAdmin);
        return u;
    }

    @Test
    public void anonymousGetsAccessExceptionWithAnonymousTrueWithoutReadingSettings() {
        when(auth.getLoggedInUser()).thenReturn(null);
        try {
            guard.requireAdministrator();
            fail("Expected AccessException");
        } catch (AccessException e) {
            assertTrue(e.isAnonymous());
        }
        verifyNoInteractions(settingsFactory, pluginSettings);
    }

    @Test
    public void userWithoutAdministerIsDeniedBeforeReadingSettingsEvenIfKeyIsWhitelisted() {
        ApplicationUser nonAdmin = user("JIRAUSER1", "bob", true, false, false);
        when(auth.getLoggedInUser()).thenReturn(nonAdmin);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");
        try {
            guard.requireAdministrator();
            fail("Expected AccessException");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }
        verifyNoInteractions(settingsFactory, pluginSettings);
    }

    @Test
    public void inactiveAdminIsDeniedEvenWhenWhitelistIsDisabledAndBeforeReadingSettings() {
        ApplicationUser inactiveAdmin = user("JIRAUSER2", "alice", false, true, true);
        when(auth.getLoggedInUser()).thenReturn(inactiveAdmin);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);
        try {
            guard.requireAdministrator();
            fail("Expected AccessException");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }
        verifyNoInteractions(settingsFactory, pluginSettings);
    }

    @Test
    public void activeAdminAndSysAdminPassWhenWhitelistIsDisabled() {
        ApplicationUser admin = user("JIRAUSER1", "admin1", true, true, false);
        ApplicationUser sysAdmin = user("JIRAUSER2", "sys1", true, true, true);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);

        when(auth.getLoggedInUser()).thenReturn(admin);
        assertSame(admin, guard.requireAdministrator());

        when(auth.getLoggedInUser()).thenReturn(sysAdmin);
        assertSame(sysAdmin, guard.requireAdministrator());

        verify(pluginSettings, times(2)).get(ControlSettingsService.STORAGE_KEY);
        verifyNoInteractions(groupManager, userManager);
    }

    @Test
    public void enabledWhitelistAllowsListedMembersAndDeniesExcludedAdminsIncludingSysAdmin() {
        ApplicationUser listedAdmin = user("JIRAUSER1", "admin1", true, true, false);
        ApplicationUser excludedAdmin = user("JIRAUSER2", "admin2", true, true, false);
        ApplicationUser excludedSysAdmin = user("JIRAUSER3", "sys1", true, true, true);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");

        when(auth.getLoggedInUser()).thenReturn(listedAdmin);
        assertSame(listedAdmin, guard.requireAdministrator());

        when(auth.getLoggedInUser()).thenReturn(excludedAdmin);
        try {
            guard.requireAdministrator();
            fail("Expected AccessException for excluded admin");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
            assertTrue("Expected whitelist reason in message, got: " + e.getMessage(),
                    e.getMessage().contains("нет в белом списке Control"));
        }

        when(auth.getLoggedInUser()).thenReturn(excludedSysAdmin);
        try {
            guard.requireAdministrator();
            fail("Expected AccessException for excluded sysadmin");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
            assertTrue("Expected whitelist reason in message, got: " + e.getMessage(),
                    e.getMessage().contains("нет в белом списке Control"));
        }
    }

    @Test
    public void identityFollowsUserKeyAcrossRenameAndDoesNotInheritOldUsername() {
        ApplicationUser renamedSameKey = user("JIRAUSER1", "alice-renamed", true, true, false);
        ApplicationUser newKeyOldUsername = user("JIRAUSER99", "alice", true, true, false);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");

        when(auth.getLoggedInUser()).thenReturn(renamedSameKey);
        assertSame(renamedSameKey, guard.requireAdministrator());

        when(auth.getLoggedInUser()).thenReturn(newKeyOldUsername);
        try {
            guard.requireAdministrator();
            fail("Expected AccessException for new key reusing old username");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }
    }

    @Test
    public void policyIsReReadOnEveryCheckWithoutCachingAndFailClosedOnCorruptionOrReadError() {
        ApplicationUser admin = user("JIRAUSER2", "admin2", true, true, false);
        when(auth.getLoggedInUser()).thenReturn(admin);

        // 1st check: disabled -> allowed
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn(null);
        assertSame(admin, guard.requireAdministrator());

        // 2nd check: enabled without admin -> denied
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");
        try {
            guard.requireAdministrator();
            fail("Expected AccessException after enabling");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }

        // 3rd check: corrupted -> denied (fail-closed)
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenReturn("{corrupted");
        try {
            guard.requireAdministrator();
            fail("Expected AccessException on corrupted policy");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }

        // 4th check: SAL read failure -> denied (fail-closed)
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY)).thenThrow(new RuntimeException("SAL down"));
        try {
            guard.requireAdministrator();
            fail("Expected AccessException on SAL failure");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }

        verify(pluginSettings, times(4)).get(ControlSettingsService.STORAGE_KEY);
        verifyNoInteractions(groupManager, userManager);
    }

    @Test
    public void requireSystemAdministratorAllowsSysAdminOutsideWhitelistAndRejectsRegularAdminInsideWhitelist() {
        ApplicationUser sysAdminOutside = user("JIRAUSER3", "sys1", true, true, true);
        ApplicationUser regularAdminInside = user("JIRAUSER1", "admin1", true, true, false);
        ApplicationUser inactiveSysAdmin = user("JIRAUSER4", "sys2", false, true, true);
        when(pluginSettings.get(ControlSettingsService.STORAGE_KEY))
                .thenReturn("{\"v\":1,\"enabled\":true,\"keys\":[\"JIRAUSER1\"]}");

        when(auth.getLoggedInUser()).thenReturn(sysAdminOutside);
        assertSame(sysAdminOutside, guard.requireSystemAdministrator());

        when(auth.getLoggedInUser()).thenReturn(regularAdminInside);
        try {
            guard.requireSystemAdministrator();
            fail("Expected AccessException for regular admin");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }

        when(auth.getLoggedInUser()).thenReturn(inactiveSysAdmin);
        try {
            guard.requireSystemAdministrator();
            fail("Expected AccessException for inactive sysadmin");
        } catch (AccessException e) {
            assertFalse(e.isAnonymous());
        }

        when(auth.getLoggedInUser()).thenReturn(null);
        try {
            guard.requireSystemAdministrator();
            fail("Expected AccessException for anonymous");
        } catch (AccessException e) {
            assertTrue(e.isAnonymous());
        }

        verifyNoInteractions(settingsFactory, pluginSettings);
    }
}
