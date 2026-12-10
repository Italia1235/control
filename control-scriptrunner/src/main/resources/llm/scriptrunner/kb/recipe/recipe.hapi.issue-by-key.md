---
id: recipe.hapi.issue-by-key
type: recipe
title: HAPI — получить задачу по ключу
summary: Issues.getByKey читает известную задачу по ключу; это не поиск по JQL. Получай задачу от имени нужного исполнителя.
revision: 1
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-issues]
---
Если известен точный ключ задачи, передай его строкой. Вместо плейсхолдера можно взять ключ из уже полученной задачи. Для этой операции не нужны ни событие, ни JQL.

```groovy
import com.adaptavist.hapi.jira.issues.Issues
def issue = Issues.getByKey('<ISSUE_KEY>')
```

Если сценарий использует `runAs`, получай задачу внутри его блока. Ограничения проекта и типа перед записью проверяй на заново полученной задаче, а не только на прежнем объекте. Чтение по ключу не блокирует последующие изменения.
