---
id: recipe.user.run-as
type: recipe
title: HAPI — выполнить блок от имени пользователя
summary: Users.runAs принимает известный username и ограничивает смену исполнителя блоком. Это не поиск пользователя или группы.
revision: 3
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
requires: [recipe.hapi.issue-by-key, recipe.hapi.read-custom-field]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/work-with-users]
---
Входы: точный username согласованного исполнителя, строковый ключ задачи `issueKey` и числовой `Long fieldId`. Пример читает поле от имени этой учётной записи, не меняя задачу. Если требуется запись от того же исполнителя, делай её внутри блока, после проверок.

```groovy
import com.adaptavist.hapi.jira.issues.Issues
import com.adaptavist.hapi.jira.users.Users
def value
Users.runAs('<TECHNICAL_USERNAME>') {
    value = Issues.getByKey(issueKey).getCustomFieldValue(fieldId)
}
```

Для листенера согласуй пользователя события или отдельную учётную запись; не подставляй администратора по умолчанию. Проверь права исполнителя на стенде.

`Users.runAs` не возвращает найденного пользователя и не проверяет членство в группах. Для поиска см. `reference.hapi.users` и `reference.hapi.groups`: эти справки основаны на документации, а не на проверке поиска для этой пары версий.
