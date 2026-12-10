---
id: pitfall.cloud-api-in-dc
type: pitfall
title: Cloud API не подходит для Jira Data Center
summary: Локальный HAPI и Jira API вместо вызова REST своего экземпляра из listener.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi]
---
Groovy в listener Jira Data Center выполняется внутри Jira. Не переноси из Cloud скрипта HTTP-вызовы собственной Jira, токены и bindings. Для чтения и записи значения используй HAPI проверенной пары; узкая проверка применимости через Jira Java API не требует сети или секретов.
