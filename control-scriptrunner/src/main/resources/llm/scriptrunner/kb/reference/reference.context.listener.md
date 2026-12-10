---
id: reference.context.listener
type: reference
title: "ScriptRunner DC — Issue Listener"
summary: "Custom Listener: фильтруй событие, проект и issueType.name; event.changeLog — delta. Один апдейт (напр. смена assignee) может породить и Issue Assigned, и Issue Updated — подписывайся на одно событие или ограничивай eventTypeId. Создание отсекай по ISSUE_CREATED_ID в bundle."
revision: 3
kinds: [listener]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/listeners/custom-listener.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/best-practices/binding-variables.md]
---
# Listener

Настрой Custom Listener, проект и набор событий. Binding `event` зависит от выбранного события; для `IssueEvent` бери `event.issue`. «Изменилось» проверяй по delta этого события, а «сейчас равно» — по состоянию. Если delta отсутствует, точное изменение не подтверждено. Изменения нескольких полей в одном событии не исключают друг друга. Для заданного имени типа сравнивай `issue.issueType.name` напрямую, не вычисляй ID.

Одно логическое обновление задачи в Jira может порождать **несколько событий в одном `bundle`** (например, редактирование с изменением исполнителя даёт одновременно `Issue Assigned` и `Issue Updated`). Если эффект должен выполниться один раз на обновление, подписывайся на **одно** целевое событие либо ограничивай код одним `event.eventTypeId`; не подписывайся одновременно на `Issue Assigned` и `Issue Updated`, пропуская оба типа к одному и тому же действию.

Для `Issue Assigned` исключай первичное назначение по составу `bundle`, если этого требует задача. Минимальный guard для подписки только на `Issue Assigned`:

```groovy
import com.atlassian.jira.event.issue.DelegatingJiraIssueEvent
import com.atlassian.jira.event.issue.IssueEvent
import com.atlassian.jira.event.type.EventType

if (!(event instanceof IssueEvent) || event.eventTypeId != EventType.ISSUE_ASSIGNED_ID) return
if (!binding.hasVariable('bundle') || bundle == null) return
if (bundle.events.any { included ->
    def issueEvent = included instanceof DelegatingJiraIssueEvent ? included.asIssueEvent() : included
    issueEvent instanceof IssueEvent && issueEvent.eventTypeId == EventType.ISSUE_CREATED_ID
}) return
```

Этот вариант пропускает обработку, если обязательное исключение создания не на чем проверить. Сравнение timestamps задачи и changelog не подтверждает состав событий. После guard проверь старое и новое значение исполнителя в delta: у существующей задачи снятие и назначение с пустого значения тоже могут считаться сменой. Для перехода учитывай реально настроенное событие workflow; не выводи переход только из текущего статуса. Низкоуровневые поля changelog и преобразования значений проверяй для конкретного типа поля: отображаемый текст не универсальная сигнатура и не типизированная дата.

Отдельный комментарий — HAPI `addComment`. Если обновляешь поля, сравни состояние перед записью. Собственное событие должно отфильтровываться либо безопасно не давать эффекта. Listener не отменяет переход; защита от своего события не даёт exactly-once при доставке или гонке.
