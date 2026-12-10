---
id: contract.behaviour
type: contract
title: "ScriptRunner DC — Behaviour формы"
summary: "5-блочный контракт Behaviour: FormField.getValue()/getFormValue(), безопасная проверка Priority (as Priority), отличие Edit/Transition/Create через underlyingIssue и getAction()/getActionName()."
revision: 4
kinds: [behaviour]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/api-quick-reference.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviours-examples/setting-field-defaults.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviour-limitations.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviours-tutorial.md]
---
# Behaviour формы

## UI-настройка
**ScriptRunner → Behaviours → Create Behaviour → Mapping → Fields.**
- **Initialiser** — при открытии формы (Create / Edit / transition screen).
- **Server-side script на поле** — при его изменении.

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `getFieldById(id)` / `getFieldByName(name)` | `FormField` | поле не на экране | `FieldBehaviours` |
| `underlyingIssue` | `Issue` | на экране `Create` (`underlyingIssue == null`) | `FieldBehaviours` |
| `getIssueContext()` | `IssueContext` | никогда (проект и тип и на Create) | `FieldBehaviours` |
| `getAction()` / `getActionName()` | `ActionDescriptor` / `String` | на обычном `Edit`: `getAction() == null` и `getActionName() == null` | `FieldBehaviours` |

## Канонический HAPI-скелет
Чтение `priority`, отличие `Edit` от перехода и обе ветки `setHidden`/`setRequired`:

```groovy
import com.atlassian.jira.issue.priority.Priority

final String targetPriorityName = 'Highest'
final String reasonFieldName = 'Escalation Reason'

def priority = getFieldById('priority')?.getValue() as Priority
def reasonField = getFieldByName(reasonFieldName)
if (!reasonField) return

boolean isTransition = underlyingIssue != null && getAction() != null
boolean requireReason = priority?.name == targetPriorityName &&
    (!isTransition || getActionName() == 'Escalate')
reasonField.setHidden(!requireReason)
reasonField.setRequired(requireReason)
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| `priorityField.getValue()?.toString()` | Для `priority` `getValue()` возвращает объект `Priority`, не строковый ID | Приводи `as Priority` (`priority?.id` / `priority?.name`) либо читай `getFormValue()` |
| Один лишь `getAction() != null` | На `Create` (`underlyingIssue == null`) `getAction()` может вернуть initial action; на `Edit` `underlyingIssue != null`, `getAction() == null`, `getActionName() == null` | Переход: `underlyingIssue != null && getAction() != null` + `getActionName()`; `Edit`: `underlyingIssue != null && getAction() == null` |
| Только ветка `if (cond) setHidden(false)` | Повторное изменение не сбрасывает UI-состояние | Вычисляй обе ветки (`setHidden(!show)`, `setRequired(show)`, `setReadOnly(...)`) |
| Сохранение задачи из Behaviour | Побочная запись до submit формы | Не обновляй/не сохраняй задачу внутри Behaviour |
| `getFieldById(...).` без null-проверки | NPE: поля нет на экране | `if (!field) return`, `?.` (`reference.behaviour.form-field`) |

## Граница применимости
Если достаточно статической обязательности на Create (`set_field_required`) или раскладки экрана (`edit_screen_layout`/`add_field_to_screens`) — не пиши Behaviour: read → `dryRun=true` → подтверждение → `start_operation` (если явно запрошен Groovy — укажи альтернативу и дай Groovy). ID приоритетов — `list_priorities` (глобальный список; в проекте — по его Priority Scheme). Скрытие/readonly в UI не блокирует REST API и импорт: для ввода на экране перехода workflow (transition screen) серверный запрет даёт workflow `validator` (доступность перехода — `condition`), но обычное редактирование задачи (`Edit`) и запись через REST/импорт вне перехода workflow `validator`/`condition` **не** защищают — не обещай серверный запрет таких операций через workflow-правила без серверного контроля именно на этих операциях. `DOCUMENTED_ONLY` — документация DC без стендовой проверки; код не устанавливается и не выполняется.
