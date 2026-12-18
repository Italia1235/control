---
id: contract.listener
type: contract
title: Jira Data Center — ScriptRunner listener
summary: 'Событие, условие, действие: 5-блочный контракт Custom Listener с двумя примерами и правилами адаптации.'
revision: 8
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
sources: [https://docs.adaptavist.com/sr4js/latest/features/listeners/custom-listener, https://docs.adaptavist.com/sr4js/latest/hapi/update-issues]
---
# Custom Listener: событие → условие → действие

## UI-настройка
**ScriptRunner → Listeners → Create Listener → Custom listener.** Задай проекты, **одно** целевое событие (или явно фильтруй `event.eventTypeId`) и код.

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `event` | `IssueEvent` (для issue-событий) | не `null`, но проверяй `instanceof` | ScriptRunner Custom Listener |
| `event.issue` | `Issue` | отсутствует у не-issue событий | `IssueEvent` |
| `event.changeLog` | `GenericValue` | без изменения полей / create | `IssueEvent` |
| `event.user` | `ApplicationUser` | системное/анонимное событие | `IssueEvent` |
| `bundle` | `IssueEventBundle` | старые/не-bundle события (`binding.hasVariable('bundle')`) | Jira event bundle |
| `log` | `Logger` | никогда | ScriptRunner |

## Канонические HAPI-примеры

**1. Изменение в событии** (**Issue Updated**): диагностировать смену приоритета без записи и без утечки содержимого задачи в лог.

```groovy
import com.atlassian.jira.event.issue.IssueEvent
import com.atlassian.jira.event.type.EventType

if (!(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_UPDATED_ID) return
def priorityChanged = event.changeLog?.getRelated('ChildChangeItem')?.any { item ->
    item.getString('field') == 'priority' &&
        item.getString('oldvalue') != item.getString('newvalue')
}
if (priorityChanged) log.debug('Issue priority changed')
```

**2. Состояние задачи** (**Issue Updated**): добавить префикс через HAPI от имени `event.user` (заполни `projectKey`).

```groovy
import com.adaptavist.hapi.jira.issues.Issues
import com.adaptavist.hapi.jira.users.Users
import com.atlassian.jira.event.issue.IssueEvent
import com.atlassian.jira.event.type.EventType

final String projectKey = null
final String prefix = '[Review] '
if (!projectKey || !(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_UPDATED_ID) return
if (event.issue.projectObject.key != projectKey || !event.user) return

Users.runAs(event.user.name) {
    def issue = Issues.getByKey(event.issue.key)
    if (issue.projectObject.key != projectKey || issue.summary.startsWith(prefix)) return
    final String summary = prefix + issue.summary
    issue.update {
        setSummary(summary)
    }
}
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| «Поле изменилось» проверяют по текущему значению | Срабатывает на чужих правках | Читай delta этого события в `event.changeLog` (`null`-safe) |
| Своя запись вызывает `Issue Updated` | Бесконечная рекурсия | Сравнивай актуальное состояние перед `issue.update`; не глуши dispatch молча |
| Подписка сразу на `Issue Assigned` и `Issue Updated` | Двойной эффект на одном апдейте | Подписывайся на одно событие или ограничивай `event.eventTypeId` |
| Повторная доставка / гонка | Нет гарантии exactly-once | Делай эффект идемпотентным и честно оговаривай риск |
| `ComponentAccessor`/`IssueService` при наличии HAPI | `PREFER_HAPI` | Сверься с `reference.matrix.hapi-boundary`; назначение — `issue.update { setAssignee(user) }` |

## Граница применимости
Listener реагирует **после** события и не запрещает переход (для запрета нужен `validator`, для формы — `behaviour`; не используй workflow bindings). Для этой Jira проверяй фактическое событие перехода через `get_workflow` (`transitions[].event`), доступные события через `list_issue_events`, связи через `list_issue_link_types`, а ID роли (или явную проверку логина/группы) через `lookup_principals`; фильтруй проект по ключу, тип — по `issue.issueType.name`. Сначала дай полный Groovy, затем событие подписки и ограничения; неизвестный ID/логин оставь `null` с выходом, не подставляй `admin`. Написание не устанавливает и не проверяет код в Jira. Оба блока — авторские примеры по API, не результаты прежней стендовой проверки. `LOCAL-023-HAPI-1` относится к отдельному `example.listener.set-select-on-update`.
