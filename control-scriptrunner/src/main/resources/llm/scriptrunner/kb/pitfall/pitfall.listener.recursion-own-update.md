---
id: pitfall.listener.recursion-own-update
type: pitfall
title: Собственное обновление листенера может вызвать новое событие
summary: Выбери dispatch явно, предупреди о влиянии на другие автоматизации, проверь на стенде.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
critical: true
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-issues]
---
HAPI-запись может породить событие, на которое подписан этот же listener. Выбери стратегию dispatch явно; подавление события затрагивает и другие автоматизации, которые его ждут. Не подменяй проверку рекурсии обещанием из API или сравнением намерений в логах. Согласуй сторонние эффекты с пользователем и проверь их на стенде.
