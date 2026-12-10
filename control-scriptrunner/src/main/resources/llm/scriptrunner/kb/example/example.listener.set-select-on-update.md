---
id: example.listener.set-select-on-update
type: example
title: Issue Updated — задать опцию single select
summary: Готовый сценарий с проверкой проекта, типа, configId и сохранённого optionId; запись через HAPI.
revision: 3
kinds: [listener]
status: verified
verifiedOn: [{kind: listener, jira: '10.3.24', scriptRunner: '9.47.0', date: '2026-12-01', evidence: LOCAL-023-HAPI-1}]
requires: [recipe.listener.scope-check, recipe.field.set-select-option-in-context, recipe.issue.compare-before-write, recipe.issue.update-dispatch-choice, recipe.user.run-as]
grounding: [list_projects, list_issue_types, get_field_contexts]
sources: [https://docs.adaptavist.com/sr4js/latest/hapi/update-fields, https://docs.adaptavist.com/sr4js/latest/hapi/update-issues]
---
# Issue Updated: выбрать опцию по ID

Настрой событие и проект в UI. Определи configId для типа задачи и одну включённую опцию верхнего уровня по точному значению. Назови исполнителя и явно согласуй с пользователем подавление события (и почты), прежде чем использовать этот вариант. Плейсхолдеры заменяются подтверждёнными значениями.

```groovy
import com.atlassian.jira.component.ComponentAccessor
import com.atlassian.jira.event.issue.IssueEvent
import com.atlassian.jira.event.type.EventDispatchOption
import com.atlassian.jira.issue.customfields.option.Option
import com.adaptavist.hapi.jira.users.Users
import com.adaptavist.hapi.jira.issues.Issues
if (!(event instanceof IssueEvent)) return
final def sourceIssue = event.issue
def inScope = { issue ->
    issue.projectObject.key == '<PROJECT_KEY>' && issue.issueType.name == '<ISSUE_TYPE_NAME>'
}
if (!inScope(sourceIssue)) return
final Long fieldId = '<FIELD_ID>'.toLong()
final Long optionId = '<OPTION_ID>'.toLong()
final Long configId = '<CONFIG_ID>'.toLong()

Users.runAs('<TECHNICAL_USERNAME>') {
    def issue = Issues.getByKey(sourceIssue.key)
    if (!inScope(issue)) return
    def field = ComponentAccessor.customFieldManager.getCustomFieldObject(fieldId)
    def config = field?.getRelevantConfig(issue)
    if (config?.id != configId) return
    def option = ComponentAccessor.optionsManager.getOptions(config).find { candidate ->
        candidate.optionId == optionId && !candidate.disabled && candidate.parentOption == null
    }
    if (!option) return
    Option current = issue.getCustomFieldValue(fieldId) as Option
    if (current?.optionId == optionId) return
    issue.update {
        setCustomFieldValue(fieldId) { set(optionId) }
        setEventDispatchOption(EventDispatchOption.DO_NOT_DISPATCH)
        setSendEmail(false)
    }
}
```

Jira API в этом примере используется только для проверки принадлежности опции применимой конфигурации задачи. Изменение значения и повторное событие проверяются отдельно от количества сохранений и повторной доставки того же события.

Фильтр по имени типа — адаптация стендового примера с ID.
