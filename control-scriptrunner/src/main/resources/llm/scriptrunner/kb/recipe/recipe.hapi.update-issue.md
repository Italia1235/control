---
id: recipe.hapi.update-issue
type: recipe
title: HAPI — сохранить изменение задачи
summary: issue.update сохраняет изменения, заданные внутри блока. Пример проверенного сеттера — single select по числовым ID поля и опции.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-issues, https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
`update` — запись в Jira, а не изменение локальной копии `issue`. Входы примера: задача и два разных `Long` — ID поля single select (`fieldId`) и ID включённой опции верхнего уровня в конфигурации этой задачи (`optionId`). Вызывай блок только если текущее значение отличается.

```groovy
issue.update {
    setCustomFieldValue(fieldId) { set(optionId) }
}
```

Форма сеттера относится к single select, а не к произвольному типу поля. Фрагмент не отключает событие и почту. Для записи из листенера согласуй исполнителя и отдельно реши, должны ли сработать уведомления и другие подписчики.
