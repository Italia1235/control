---
id: recipe.listener.logging
type: recipe
title: Логировать решение листенера без чувствительных данных
summary: Логируй ветку и результат; не записывай содержимое задачи, секреты и весь объект события.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
sources: [https://docs.adaptavist.com/sr4js/latest/features/listeners/custom-listener]
---
Пиши короткие диагностические сообщения. Не включай source, значения пользовательских полей, токены или персональные данные. Лог попытки изменения не доказывает успешное изменение или отсутствие повторов.

```groovy
if (currentOptionId == optionId) {
    log.debug('Single-select already has the desired option; no write requested')
    return
}
```
