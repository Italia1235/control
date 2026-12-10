---
id: recipe.issue.reindex-after-update
type: recipe
title: Проверить переиндексацию после обновления через HAPI
summary: Проверь видимость изменения в поиске; не добавляй явный reindex по умолчанию.
revision: 2
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/reindex-issues]
---
В документации HAPI указан автоматический reindex при `issue.update`. Проверь поиск на точной паре и для выбранного dispatch; чтение самой задачи не доказывает обновление индекса. После записи сверяй актуальное значение, не добавляй ручной reindex без установленной необходимости (`assert` ниже предназначен только для проверки в тесте, не для production listener).

```groovy
import com.atlassian.jira.issue.customfields.option.Option
Option observed = issue.refresh().getCustomFieldValue(fieldId) as Option
assert observed?.optionId == optionId
```
