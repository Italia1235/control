---
id: reference.behaviour.form-field
type: reference
title: "Behaviour FormField"
summary: "setFieldOptions/setError/clearError/setFormValue; null-safe опции Select List."
revision: 1
kinds: [behaviour]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/api-quick-reference.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/behaviours-examples/restricting-priority-and-resolution.md]
---
# FormField: опции, ошибки, значение формы

## Методы
| Метод | Что делает | Важно |
| --- | --- | --- |
| `setFieldOptions(Iterable)` | Оставляет в Select/Multi Select (а также priority, resolution) только переданные опции | Элементы — отображаемые имена (`List<String>`) или объекты `Option` из конфигурации поля; вариант `Map` — ID → подпись. Значение должно быть допустимым для поля |
| `setError(String)` / `clearError()` | Ошибка под полем; пока она есть, форму нельзя отправить | Всегда вызывай `clearError()` для допустимого значения |
| `setHelpText(String)` / `clearHelpText()` | Подсказка под полем, submit не блокирует | Не используй как замену `setError` |
| `setFormValue(value)` | Ставит значение в форме | Select: строка подписи опции, ID опции или `Option`; multi — список. Недопустимое значение не ставится (warning в `atlassian-jira.log`) |
| `setDescription(String)` | Описание поля | — |
| `getFieldChanged()` | ID поля, к которому привязан скрипт | `getFieldById(getFieldChanged())` |

## Ограничить опции Select List
Опции бери из конфигурации поля для текущего контекста (`getIssueContext()`), каждую ступень цепочки проверяй на null: поля может не быть на экране, у проекта/типа может не быть контекста поля.

```groovy
import com.atlassian.jira.component.ComponentAccessor

final String fieldId = '<CUSTOM_FIELD_ID>'
final List<String> allowedValues = ['<OPTION_A>', '<OPTION_B>']

def selectField = getFieldById(fieldId)
if (!selectField) return
def customField = ComponentAccessor.customFieldManager.getCustomFieldObject(fieldId)
def config = customField?.getRelevantConfig(getIssueContext())
if (!config) return
def allowed = ComponentAccessor.optionsManager.getOptions(config)?.findAll {
    !it.disabled && it.parentOption == null && it.value in allowedValues
}
if (!allowed) return
selectField.setFieldOptions(allowed)

def selectedId = selectField.getFormValue()?.toString()
boolean stale = selectedId && selectedId != '-1' && !(selectedId in allowed*.optionId*.toString())
if (stale) {
    selectField.setError('Выбранное значение больше недоступно, выберите другое')
} else {
    selectField.clearError()
}
```

## Ловушки
| Симптом | Защита |
| --- | --- |
| `getFieldById(...).setFieldOptions(...)`, `getCustomFieldObject(...).getRelevantConfig(...)` без проверки | NPE, если поля нет на экране или нет контекста: `if (!field) return`, `?.` на каждой ступени |
| Уже сохранённое значение не входит в новый список | Не перезаписывай молча через `setFormValue`: `setError` + `clearError()` в обеих ветках |
| Опции из чужого `FieldConfig` | Только `getRelevantConfig(getIssueContext())` этого поля |
| Ограничение опций как защита данных | Это только UI: REST/импорт не ограничиваются |
