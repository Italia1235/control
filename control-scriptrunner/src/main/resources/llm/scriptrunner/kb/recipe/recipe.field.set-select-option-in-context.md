---
id: recipe.field.set-select-option-in-context
type: recipe
title: Выставить опцию single select из нужного configId
summary: Опцию найти по configId и точному значению, подтвердить применимость к задаче и обновить поле через HAPI.
revision: 2
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
requires: [recipe.issue.compare-before-write, recipe.hapi.update-issue]
grounding: [get_field_contexts]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
В `get_field_contexts(field, project)` выбери применимый контекст и сопоставь тип задачи с configId. В `get_field_contexts(field, contextId, includeOptions=true)` найди одну включённую опцию верхнего уровня по точному значению и этому configId. В коде подтверди применимую конфигурацию самой задачи и членство опции перед изменением.

```groovy
import com.atlassian.jira.component.ComponentAccessor
import com.atlassian.jira.issue.customfields.option.Option
Long fieldId = '<FIELD_ID>'.toLong()
Long configId = '<CONFIG_ID>'.toLong()
Long optionId = '<OPTION_ID>'.toLong()
def field = ComponentAccessor.customFieldManager.getCustomFieldObject(fieldId)
def config = field?.getRelevantConfig(issue)
if (config?.id != configId) return
if (!ComponentAccessor.optionsManager.getOptions(config).any {
    it.optionId == optionId && !it.disabled && it.parentOption == null
}) return
if ((issue.getCustomFieldValue(fieldId) as Option)?.optionId == optionId) return
issue.update { setCustomFieldValue(fieldId) { set(optionId) } }
```

Этот фрагмент показывает выбор опции и запись. Для Issue Updated добавь проверки проекта, типа, исполнителя и явно выбранный dispatch, как в полном примере.
