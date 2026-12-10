---
id: reference.matrix.field-types
type: reference
title: "Матрица типов полей Jira DC (HAPI, Behaviour, Changelog)"
summary: "Представления 7 базовых полей (Priority, DueDate, User/Assignee, Single/Multi Select, Labels, Status, Assets) в HAPI, Behaviour FormField и Changelog ChildChangeItem с источником по каждой строке."
revision: 1
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-fields.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/api-quick-reference.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/listeners/custom-listener.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/best-practices/binding-variables.md]
---
# Матрица типов полей Jira DC

Справка по 7 базовым типам полей (`DOCUMENTED_ONLY`, без стендовой верификации). Каждая строка привязана к источнику именно того факта, который она утверждает (включая классы записи `ChangeItemBean` в Jira 10.3.24).

| Поле | HAPI / `Issue` чтение | Behaviour `FormField` (`getValue()` vs `getFormValue()`) | Changelog `ChildChangeItem` (`field`, `fieldtype`, `old/new`) | Источник факта |
| --- | --- | --- | --- | --- |
| **Priority** | `issue.priority` → `Priority` (`id`, `name`) | `getValue()` → `Priority`, **не** строковый ID; сырой ID — `getFormValue()`. Не делай `getValue()?.toString()` | `field='priority'`, `fieldtype='jira'`; `oldvalue`/`newvalue` = `Priority.id`, `oldstring`/`newstring` = `Priority.name` | `Issue.getPriority` (`jira-api-10.3.24`), `FormField.getValue()` (SR 9.47.0), `PrioritySystemField.updateValue` (Jira 10.3.24), `api-quick-reference.md` |
| **DueDate** | `issue.dueDate` → `java.sql.Timestamp` (nullable) | Сырой ввод `getFormValue()`; формат зависит от локали Jira (в Behaviour стендово не замерялось) | `field='duedate'`, `fieldtype='jira'`; сравнивай распарсенные `LocalDate`, не сырые строки | `Issue.getDueDate` (`jira-api-10.3.24`), локальная проба `DueDateSystemField.updateValue` 10.3.24 (`ISO_8601_DATE` + системная зона) |
| **User / Assignee** | `issue.assignee` → `ApplicationUser`; custom User Picker: `issue.getCustomFieldValue(name)` → `ApplicationUser` / `Collection` | `getFormValue()` — строковый user key / username; тип `getValue()` для `AssigneeSystemField` стендово не замерялся | Системный `assignee`: `field='assignee'`, `fieldtype='jira'`, `oldvalue`/`newvalue` = `userKey`, `oldstring`/`newstring` = `displayName` (custom User Picker changelog не проверялся) | `Issue.getAssignee`, `AssigneeSystemField.updateValue` (Jira 10.3.24 `ChangeItemBean`), `IssueExtensions`, `update-fields.md` |
| **Single / Multi Select** | `issue.getCustomFieldValue(nameOrLongId)` → `Option` / `List<Option>`; проверяй опцию в контексте | `getValue()` → строка / список строк; `getFormValue()` → ID опции(й) | `fieldtype='custom'`, `field` = имя поля; `oldvalue`/`newvalue` = ID опции, `oldstring`/`newstring` = текст опции (`Option.getValue()`) | `IssueExtensions`, `SelectCFType`/`MultiSelectCFType`/`AbstractSingleFieldType` (Jira 10.3.24 `getChangelogValue`/`getChangelogString`), `api-quick-reference.md`, `update-fields.md` |
| **Labels** | `issue.labels` → `Set<Label>` (`it.label`) | Коллекция/строки формы (точный формат в Behaviour стендово не замерялся) | `field='labels'`, `fieldtype='jira'`; `oldvalue=null`, `newvalue=null`, а список меток через пробел пишется в **`oldstring`/`newstring`** | `Issue.getLabels`, `LabelsSystemField.updateValue` (Jira 10.3.24: `ChangeItemBean("jira","labels",null,oldStr,null,StringUtils.join(...," "))`) |
| **Status** | `issue.status` → `Status` (`id`, `name`) | В Behaviour статус read-only; на переходе смотри `underlyingIssue?.status` и `getAction()`/`getActionName()` | `field='status'`, `fieldtype='jira'`; `oldvalue`/`newvalue` = `Status.id`, `oldstring`/`newstring` = `Status.name` | `Issue.getStatus`, `UpdateIssueStatusFunction` (Jira 10.3.24 `ChangeItemBean("jira","status",old.id,old.name,new.id,new.name)`), `FieldBehaviours.getAction()` (SR 9.47.0) |
| **Assets** | **Плагин Assets (JSM/Insight) опционален** и отсутствует в базовом Jira DC 10.3.24; точный тип зависит от версии Assets (не выдумывай сигнатуры) | Зависит от версии Assets/JSM (стендово не замерялось) | `fieldtype='custom'`, `field` = имя поля; формат `oldvalue`/`newvalue` зависит от версии Assets (стендово не замерялось) | Отсутствие Assets в базовом Jira DC 10.3.24 и `update-fields.md` (без неподтверждённых сигнатур) |

## Правила безопасного чтения и сравнения `ChildChangeItem`
- `issue.getCustomFieldValue(String name)` / `getCustomFieldValue(Long id)` (`IssueExtensions`) возвращают `Object` (nullable): всегда делай null-safe приведение (`as ApplicationUser`, `as Option`, `?.toString()`).
- **Нет единой пары колонок для всех полей в `ChildChangeItem`:**
  - ID-поля (`priority`, `assignee`, `status`, Select): сравнивай `oldvalue != newvalue` (и `fieldtype` для custom fields);
  - Строковые поля без ID (`labels`, где `LabelsSystemField` пишет `oldvalue=null`, `newvalue=null`): сравнивай `oldstring != newstring` (или нормализованные наборы меток) — проверка только `oldvalue != newvalue` пропустит изменение;
  - Даты (`duedate`): сравнивай распарсенные `LocalDate`, не сырые строки.
