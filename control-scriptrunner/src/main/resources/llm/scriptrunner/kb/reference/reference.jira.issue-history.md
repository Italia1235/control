---
id: reference.jira.issue-history
type: reference
title: Jira DC — Сохранённая история изменений (ChangeHistoryManager)
summary: ChangeHistoryManager.getChangeItemsForField(issue, fieldName) читает сохранённую историю для порядковых условий («впервые / во второй раз»). Отличай состояние, delta события и историю.
revision: 2
kinds: [listener, scheduled_job, console]
status: documented
sources: [https://docs.atlassian.com/software/jira/docs/api/10.3.24/com/atlassian/jira/issue/changehistory/ChangeHistoryManager.html]
---
## Когда нужна сохранённая история
- **Снимок состояния** (`issue.assignee`, `issue.priority`) показывает только текущее значение, не прошлые переходы.
- **Delta текущего события** (`event.changeLog`) показывает только изменения текущего апдейта, не число изменений за жизнь задачи.
- **Порядковое условие** («во второй раз назначили», «ранее уже было High») требует сохранённой истории через публичный Jira DC API `ChangeHistoryManager` (у HAPI нет встроенного обёртки для подсчёта порядковых изменений).

## Минимальный шаблон (явные входы `issue`, `fieldName`)
```groovy
import com.atlassian.jira.component.ComponentAccessor
import com.atlassian.jira.issue.Issue
import com.atlassian.jira.issue.history.ChangeItemBean

List<ChangeItemBean> items = ComponentAccessor.changeHistoryManager
        .getChangeItemsForField(issue, fieldName)

Set<Long> matchedGroupIds = new LinkedHashSet<>()
items.each { ChangeItemBean item ->
    boolean becameNonEmpty = !item.from && item.to
    if (becameNonEmpty) {
        matchedGroupIds.add(item.changeGroupId)
    }
}
int count = matchedGroupIds.size()
```

## Границы и ловушки
- **Группировка по ID, не по времени:** считай уникальные группы изменений по `item.changeGroupId` (не по timestamp: разные группы могут иметь одинаковое время).
- **Определение условия:** «второе назначение» не равно «второй раз пусто → заполнено», пока не решено, считаются ли переназначения (`userA → userB`) и начальное значение при создании.
- **Неполная история:** начальное значение на Create обычно не попадает в `ChangeItemBean`; после импорта или очистки БД история может быть неполной — отсутствие записей не доказывает «первый раз за жизнь».
- **Разница по точкам расширения:** `scheduled_job` и `console` читают только сохранённую историю (без `event`); `listener` сопоставляет текущий `event.changeLog` с уже сохранённой историей (проверь, включена ли текущая `changeGroupId`, чтобы не посчитать её дважды); `post_function` до сохранения ещё не видит текущее изменение в истории.
- Не добавляй молча `ClusterLockService`, issue properties или обещания exactly-once без явного требования.
