---
id: reference.matrix.events
type: reference
title: "Матрица событий Jira DC (EventType и bundle)"
summary: "Матрица EventType и поведения bundle в Custom Listener: Edit с assignee (расчёт EventTypesForIssueChangeImpl [3, 2]), Create+Assign, Assign, Comment, Transition; порядок в bundle не гарантирован."
revision: 1
kinds: [listener]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/listeners/custom-listener.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/best-practices/binding-variables.md]
---
# Матрица событий Jira DC (`EventType` и `bundle`)

Справка для Custom Listener (`DOCUMENTED_ONLY`; без стендовой верификации event-bus). Константы `EventType.ISSUE_*_ID` подтверждены по `jira-api-10.3.24.jar`; **поведение** каждой строки привязано к конкретному источнику ниже.

## Таблица операций и `bundle`

| Операция Jira | Подтверждённые `EventType` / состав `bundle` | Источник поведения и границы |
| --- | --- | --- |
| **Create с assignee** | `ISSUE_CREATED_ID` (1); при первичном назначении в `bundle` может приходить и `ISSUE_ASSIGNED_ID` (3) вместе с `ISSUE_CREATED_ID` | Документация Adaptavist DC (`custom-listener.md`, SHA `d92804c797b528655b7d92e47110276a3076558f`): для исключения создания при подписке на `Issue Assigned` проверяй наличие `ISSUE_CREATED_ID` в `bundle` |
| **Edit с изменением assignee** (только `assignee` или `assignee` + `summary`) | Два события в одном обновлении: `ISSUE_ASSIGNED_ID` (3) и `ISSUE_UPDATED_ID` (2) — расчёт дал `[3, 2]` | Локальный расчёт `EventTypesForIssueChangeImpl` (Jira 10.3.24, `IssueUpdateBean` с `ISSUE_UPDATED_ID`, `fields=[assignee]` и `[assignee, summary]`) + `custom-listener.md` (одно обновление может дать несколько событий в `bundle`). **Ограничение:** расчёт библиотеки, не стендовый перехват event-bus |
| **Кнопка Assign** | Целевое событие `ISSUE_ASSIGNED_ID` (3); точный состав `bundle` стендово не замерялся | Константа `EventType.ISSUE_ASSIGNED_ID` (`jira-api-10.3.24.jar`) + `custom-listener.md`; точный массив `bundle` не предписывается |
| **Добавление Comment** | Целевое событие `ISSUE_COMMENTED_ID` (6); точный состав `bundle` стендово не замерялся | Константа `EventType.ISSUE_COMMENTED_ID` (`jira-api-10.3.24.jar`) + `custom-listener.md`; точный массив `bundle` не предписывается |
| **Workflow Transition** | По умолчанию `ISSUE_GENERICEVENT_ID` (13), либо любое событие, заданное в post-function *Fire a ... event* перехода (`ISSUE_RESOLVED_ID`=4, `ISSUE_CLOSED_ID`=5, custom event); точный `bundle` зависит от workflow и стендово не замерялся | Константы `EventType` (`jira-api-10.3.24.jar`) + `custom-listener.md`; для этой Jira проверяй фактическое событие перехода через `get_workflow` (`transitions[].event`) и справочник событий через `list_issue_events`, не выводи факт перехода только из текущего статуса |

## Обязательные правила работы с `bundle`

1. **Порядок элементов в `bundle.events` не гарантирован как контракт:** никогда не проверяй `bundle.events[0]` / `[1]` — используй `bundle.events.any { ... }`.
2. **Разворачивай `DelegatingJiraIssueEvent` и проверяй `instanceof IssueEvent`:** `bundle` имеет тип `IssueEventBundle`, а `bundle.events` содержит `JiraIssueEvent` (произвольный элемент не гарантирует `eventTypeId`). Перед чтением `eventTypeId` разворачивай и фильтруй тип: `def issueEvent = included instanceof DelegatingJiraIssueEvent ? included.asIssueEvent() : included; issueEvent instanceof IssueEvent && issueEvent.eventTypeId == EventType.ISSUE_CREATED_ID`.
3. **Защита от двойного эффекта:** если логика должна сработать один раз на редактирование с изменением исполнителя, подписывайся на **одно** событие или явно ограничивай `event.eventTypeId`; не пропускай одновременно `ISSUE_ASSIGNED_ID` и `ISSUE_UPDATED_ID` к одному и тому же действию.
4. **Проверка существования `bundle`:** перед чтением проверяй `binding.hasVariable('bundle') && bundle != null`; не подменяй проверку `bundle` сравнением timestamps задачи и `changeLog`.
