---
id: recipe.field.read-select-value
type: recipe
title: Прочитать текущий optionId из single select
summary: HAPI getCustomFieldValue по ID поля; обработай пустое значение и сравнивай optionId.
revision: 2
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
requires: [recipe.hapi.read-custom-field]
grounding: [get_field_contexts]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
Если тип поля подтверждён как single select, результат чтения — выбранная `Option` или `null`. Сравнивай ID, а не текст: одинаковые подписи могут принадлежать разным опциям.

```groovy
import com.atlassian.jira.issue.customfields.option.Option
Long fieldId = '<FIELD_ID>'.toLong()
Option current = issue.getCustomFieldValue(fieldId) as Option
Long currentOptionId = current?.optionId
```
