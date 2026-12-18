package ru.rasulov.projects.api;

import ru.rasulov.projects.api.dto.roles.GetProjectRolesRequest;
import ru.rasulov.projects.api.dto.roles.ProjectRolesResponse;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsRequest;
import ru.rasulov.projects.api.dto.roles.SetProjectRoleActorsResponse;

/** Read and targeted ADD/REMOVE management of Jira project role actors within a single project. */
public interface ProjectRoleMembershipService {

    ProjectRolesResponse getProjectRoles(GetProjectRolesRequest request);

    SetProjectRoleActorsResponse setRoleActors(SetProjectRoleActorsRequest request);
}
