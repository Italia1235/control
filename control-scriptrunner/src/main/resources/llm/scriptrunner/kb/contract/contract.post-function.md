---
id: contract.post-function
type: contract
title: "ScriptRunner DC — Workflow Post Function"
summary: "5-блочный контракт Post Function: для текущей задачи перехода читай поля через issue.getCustomFieldValue(...) и меняй через issue.set { … } до штатного сохранения; без issue.update и повторного transition."
revision: 3
kinds: [post_function]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/post-functions/custom-post-functions.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-fields.md]
---
# Workflow Post Function

## UI-настройка
**Workflow → нужный переход → Post Functions → Add post function → Script Post-Function [ScriptRunner] → Custom script post-function.**
- Позиция для правки текущей задачи (`issue.set { … }`): **до** штатной функции *Update change history for an issue and store the issue in the database* (на Create — до *Creates the issue originally*).
- Позиция для операций с другими задачами / уведомлений: **после** сохранения и реиндексации текущей задачи.

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `issue` | `MutableIssue` | никогда в переходе | ScriptRunner Post-Function |
| `transientVars` | `Map<String, Object>` | никогда (ключи опциональны, напр. `actionId`, `comment`) | OSWorkflow |
| `log` | `Logger` | никогда | ScriptRunner |

## Канонический HAPI-скелет
Чтение custom field через HAPI `issue.getCustomFieldValue(...)` и правка текущей задачи через `issue.set { … }` до штатного сохранения перехода (без `ComponentAccessor`):

```groovy
import java.time.LocalDate

final String tierField = 'Service Tier'
final String criticalTier = 'Tier 1'
final String urgentLabel = 'sla-priority'

def tierValue = issue.getCustomFieldValue(tierField)?.toString()
if (tierValue != criticalTier) return

issue.set {
    if (!issue.dueDate) setDueDate { set(LocalDate.now().plusDays(3)) }
    if (!issue.labels.any { it.label == urgentLabel }) setLabels { add(urgentLabel) }
}
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| `issue.update { … }` для текущей задачи перехода | Двойное сохранение, конфликт с историей/индексом перехода | Для текущей задачи используй `issue.set { … }` до сохранения; `target.update { … }` — только для отдельной сохранённой задачи |
| Повторный `issue.transition(...)` текущей задачи внутри её post-function | Ломает состояние текущего перехода | Не запускай повторный `issue.transition(...)` той же задачи; делай это только для отдельной задачи |
| Использование `event` или `ComponentAccessor` для чтения поля | `event` отсутствует; лишний boilerplate | Используй `issue.getCustomFieldValue(nameOrLongId)` и `transientVars` |
| Правка текущей + связанной задачи как «транзакция» | Частичный сбой не откатывает уже сохранённое | Разделяй эффекты, проверяй права и не обещай rollback |

## Граница применимости
Штатные действия перехода покрывает `configure_workflow` (чтение: `get_workflow_postfunctions`): `assign_to_reporter`, `assign_to_current_user`, `update_issue_field` (только фиксированное значение для `priority`, `summary`, `description`, `environment`) и правило `resolution` (`SET`/`CLEAR`/`PRESERVE`). Если запрос покрыт `configure_workflow` и нужно настроить эту Jira — не пиши Groovy: read → `dryRun=true` → таблица → подтверждение → `start_operation`; если явно запрошен Groovy — укажи альтернативу и дай Groovy. Groovy `post_function` нужен для custom fields, вычисляемых/условных значений, очистки полей, другой задачи и Create/COMMON-переходов. Для блокировки перехода с ошибкой нужен `validator`. Сначала верни полный Groovy, затем позицию и ограничения; неизвестный ID/логин оставь `null` с выходом, не подставляй `admin`. `DOCUMENTED_ONLY` — документация DC без стендовой проверки; код не устанавливается и не выполняется.
