---
id: reference.hapi.issues
type: reference
title: HAPI — задача по ключу, комментарий, выборка и подсчёт JQL
summary: Issues.getByKey(key) читает задачу; issue.addComment(body) оставляет отдельный комментарий. Issues.search(jql) — iterator; Issues.count(jql) — число совпадений.
revision: 3
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/search-for-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-comments.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-jira-service-management.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/post-functions/custom-post-functions.md]
---
Справка по документации Adaptavist для Data Center. Пример не проверялся на целевой паре версий Jira и ScriptRunner.

Если ключ известен, JQL не нужен. Для выборки `Issues.search` возвращает итератор: читай его за один проход. Если нужно только количество, вызови `Issues.count`, а не `size()` на итераторе: подсчёт перебором исчерпает его. Ниже три независимых примера чтения.

```groovy
def issue = Issues.getByKey(issueKey)
def matches = Issues.search('project = OPS AND resolution IS EMPTY')
def first = matches.hasNext() ? matches.next() : null
def total = Issues.count('project = OPS AND resolution IS EMPTY')
```

Для отдельного комментария к уже имеющейся задаче `issue.addComment(body)`; не делай самостоятельный `issue.update` ради комментария. Для явно заданного другого автора вызови внутри `Users.runAs(login) { issue.addComment(body) }`, отдельный lookup заданного логина не нужен. Если комментарий является частью уже нужного update или transition, используй `setComment(body)` внутри него.

В Jira Service Management обычный комментарий по умолчанию публичный. Для внутреннего: `issue.addComment(body) { internal() }`; если внутреннюю видимость нельзя обеспечить, не заменяй её публичной. Не отключай событие молча: у отдельного комментария `addComment(body) { setDispatchEvent(false) }` для явно требуемого подавления его события.
