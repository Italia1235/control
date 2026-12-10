---
id: pitfall.field.option-from-other-config
type: pitfall
title: Одинаковые названия опций в разных конфигурациях
summary: Отбирай подходящую опцию по configId, а не по имени во всём поле или порядку выдачи.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
critical: true
grounding: [get_field_contexts]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-fields]
---
Проектный контекст затеняет глобальный. Сначала определи применимый к проекту контекст и сопоставь тип задачи с `configId`. Затем среди опций этого `configId` выбери включённую опцию верхнего уровня с точным значением. Не используй опцию из соседней конфигурации того же контекста или другого проекта. Если результат не единственный, остановись и уточни. В listener проверь применимость опции к самой задаче перед записью.
