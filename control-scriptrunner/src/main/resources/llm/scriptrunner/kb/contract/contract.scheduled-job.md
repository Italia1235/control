---
id: contract.scheduled-job
type: contract
title: "ScriptRunner DC — Scheduled Job"
summary: "5-блочный контракт Scheduled Job: запуск по расписанию от настроенного actor без event/issue; потоковый iterator Issues.search, лимит пачки, перепроверка состояния перед записью."
revision: 4
kinds: [scheduled_job]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/jobs/custom-jobs.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/search-for-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/send-emails.md]
---
# Scheduled Job

## UI-настройка
**ScriptRunner → Jobs → Create Job → Custom scheduled job.**
- Задай **User** (actor исполнения: права поиска и записи ограничены именно им; не подставляй `admin` молча).
- Задай **Interval / Cron expression** (интервальный job может сработать сразу при старте Jira).

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `log` | `Logger` | никогда | ScriptRunner Job |
| `event` / `issue` | отсутствуют | всегда (нет контекстной задачи) | — |

## Канонический HAPI-скелет
Потоковый обход `Issues.search(jql)` (`IssueIterator`) через `.take(N).each { }` с учётом пустых меток в JQL, жёстким лимитом кандидатов (`.take(50)` считает и пропущенные) и перепроверкой актуального `dueDate` и меток перед `update`; пропуск задачи внутри замыкания — `return`:

```groovy
import com.adaptavist.hapi.jira.issues.Issues
import java.time.LocalDate

final String projectKey = null
final String overdueLabel = 'overdue-alert'
if (!projectKey) return
def today = LocalDate.now()
def jql = "project = ${projectKey} AND resolution IS EMPTY AND duedate < startOfDay() AND (labels IS EMPTY OR labels != ${overdueLabel})"
Issues.search(jql).take(50).each { listed ->
    def current = Issues.getByKey(listed.key)
    if (!current || current.projectObject?.key != projectKey || current.resolution != null) return
    if (!current.dueDate?.toLocalDateTime()?.toLocalDate()?.isBefore(today)) return
    if (!current.labels.any { it.label == overdueLabel }) current.update { setLabels { add(overdueLabel) } }
}
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| `Issues.search(jql).collect()` или `.size()` до обхода | Материализует всю выборку в память или исчерпывает итератор | Читай `IssueIterator` за один проход: `Issues.search(jql).take(N).each { issue -> … }`; для подсчёта — `Issues.count(jql)` |
| Цикл `for`/`while` по выборке или `continue`/`break` внутри `.each` | `continue`/`break` в замыкании не компилируются; ручной счётчик в `for` легко не учитывает пропущенные задачи | Циклы — только `.each { }`; лимит — `.take(N)` перед `.each`; пропуск элемента — `return` из замыкания |
| Широкий JQL без фильтра обработанных | Повторная обработка тех же задач и нагрузка на индекс | Сужай JQL по проекту, статусу/резолюции и маркеру обработанности |
| Запись без перечитывания задачи | Гонка при параллельном редактировании за время прохода | Перечитывай задачу (`Issues.getByKey`) и перепроверяй условие перед `update` |
| Перекрытие запусков / кластер / SMTP | Нет транзакционной атомарности и гарантии доставки писем | Делай действие идемпотентным; сводное письмо — через `Mail.send` без обещания доставки |

## Граница применимости
Если нужна реакция на конкретное изменение задачи, выбирай `listener`; если нужно просто рассылать список задач пользователям, достаточно штатной Jira Filter Subscription. Сначала верни полный Groovy, затем настройки Job (actor, cron/интервал, лимит пачки) и ограничения; неизвестные обязательные параметры оставь `null` с выходом, не подставляй `admin`. Просьба написать Job — это код, а не установка: настроить Custom scheduled job (cron с секундами, User, включение) через MCP может только `configure_scheduled_job` по отдельной явной просьбе, с preview и «да». `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; проверка черновика код не устанавливает и не выполняется.
