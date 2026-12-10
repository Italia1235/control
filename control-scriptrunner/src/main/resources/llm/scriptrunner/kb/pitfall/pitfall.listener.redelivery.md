---
id: pitfall.listener.redelivery
type: pitfall
title: Повторное событие не должно снова менять значение
summary: Читай текущее состояние, сравнивай optionId, не обещай exactly-once.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
critical: true
sources: [https://docs.adaptavist.com/sr4js/latest/features/listeners/custom-listener, https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
Не делай запись без проверки текущего значения. Сравнение optionId защищает последовательный сценарий, но между чтением и записью возможны конкурирующие события. Не заявляй exactly-once. Два ручных редактирования создают два разных события, а не повторную доставку одного; одна строка истории не доказывает один вызов API записи.
