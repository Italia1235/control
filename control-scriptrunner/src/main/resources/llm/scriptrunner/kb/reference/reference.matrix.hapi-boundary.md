---
id: reference.matrix.hapi-boundary
type: reference
title: "Граница HAPI vs Jira API (ComponentAccessor)"
summary: "Матрица: операция → HAPI-вызов (чтение задачи, Assignee, custom fields, комментарии, JSM internal, labels, dueDate, links, watchers, create/subtask, transition, Users/права, Mail.send) → когда нужен ComponentAccessor."
revision: 3
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-fields.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-comments.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-jira-service-management.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-issue-links.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-watchers.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/create-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/transition-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-users.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/send-emails.md]
---
# Граница HAPI vs `ComponentAccessor`

Справка `DOCUMENTED_ONLY` (сигнатуры — `scriptrunner-9.47.0.jar` / `jira-extensions-9.47.0.jar` и документация Adaptavist DC). Если операция есть во второй колонке, `ComponentAccessor` / `IssueService` / `*Manager` для неё не используй: `check_scriptrunner_draft` вернёт `PREFER_HAPI`.

| Операция | Идиоматичный HAPI-вызов | Когда действительно нужен `ComponentAccessor` / Jira API |
| --- | --- | --- |
| **Чтение задачи** | `Issues.getByKey(key)` / `Issues.getById(id)`; от имени пользователя — внутри `Users.runAs(login) { … }` | Не нужен `IssueService.getIssue` / `IssueManager` |
| **Исполнитель (Assignee)** | Текущая задача перехода: `issue.set { setAssignee(user) }`; задача события или другая: `target.update { setAssignee(user) }` (`ApplicationUser` или логин) | Не нужен `IssueService.validateAssign` / `assign` |
| **Чтение custom field** | `issue.getCustomFieldValue('Field Name')` или `issue.getCustomFieldValue(10100L)` | Нужен `CustomField` / `FieldConfig` / список `Option` в контексте (`OptionsManager`) |
| **Запись / очистка custom field** | Текущая задача перехода: `issue.set { setCustomFieldValue('Field Name', 'Val') }` / `clearCustomField('Field Name')`; другая: `target.update { setCustomFieldValue('Field Name', 'Val') }` | Сторонний тип поля без HAPI или проверка `Option` в контексте (`OptionsManager`) |
| **Правка системных полей** | Текущая задача перехода: `issue.set { setLabels { add('x') } }`; другая: `target.update { setSummary('...') }` | Не нужен для поддерживаемых полей |
| **Комментарий (обычный)** | `issue.addComment(body)` (или `setComment(body)` внутри `update`/`transition`) | История комментариев с фильтром видимости (`CommentManager`) |
| **Комментарий JSM internal** | `issue.addComment(body) { internal() }` | Если JSM API недоступен — не заменяй молча публичным |
| **Labels add / remove** | `issue.update { setLabels { add('a'); remove('b') } }` (или в `issue.set`). Делегат — не `java.util.Set`: только `add(String)`, `remove(String)`, `clear()`; без `removeAll`/`addAll`, для нескольких — `labelsToRemove.each { remove(it) }` | Не нужен `LabelManager` |
| **DueDate** | Чтение `issue.dueDate`; запись `issue.set { setDueDate { set(LocalDate.now().plusDays(3)) } }` (или `set(timestamp)`). Строковый `setDueDate('...')` зависит от формата дат инстанса — предпочитай `LocalDate`/`Timestamp` | `MutableIssue.setDueDate(Timestamp)` только без HAPI-блока |
| **Связи (links)** | `source.link('relates to', target)`, `source.unlink(...)`, `issue.inwardLinks` / `outwardLinks` | Метаданные типов связей (`IssueLinkTypeManager`) |
| **Наблюдатели (watchers)** | `issue.addWatcher(login)`, `issue.removeWatcher(login)`, `issue.watchers` | Не нужен `WatcherManager` |
| **Создание задачи / подзадачи** | `Issues.create(projectKey, typeName) { ... }`, `parent.createSubTask(typeName) { ... }` | Не нужен `IssueService` / `IssueInputParameters` |
| **Переход workflow** | `target.transition('Done') { setComment('...') }` (не на текущей задаче её post-function) | Доступные переходы/шаги схемы (`WorkflowManager`) |
| **Пользователи, права, группы, роли** | `Users.runAs(login) { ... }`, `Users.getByName(login)`, `Users.loggedInUser`, `user.canView(issue)`, `user.hasPermission(key, issue)`, `user.isMemberOfGroup(name)`, `user.isMemberOfRole(role, project)` | Полные списки участников группы/роли, администрирование схем (`GroupManager`, `ProjectRoleManager`, `PermissionSchemeManager`) |
| **Отправка email** | `Mail.send { setTo(addr); setSubject(s); setBody(b) }` | Настройка SMTP/шаблонов вне очереди `Mail.send` |
