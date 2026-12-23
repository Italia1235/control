package ru.rasulov.common.impl;

import com.atlassian.jira.avatar.AvatarService;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.groups.GroupManager;
import com.atlassian.jira.user.util.UserManager;
import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import ru.rasulov.common.impl.settings.ControlSettingsService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Test helper providing a {@link ControlSettingsService} backed by empty SAL PluginSettings (whitelist disabled).
 */
public final class TestControlSettings {
    private TestControlSettings() {
    }

    public static ControlSettingsService disabled() {
        PluginSettingsFactory factory = mock(PluginSettingsFactory.class);
        PluginSettings settings = mock(PluginSettings.class);
        when(factory.createGlobalSettings()).thenReturn(settings);
        return new ControlSettingsService(
                factory,
                mock(GlobalPermissionManager.class),
                mock(GroupManager.class),
                mock(UserManager.class),
                mock(AvatarService.class));
    }
}
