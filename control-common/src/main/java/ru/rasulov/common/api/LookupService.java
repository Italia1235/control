package ru.rasulov.common.api;

import ru.rasulov.common.api.dto.GroundingDtos;
import ru.rasulov.common.api.dto.IssueTypeListResponse;
import ru.rasulov.common.api.dto.ProjectListResponse;
import ru.rasulov.common.api.exception.AccessException;

import java.util.List;

/**
 * Transport-independent lookups that turn the user's words into the projects and issue types Jira knows, for every
 * feature that has to name them (contexts of a field, workflow schemes, ...).
 * <p>
 * All operations require the global {@code ADMINISTER} permission of the current user. Limits are in
 * {@link LookupLimits}.
 */
public interface LookupService {

    /**
     * Finds active projects whose key or name contains {@code query}, to turn the user's words into project keys.
     *
     * @param query substring of key or name, ignoring case; {@code null} or blank lists everything
     * @param limit how many to return; {@code null} means {@link LookupLimits#DEFAULT_PROJECT_LIST_SIZE}
     * @throws AccessException the current user is anonymous or not a Jira administrator
     */
    ProjectListResponse listProjects(String query, Integer limit);

    /**
     * Finds issue types in the current user's Jira locale, sub-task types included.
     *
     * @param query case-insensitive substring of id, original or translated name/description; blank or null lists all
     * @param limit how many to return; {@code null} means {@link LookupLimits#DEFAULT_REFERENCE_LIST_SIZE}
     * @throws AccessException the current user is anonymous or not a Jira administrator
     */
    IssueTypeListResponse listIssueTypes(String query, Integer limit);

    /**
     * Priorities of Jira (global, or filtered by {@code project}'s Priority Scheme when {@code project} is given)
     * whose id or name contains {@code query}.
     *
     * @param limit explicit limit must be 1..100; {@code null} means {@link LookupLimits#DEFAULT_REFERENCE_LIST_SIZE}
     * @param project optional Jira project key; when non-blank, restricts to that project's Priority Scheme
     * @throws ru.rasulov.common.api.exception.InvalidRequestException the limit is out of range or project is unknown
     * @throws AccessException the current user is anonymous or not a Jira administrator
     */
    GroundingDtos.PriorityList listPriorities(String query, Integer limit, String project);

    default GroundingDtos.PriorityList listPriorities(String query, Integer limit) {
        return listPriorities(query, limit, null);
    }

    /** Issue link types (system ones included) and whether linking is enabled; same query and limit rules. */
    GroundingDtos.IssueLinkTypeList listIssueLinkTypes(String query, Integer limit);

    /** Event types by id or name; {@code id} is the {@code eventTypeId}; same query and limit rules. */
    GroundingDtos.IssueEventList listIssueEvents(String query, Integer limit);

    /**
     * Whether explicitly named logins, groups and project roles exist (and logins are active), in request order.
     *
     * @throws ru.rasulov.common.api.exception.InvalidRequestException none or more than
     *         {@link LookupLimits#MAX_PRINCIPAL_LOOKUP_ITEMS} names, a blank or too long name, or a duplicate
     *         within one list (ignoring case)
     * @throws AccessException the current user is anonymous or not a Jira administrator
     */
    GroundingDtos.PrincipalLookup lookupPrincipals(List<String> usernames, List<String> groups,
                                                   List<String> projectRoles);
}
