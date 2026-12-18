---
id: contract.post-function
type: contract
title: "ScriptRunner DC — Workflow Post Function"
summary: "Текущая задача перехода: issue.getCustomFieldValue(...) для чтения, issue.set { … } до сохранения."
revision: 4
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
| `issue.update { … }` на текущей задаче | Двойное сохранение, конфликт с историей/индексом | `issue.set { … }` до сохранения; `target.update { … }` только для другой сохранённой задачи |
| Повторный `issue.transition(...)` текущей задачи | Ломает переход | Повторный переход допустим только для другой задачи |
| `event` или `ComponentAccessor` при чтении поля | `event` отсутствует; лишний код | Используй `issue.getCustomFieldValue(nameOrLongId)` и `transientVars` |
| `field=…` из script-file | У Custom script post-function нет параметров и binding `field` | Не переноси параметры; числовой ID поля из инструмента задай именованной `Long`-константой |
| Запись в текущую и связанную задачи | Частичный сбой не откатывает сохранённое | Разделяй эффекты, проверяй права, не обещай rollback |

## Граница применимости
Для штатных действий используй `configure_workflow` (чтение: `get_workflow_postfunctions`): `assign_to_reporter`, `assign_to_current_user`, `update_issue_field` (фиксированные `priority`, `summary`, `description`, `environment`), `copy_existing` (копия существующей post-function этого workflow, например ScriptRunner, с другого перехода), `resolution` (`SET`/`CLEAR`/`PRESERVE`). Если инструмент покрывает запрос: read → `dryRun=true` → таблица → подтверждение → `start_operation`; если явно запрошен Groovy — укажи альтернативу и дай код. `post_function` нужен для custom fields, вычисляемых/условных значений, очистки полей, другой задачи и Create/COMMON. Для блокировки перехода с ошибкой нужен `validator`. Верни полный код, позицию и ограничения; неизвестный ID/логин — `null` с выходом, не `admin`. `DOCUMENTED_ONLY`: без установки и проверки на стенде.
