---
id: contract.script-field
type: contract
title: "ScriptRunner DC — Scripted Field"
summary: "5-блочный контракт Scripted Field: read-only вычисление из binding issue под выбранный Template/Searcher; при зависимости от прав зрителя отключай кэш через enableCache = { -> false }."
revision: 3
kinds: [script_field]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/best-practices/binding-variables.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/script-fields/custom-script-field.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/script-fields.md]
---
# Scripted Field

## UI-настройка
**ScriptRunner → Fields → Create Script Field → Custom script field.**
- Отдельно настрой: **Context** (проекты и типы задач), **Screens** (только просмотр), **Template** (число / текст / дата / пользователь) и **Searcher** (обязателен для JQL-поиска и индексации; после изменения требуется переиндексация).

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `issue` | `Issue` | никогда при расчёте поля | ScriptRunner Script Field |
| `enableCache` | `Closure<Boolean>` | задаётся скриптом при необходимости | ScriptRunner Script Field |
| `log` | `Logger` | никогда | ScriptRunner |

## Канонический HAPI-скелет
Read-only подсчёт открытых подзадач под шаблон **Number Field** (возвращаемый тип обязан совпадать с Template/Searcher; если результат зависит от прав зрителя — добавь `enableCache = { -> false }` в начало скрипта до любых ранних выходов):

```groovy
import com.atlassian.jira.issue.Issue

def subTasks = issue.subTaskObjects
if (!subTasks) return 0L

long openCount = 0L
for (Issue subTask : subTasks) {
    if (subTask.resolution == null) openCount++
}
return openCount
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| Значение зависит от прав зрителя, кэш включён | Один зритель видит закэшированное значение другого | В самом начале скрипта (до любых `return`) задай `enableCache = { -> false }` и сохрани проверку прав |
| Отключение кэша «на всякий случай» | Лишняя нагрузка при каждом просмотре и индексации | Не отключай кэш для детерминированных полей, не зависящих от зрителя |
| Возврат `String` для Number Template / нет Searcher | Ошибка рендера или поле не ищется в JQL | Возвращай строго тип Template (`Long`/`Double`/`String`/`Date`) и настраивай Searcher |
| Побочные записи или тяжёлый JQL внутри поля | Тормозит просмотр задач и полную переиндексацию Jira | Поле строго read-only; избегай JQL-поисков в горячем пути |

## Граница применимости
Если значение должно храниться, редактироваться или триггерить события/историю, используй обычное custom field (`create_custom_fields`) + `post_function` или `listener`, а не Scripted Field. Сначала верни полный Groovy, затем Template, Searcher, контекст и политику кэша. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
