package ru.rasulov.common.impl;

import com.atlassian.jira.permission.GlobalPermissionKey;
import com.atlassian.jira.security.GlobalPermissionManager;
import com.atlassian.jira.security.JiraAuthenticationContext;
import com.atlassian.jira.user.ApplicationUser;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import ru.rasulov.common.api.exception.AccessException;
import ru.rasulov.common.impl.settings.ControlSettingsService;

import javax.inject.Inject;
import javax.inject.Named;

/**
 * The service is exported to OSGi and can be called without REST, so it checks the caller itself: a logged-in active
 * Jira administrator (global ADMINISTER permission) who is also allowed by the Control administrator whitelist.
 */
@Named
public class AdministratorGuard {

    private final JiraAuthenticationContext authenticationContext;
    private final GlobalPermissionManager globalPermissionManager;
    private final ControlSettingsService settingsService;

    @Inject
    public AdministratorGuard(@ComponentImport JiraAuthenticationContext authenticationContext,
                              @ComponentImport GlobalPermissionManager globalPermissionManager,
                              ControlSettingsService settingsService) {
        this.authenticationContext = authenticationContext;
        this.globalPermissionManager = globalPermissionManager;
        this.settingsService = settingsService;
    }

    /**
     * @return the current user
     * @throws AccessException the user is anonymous, inactive, lacks ADMINISTER, or is blocked by Control whitelist
     */
    public ApplicationUser requireAdministrator() {
        ApplicationUser user = requireActiveAdmin();
        ControlSettingsService.PolicySnapshot policy = settingsService.readPolicy();
        if (policy.status() == ControlSettingsService.PolicyStatus.CORRUPTED
                || policy.status() == ControlSettingsService.PolicyStatus.UNAVAILABLE) {
            throw new AccessException(
                    "Доступ к Control закрыт: настройки белого списка администраторов недоступны или повреждены.",
                    false);
        }
        if (!policy.isAllowed(user.getKey())) {
            throw new AccessException(
                    "Доступ к Control запрещён: пользователя нет в белом списке Control.",
                    false);
        }
        return user;
    }

    /**
     * Management check for Control settings: requires an active Jira system administrator (both ADMINISTER and
     * SYSTEM_ADMIN) regardless of Control whitelist membership.
     *
     * @return the current system administrator
     * @throws AccessException the user is anonymous, inactive, or lacks ADMINISTER/SYSTEM_ADMIN
     */
    public ApplicationUser requireSystemAdministrator() {
        ApplicationUser user = requireActiveAdmin();
        if (!globalPermissionManager.hasPermission(GlobalPermissionKey.SYSTEM_ADMIN, user)) {
            throw new AccessException("Jira system administrator permission is required.", false);
        }
        return user;
    }

    private ApplicationUser requireActiveAdmin() {
        ApplicationUser user = authenticationContext.getLoggedInUser();
        if (user == null) {
            throw new AccessException("Authentication is required.", true);
        }
        if (!user.isActive()) {
            throw new AccessException("Jira administrator account is inactive.", false);
        }
        if (!globalPermissionManager.hasPermission(GlobalPermissionKey.ADMINISTER, user)) {
            throw new AccessException("Jira administrator permission is required.", false);
        }
        return user;
    }
}
