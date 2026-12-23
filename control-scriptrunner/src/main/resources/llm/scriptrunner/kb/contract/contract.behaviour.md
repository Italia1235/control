---
id: contract.behaviour
type: contract
title: "ScriptRunner DC — Behaviour формы"
summary: "Behaviour: общий Script File, Initialiser и обработчики изменений; FormField, Priority, Create/Edit/Transition."
revision: 6
kinds: [behaviour]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/api-quick-reference.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviours-examples/setting-field-defaults.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviour-limitations.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviours-tutorial.md]
---
# Behaviour формы

## UI-настройка
**ScriptRunner → Behaviours → Create Behaviour.** В Mapping проверь проект и тип задачи, на экранах — наличие полей.
- Один скрипт пересчёта сохрани в `.groovy` в Script Roots и укажи этот **Script File** в **Initialiser** и в **Fields → Server-side script** каждого поля-триггера (в примере — Priority). Один Initialiser не реагирует на изменения; без доступа к файлам вставь код inline в каждую точку.
- Вычисляемое поле делай **Scripted Field**. Не дублируй описание поля подсказкой.
- Проверь Create и Edit, меняя каждый триггер по очереди; очистка последнего значения должна снимать условную обязательность. Если работает лишь при открытии — проверь обработчик на поле.

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `getFieldById(id)` / `getFieldByName(name)` | `FormField` | нет на экране | `FieldBehaviours` |
| `underlyingIssue` | `Issue` | Create | `FieldBehaviours` |
| `getIssueContext()` | `IssueContext` | проект и тип есть и на Create | `FieldBehaviours` |
| `getAction()` / `getActionName()` | `ActionDescriptor` / `String` | Edit | `FieldBehaviours` |

## Канонический HAPI-скелет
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
| `priorityField.getValue()?.toString()` | `Priority`, не ID | `as Priority` (`id`/`name`) или `getFormValue()` |
| `getAction() != null` | Create (`underlyingIssue == null`) допускает initial action | Переход — см. `isTransition`; Edit: `underlyingIssue != null`, `getAction() == null`, `getActionName() == null` |
| Только ветка `if` | UI не сбрасывается | Задавай `setHidden`, `setRequired`, `setReadOnly` в обеих ветках |
| Запись до submit | Меняет задачу | Не сохраняй задачу из Behaviour |
| Нет поля | NPE | `if (!field) return`, `?.` (`reference.behaviour.form-field`) |

## Граница применимости
Если хватает `set_field_required` (Create), `edit_screen_layout`/`add_field_to_screens` или `configure_behaviour`, используй read → `dryRun=true` → да → `start_operation`. Если явно запрошен Groovy — укажи альтернативу и дай Groovy; установка/правка inline Behaviour — только по явной просьбе через `configure_behaviour_script` (просьба «напиши» ≠ установка). `list_priorities` глобален; учитывай Priority Scheme.
Скрытие/readonly не блокирует REST и импорт. На экране перехода (transition screen) workflow `validator` проверяет ввод, `condition` — доступность перехода. Но обычное редактирование задачи (`Edit`) и запись через REST/импорт вне перехода workflow `validator`/`condition` **не** защищают — не обещай серверный запрет таких операций через workflow-правила. `DOCUMENTED_ONLY`: без стендовой проверки и исполнения.
