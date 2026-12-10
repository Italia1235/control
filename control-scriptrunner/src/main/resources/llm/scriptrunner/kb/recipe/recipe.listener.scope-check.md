---
id: recipe.listener.scope-check
type: recipe
title: Ограничить листенер проектом и типом задачи
summary: Проверь оба признака в коде до чтения конфигурации и записи, даже если проект указан в UI.
revision: 2
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
grounding: [list_projects, list_issue_types]
sources: [https://docs.adaptavist.com/sr4js/latest/features/listeners/custom-listener]
---
Ограничь проект в настройках листенера. В коде до изменения проверь тип события, ключ проекта и точное имя типа (`issueType.name`). Если дано имя, не ищи ID; если дан только ID, получи имя через `list_issue_types`. Сравнение по имени — адаптация стендового примера с ID.

```groovy
import com.atlassian.jira.event.issue.IssueEvent
if (!(event instanceof IssueEvent)) return
def eventIssue = event.issue
if (eventIssue.projectObject.key != '<PROJECT_KEY>') return
if (eventIssue.issueType.name != '<ISSUE_TYPE_NAME>') return
```
