package ru.rasulov.common.impl.lookup;

import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import ru.rasulov.common.api.LookupService;
import ru.rasulov.common.api.dto.GroundingDtos;
import ru.rasulov.common.api.dto.IssueTypeListResponse;
import ru.rasulov.common.api.dto.ProjectListResponse;
import ru.rasulov.common.impl.AdministratorGuard;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.List;

/** Permission check, then the catalogs. */
@ExportAsService(LookupService.class)
@Named
public class LookupServiceImpl implements LookupService {

    private final AdministratorGuard administratorGuard;
    private final ProjectCatalog projectCatalog;
    private final IssueTypeCatalog issueTypeCatalog;
    private final GroundingCatalog groundingCatalog;

    @Inject
    public LookupServiceImpl(AdministratorGuard administratorGuard, ProjectCatalog projectCatalog,
                             IssueTypeCatalog issueTypeCatalog, GroundingCatalog groundingCatalog) {
        this.administratorGuard = administratorGuard;
        this.projectCatalog = projectCatalog;
        this.issueTypeCatalog = issueTypeCatalog;
        this.groundingCatalog = groundingCatalog;
    }

    @Override
    public ProjectListResponse listProjects(String query, Integer limit) {
        administratorGuard.requireAdministrator();
        return projectCatalog.list(query, limit);
    }

    @Override
    public IssueTypeListResponse listIssueTypes(String query, Integer limit) {
        administratorGuard.requireAdministrator();
        return issueTypeCatalog.list(query, limit);
    }

    @Override
    public GroundingDtos.PriorityList listPriorities(String query, Integer limit, String project) {
        administratorGuard.requireAdministrator();
        return groundingCatalog.priorities(query, limit, project);
    }

    @Override
    public GroundingDtos.IssueLinkTypeList listIssueLinkTypes(String query, Integer limit) {
        administratorGuard.requireAdministrator();
        return groundingCatalog.issueLinkTypes(query, limit);
    }

    @Override
    public GroundingDtos.IssueEventList listIssueEvents(String query, Integer limit) {
        administratorGuard.requireAdministrator();
        return groundingCatalog.issueEvents(query, limit);
    }

    @Override
    public GroundingDtos.PrincipalLookup lookupPrincipals(List<String> usernames, List<String> groups,
                                                          List<String> projectRoles) {
        administratorGuard.requireAdministrator();
        return groundingCatalog.principals(usernames, groups, projectRoles);
    }
}
