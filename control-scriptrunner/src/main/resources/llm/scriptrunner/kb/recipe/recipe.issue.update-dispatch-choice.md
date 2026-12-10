---
id: recipe.issue.update-dispatch-choice
type: recipe
title: Выбрать dispatch при собственной записи листенера
summary: HAPI update может инициировать новый listener callback; настрой dispatch и уведомления осознанно.
revision: 2
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
requires: [recipe.hapi.update-issue]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-issues]
---
Если пользователь согласовал, что собственная запись не должна порождать Issue Updated и почту, задай оба параметра в HAPI update. Это влияет и на других подписчиков; не подавляй событие молча. При сохранении dispatch проверяй повторные вызовы отдельно.

```groovy
import com.atlassian.jira.event.type.EventDispatchOption
issue.update {
    setCustomFieldValue(fieldId) { set(optionId) }
    setEventDispatchOption(EventDispatchOption.DO_NOT_DISPATCH)
    setSendEmail(false)
}
```
