---
id: contract.scheduled-job
type: contract
title: "ScriptRunner DC — Scheduled Job"
summary: "5-блочный контракт Scheduled Job: запуск по расписанию от настроенного actor без event/issue; потоковый iterator Issues.search, лимит пачки, перепроверка состояния перед записью."
revision: 2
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
Потоковый обход `Issues.search(jql)` (`IssueIterator`) с учётом пустых меток в JQL, жёстким лимитом перечитываний (`inspected < 50`) и перепроверкой актуального `dueDate` и меток перед `update`:

```groovy
import com.adaptavist.hapi.jira.issues.Issues
import java.time.LocalDate

final String projectKey = null
final String overdueLabel = 'overdue-alert'
if (!projectKey) return
def today = LocalDate.now()
def jql = "project = ${projectKey} AND resolution IS EMPTY AND duedate < startOfDay() AND (labels IS EMPTY OR labels != ${overdueLabel})"
int inspected = 0
for (def cursor = Issues.search(jql); cursor.hasNext() && inspected < 50; inspected++) {
    def current = Issues.getByKey(cursor.next().key)
    if (!current || current.projectObject?.key != projectKey || current.resolution != null) continue
    if (!current.dueDate?.toLocalDateTime()?.toLocalDate()?.isBefore(today)) continue
    if (!current.labels.any { it.label == overdueLabel }) current.update { setLabels { add(overdueLabel) } }
}
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| `Issues.search(jql).collect()` или `.size()` до обхода | Материализует всю выборку в память или исчерпывает итератор | Читай `IssueIterator` за один проход с `batchLimit`; для подсчёта — `Issues.count(jql)` |
| Широкий JQL без фильтра обработанных | Повторная обработка тех же задач и нагрузка на индекс | Сужай JQL по проекту, статусу/резолюции и маркеру обработанности |
| Запись без перечитывания задачи | Гонка при параллельном редактировании за время прохода | Перечитывай задачу (`Issues.getByKey`) и перепроверяй условие перед `update` |
| Перекрытие запусков / кластер / SMTP | Нет транзакционной атомарности и гарантии доставки писем | Делай действие идемпотентным; сводное письмо — через `Mail.send` без обещания доставки |

## Граница применимости
Если нужна реакция на конкретное изменение задачи, выбирай `listener`; если нужно просто рассылать список задач пользователям, достаточно штатной Jira Filter Subscription. Сначала верни полный Groovy, затем настройки Job (actor, cron/интервал, лимит пачки) и ограничения; неизвестные обязательные параметры оставь `null` с выходом, не подставляй `admin`. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
