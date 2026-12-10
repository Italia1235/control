---
id: reference.hapi.links-and-watchers
type: reference
title: "HAPI — направленные связи и наблюдатели"
summary: "source.link(linkName, target) / source.unlink(linkName, target): проверь тип, направление и пару. issue.addWatcher(login) / removeWatcher / watchers меняют одного наблюдателя. Независимые эффекты (напр. метка и watcher) изолируй от раннего return."
revision: 2
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-issue-links.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-watchers.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/create-issues.md]
---
# Связи и наблюдатели

`source.link(linkName, target)` создаёт направленную связь; `source.unlink(linkName, target)` удаляет связь. Подтверди локальное имя/тип и направление. Для условия «уже есть связанная задача» сравни именно вид связи и нужную сторону, затем проект, тип и точную тему цели. У симметричного отношения учитывай обе стороны. Одноимённая несвязанная задача не доказывает наличие связи. Для новой задачи создание и link — отдельные эффекты: логируй/возвращай ключ созданной задачи при сбое link, не обещай rollback, уникальность под конкурентной обработкой или обнаружение несвязанной задачи тем же guard.

`issue.watchers` подходит для проверки текущего наблюдения; `issue.addWatcher(login)` и `issue.removeWatcher(login)` меняют только указанного пользователя. Сохраняй остальные наблюдения. При сочетании независимых эффектов (например, метки и наблюдателя) проверяй предусловия и ошибки **внутри каждого блока отдельно** — не делай общий ранний `return` при отсутствии/неактивности наблюдателя или нехватке прав до выполнения другого независимого эффекта:

```groovy
if (!issue.labels.any { it.label == targetLabel }) {
    issue.update { setLabels { add(targetLabel) } }
}
def watcher = Users.getByName(watcherLogin)
if (watcher?.active && !issue.watchers.any { it.username == watcher.username }) {
    issue.addWatcher(watcherLogin)
}
```

Не подменяй проверку обычных прав операцией с их обходом.
