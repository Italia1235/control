---
id: recipe.hapi.read-custom-field
type: recipe
title: HAPI — прочитать пользовательское поле по ID
summary: issue.getCustomFieldValue принимает числовой ID поля. Читай значение без записи; его тип зависит от типа поля.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
grounding: [get_field_contexts]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
Для уже полученной задачи `issue` используй числовую часть ID поля, а не строку с префиксом `customfield_` или отображаемое имя. Точное поле, его тип и применимость к задаче определи до чтения.

```groovy
Long fieldId = '<FIELD_ID>'.toLong()
def value = issue.getCustomFieldValue(fieldId)
```

Не считай результат строкой или `Option` для всех полей. В проверенном случае single select это `Option` или `null` для пустого поля. Если проверяешь результат записи, получи задачу заново: ранее прочитанный объект может вернуть кешированное значение.
