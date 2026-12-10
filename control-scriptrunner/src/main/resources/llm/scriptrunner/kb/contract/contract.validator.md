---
id: contract.validator
type: contract
title: "ScriptRunner DC — Workflow Validator"
summary: "5-блочный контракт Validator: проверяет issue, originalIssue и transientVars['comment'] через HAPI issue.getCustomFieldValue(...) и отклоняет переход с сообщением; без записи данных."
revision: 3
kinds: [validator]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/validators/simple-scripted-validators.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/validators/custom-validators.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/validators/require-a-comment-on-transition.md]
---
# Workflow Validator

## UI-настройка
**Workflow → нужный переход → Validators → Add validator → Script Validator [ScriptRunner].**
- **Simple scripted validator** — возвращает `boolean`; текст ошибки и целевое поле задаются в форме правила.
- **Custom script validator** — при нарушении выбрасывает `InvalidInputException` (динамическое сообщение / несколько проверок).
- Чтобы пользователь мог ввести поле или комментарий на переходе, переходу обязан быть назначен **transition screen**.

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `issue` | `Issue` (с вводом экрана перехода) | никогда | ScriptRunner Validator |
| `originalIssue` | `Issue` (до перехода) | на переходе `Create` | ScriptRunner Validator |
| `transientVars` | `Map<String, Object>` (`transientVars['comment']`) | ключ `comment` отсутствует, если комментарий не введён | OSWorkflow |
| `log` | `Logger` | никогда | ScriptRunner |

## Канонический HAPI-скелет
Custom Script Validator с идиоматичным HAPI `issue.getCustomFieldValue(...)` (без `ComponentAccessor`), сравнением `issue` / `originalIssue` и проверкой комментария текущего перехода:

```groovy
import com.opensymphony.workflow.InvalidInputException

final String reasonField = 'Root Cause'
final String comment = transientVars['comment']?.toString()?.trim()
def currentReason = issue.getCustomFieldValue(reasonField)?.toString()?.trim()
boolean dueChanged = issue.dueDate != originalIssue?.dueDate

if (dueChanged && !comment) {
    throw new InvalidInputException('Укажите комментарий при изменении срока.')
}
if (!currentReason) {
    throw new InvalidInputException('Заполните поле Root Cause перед переходом.')
}
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| Проверяют `CommentManager` вместо `transientVars['comment']` | Засчитывает старый сохранённый комментарий вместо ввода перехода | Бери комментарий текущего перехода из `transientVars['comment']` |
| Используют `ComponentAccessor.getCustomFieldManager()` | Лишний boilerplate и риск неверного типа/null | Читай через HAPI `issue.getCustomFieldValue(nameOrLongId)` |
| Нет transition screen на переходе | Пользователь не может исправить ошибку на переходе | Проверь/укажи требование transition screen с нужными полями |
| Запись в задачу внутри validator | Побочный эффект даже при провале другого validator | Validator строго read-only; запись — в `post_function` |

## Граница применимости
Безусловные проверки на переходе покрывает `configure_workflow` (`addValidators`: `required_fields`, `comment_required`; чтение: `get_workflow_validators`; обязательность поля на Create — `set_field_required`). Если запрос полностью покрыт `control` и нужно настроить эту Jira — не пиши Groovy: перейди к read (`get_workflow` + `get_workflow_validators`) → `dryRun=true` preview → таблица последствий → подтверждение → `start_operation`; если явно запрошен Groovy — укажи штатную альтернативу и дай Groovy. Groovy `validator` нужен для условных проверок (например, комментарий обязателен только при смене `dueDate`), проверки содержимого полей и динамических ошибок. Validator работает **только на переходе** и не защищает обычное редактирование (`Edit`). Сначала верни полный Groovy, затем режим (Simple или Custom), сообщение об ошибке, требование transition screen и ограничения; неизвестные обязательные параметры не пропускай молча и не подставляй `admin`. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
