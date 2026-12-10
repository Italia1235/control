---
id: reference.hapi.groups
type: reference
title: HAPI — Группа по имени
summary: Groups.getByName(groupName) получает Group, но не проверяет членство; для проверки членства используй user.isMemberOfGroup(groupName) (см. reference.hapi.users).
revision: 3
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-groups.md]
---
Справка по документации Adaptavist для Data Center. Пример не проверялся на целевой паре версий Jira и ScriptRunner.

Передай точное имя группы Jira, а не имя пользователя или название проектной роли. `Groups.getByName(String groupName)` возвращает `com.atlassian.crowd.embedded.api.Group`, но само получение группы не сообщает, входит ли в неё конкретный пользователь, и не меняет состав группы.

Для проверки членства пользователя в группе используй HAPI-метод на `ApplicationUser`: `user.isMemberOfGroup(groupName)` (принимает `String` или `Group`, возвращает `boolean`; подробнее см. `reference.hapi.users`).

```groovy
import com.adaptavist.hapi.jira.groups.Groups

def group = Groups.getByName(groupName)
```
