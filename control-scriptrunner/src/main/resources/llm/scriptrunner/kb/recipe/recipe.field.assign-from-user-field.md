---
id: recipe.field.assign-from-user-field
type: recipe
title: Назначить Assignee из поля User Picker
summary: В post-function назначь исполнителя из поля выбора одного пользователя; пустое поле не меняет Assignee.
revision: 2
kinds: [post_function]
status: verified
verifiedOn:
  - {kind: post_function, jira: '10.3.24', scriptRunner: '9.46.0', date: '2026-12-11', evidence: GH-36-LIVE-1}
grounding: [get_field_contexts]
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-fields.md]
---
Через `get_field_contexts` подтверди, что поле — User Picker (single user) и применимо к проекту и типу задачи. Подставь числовую часть найденного ID вместо `12345L`. Для каждого исходного поля (например, Тестировщик и Разработчик) подготовь отдельный скрипт со своей константой, без параметра `field`.

```groovy
import com.atlassian.jira.user.ApplicationUser

final Long USER_FIELD_ID = 12345L
ApplicationUser user = issue.getCustomFieldValue(USER_FIELD_ID) as ApplicationUser
if (user == null) return

issue.set {
    setAssignee(user)
}
```

Добавь Custom script post-function на нужный переход **до** *Update change history for an issue and store the issue in the database*. Если другая функция перехода очищает Assignee, поставь скрипт после неё.
