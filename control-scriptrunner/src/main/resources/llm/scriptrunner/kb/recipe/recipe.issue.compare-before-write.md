---
id: recipe.issue.compare-before-write
type: recipe
title: Не сохранять задачу повторно при том же optionId
summary: Сравни текущее и целевое значение по ID до update, включая пустое поле.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
requires: [recipe.field.read-select-value]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
Читай значение у актуальной задачи, а не из старого снимка. `optionId` отличает одноимённые опции. Если значение совпало, выходи до блока изменения.

```groovy
import com.atlassian.jira.issue.customfields.option.Option
Option previous = issue.getCustomFieldValue(fieldId) as Option
if (previous?.optionId == optionId) return
```

Это не блокировка от параллельных событий. Число реально выполненных записей проверяй независимо от истории значения.
