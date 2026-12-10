---
id: reference.hapi.users
type: reference
title: HAPI — Пользователи, роли, группы, права и runAs
summary: "Users.loggedInUser, getByName(login), getByKey(userKey) возвращают ApplicationUser; Users.runAs(login) { … } меняет исполнителя. Проверки на ApplicationUser: isMemberOfRole, isMemberOfGroup, canView, hasPermission."
revision: 4
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-users.md]
---
Общая справка для Groovy-скриптов ScriptRunner for Jira Data Center.

### Получение пользователя (`ApplicationUser`)
Методы чтения и поиска в `com.adaptavist.hapi.jira.users.Users` возвращают стандартный `com.atlassian.jira.user.ApplicationUser`:
- `Users.loggedInUser` (эквивалент `Users.getLoggedInUser()`) → `ApplicationUser` — текущий аутентифицированный пользователь (возвращает `null`, если контекст анонимный / без пользователя).
- `Users.getByName(String username)` → `ApplicationUser` — поиск по логину, не по отображаемому имени; если пользователь не найден, бросает `com.adaptavist.hapi.platform.exceptions.InvalidUsernameException` (не возвращает `null`).
- `Users.getByKey(String userKey)` → `ApplicationUser` — поиск по ключу Jira; если пользователь не найден, бросает `com.adaptavist.hapi.platform.exceptions.InvalidUserKeyException` (не возвращает `null`).

Это альтернативы: поиск не меняет исполнителя. Если адрес для письма уже известен, поиск пользователя не нужен.

```groovy
import com.adaptavist.hapi.jira.users.Users
import com.atlassian.jira.user.ApplicationUser

ApplicationUser current = Users.loggedInUser
ApplicationUser byLogin = Users.getByName(login)
ApplicationUser byKey = Users.getByKey(userKey)
```

### Проверки ролей, групп и прав на `ApplicationUser`
HAPI добавляет extension-методы напрямую на любой `ApplicationUser` (включая `Users.loggedInUser`, `issue.assignee`, `event.user`) — дополнительный импорт HAPI и `ComponentAccessor` (`ProjectRoleManager`, `GroupManager`, `PermissionManager`) для них не нужны:
- `boolean user.isMemberOfRole(String roleName, Project project)` (также `isMemberOfRole(ProjectRole role, Project project)`) — участие в проектной роли; для текущей задачи передавай `issue.projectObject`.
- `boolean user.isMemberOfGroup(String groupName)` (также `isMemberOfGroup(Group group)`) — членство в группе Jira.
- `boolean user.canView(Issue issue)` и `boolean user.canView(Project project)` — право просмотра задачи или проекта.
- `boolean user.hasPermission(ProjectPermissionKey key, Issue issue)`, `boolean user.hasPermission(ProjectPermissionKey key, Project project)` и `boolean user.hasPermission(GlobalPermissionKey key)` — проектное (константы `com.atlassian.jira.permission.ProjectPermissions`, напр. `ProjectPermissions.MOVE_ISSUES`, `ProjectPermissions.BROWSE_PROJECTS`) или глобальное (`com.atlassian.jira.permission.GlobalPermissionKey`) право.

Перед вызовом методов на `Users.loggedInUser` проверяй `user != null`, чтобы избежать `NullPointerException` в анонимном или фоновом контексте:

```groovy
import com.adaptavist.hapi.jira.users.Users
import com.atlassian.jira.issue.Issue
import com.atlassian.jira.permission.GlobalPermissionKey
import com.atlassian.jira.permission.ProjectPermissions
import com.atlassian.jira.project.Project
import com.atlassian.jira.user.ApplicationUser

boolean checkAccess(Issue issue) {
    ApplicationUser user = Users.loggedInUser
    if (!user) return false
    Project project = issue.projectObject
    boolean inRole = user.isMemberOfRole('Developers', project)
    boolean inGroup = user.isMemberOfGroup('jira-users')
    boolean canSee = user.canView(issue)
    boolean canSeeProject = user.canView(project)
    boolean canMove = user.hasPermission(ProjectPermissions.MOVE_ISSUES, issue)
    boolean canBrowseProject = user.hasPermission(ProjectPermissions.BROWSE_PROJECTS, project)
    boolean canBulk = user.hasPermission(GlobalPermissionKey.BULK_CHANGE)
    return inRole && inGroup && canSee && canSeeProject && canMove && canBrowseProject && canBulk
}
```

### Смена исполнителя (`Users.runAs`)
Для смены исполнителя передай в `Users.runAs` согласованный логин (`String`) или уже полученный `ApplicationUser`. Например, `actor` — пользователь, выбранный вызывающим скриптом, а `issueKey` — ключ задачи:

```groovy
import com.adaptavist.hapi.jira.issues.Issues
import com.adaptavist.hapi.jira.users.Users
import com.atlassian.jira.user.ApplicationUser

def readAs(ApplicationUser actor, String issueKey) {
    Users.runAs(actor) {
        Issues.getByKey(issueKey)
    }
}
```

Операции, которые должны выполняться от имени `actor`, помещай внутрь блока. Передача пользователя в один метод Jira не переключает исполнителя других вызовов. `runAs` не добавляет прав; не подставляй администратора и не меняй исполнителя без необходимости. Справка показывает формы API, а не стендовую проверку прав.
