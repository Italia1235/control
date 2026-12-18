---
id: contract.condition
type: contract
title: "ScriptRunner DC — Workflow Condition"
summary: "5-блочный контракт Condition: управляет видимостью перехода до запуска без записи данных; различает boolean Simple Scripted Condition и passesCondition в Custom Script Condition."
revision: 4
kinds: [condition]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/conditions/simple-scripted-condition.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/conditions/custom-script-condition.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-users.md]
---
# Workflow Condition

## UI-настройка
**Workflow → нужный переход → Conditions → Add condition → Script Condition [ScriptRunner].**
- **Simple scripted condition** — возвращает `boolean`-выражение (предпочтительно для короткого предиката).
- **Custom script condition** — задаёт явную булеву переменную `passesCondition = ...` (не смешивай контракты двух режимов).

## Bindings
| Переменная | Java-тип | Когда null | Источник |
| --- | --- | --- | --- |
| `issue` | `Issue` | никогда | ScriptRunner Condition |
| `transientVars` | `Map<String, Object>` | никогда (ключи зависят от контекста) | OSWorkflow |
| `passesCondition` | `boolean` (только Custom) | по умолчанию `true` — задавай явно | ScriptRunner Custom Condition |
| `log` | `Logger` | никогда | ScriptRunner |

## Канонический HAPI-скелет
Custom Script Condition: переход доступен только назначенному согласующему из custom field и не самому исполнителю задачи (для Simple Scripted Condition верни то же булево выражение без присваивания `passesCondition`):

```groovy
import com.adaptavist.hapi.jira.users.Users
import com.atlassian.jira.user.ApplicationUser

final String approverField = 'Approver'
def current = Users.loggedInUser
def approver = issue.getCustomFieldValue(approverField) as ApplicationUser

passesCondition = current != null &&
    approver != null &&
    current.key == approver.key &&
    current.key != issue.assignee?.key
```

## Ловушки
| Симптом / условие | Реальный баг | Конкретная защита |
| --- | --- | --- |
| В Custom Condition пишут `return false` без `passesCondition` | Контракт Custom ожидает переменную `passesCondition` | Явно присваивай `passesCondition = <bool>` или выбирай Simple Scripted Condition |
| Проверяют `Users.loggedInUser` вместо `issue.assignee` для условия об исполнителе | Проверяет зрителя, а не исполнителя задачи | Для исполнителя читай `issue.assignee`, для текущего пользователя — `Users.loggedInUser` |
| Ожидают сообщение об ошибке ввода на экране перехода | Condition скрывает кнопку до открытия экрана | Для отказа с сообщением по полям/комментарию нужен `validator` |
| Побочные эффекты / запись при расчёте | Выполняется на каждый просмотр задачи | Condition строго read-only и дешёвый по времени |

## Граница применимости
Штатные условия (`configure_workflow`, `addConditions` с `operator: "AND"`, чтение: `get_workflow_conditions`) покрывают шаблоны `group`, `project_role`, `only_reporter`, `only_assignee`, `hide_transition`, `users`, `user_in_fields`, `previous_status` (с `invert` для `project_role`/`users`/`user_in_fields`; у `previous_status` — встроенного условия ScriptRunner — `invert` нет).

«Пришла из статуса» и «когда-либо была в статусе» — `previous_status` на переходе, кроме начального Create: Control пишет встроенное условие ScriptRunner «Checks the issue has been in a status previously» (`PreviousStatusCondition`), поэтому нужен ScriptRunner, как для `project_role`. Передай `statusId` строкой (ID из `get_workflow` или `list_statuses`, не имя) и явный `mode`: `IMMEDIATELY_PREVIOUS` — непосредственно предыдущий статус; `ANY_PREVIOUS` — задача когда-либо была в статусе, включая текущее пребывание. `invert` у `previous_status` нет; отрицание («никогда не была в статусе») штатно не выражается — это Groovy `condition`.

Если запрос полностью покрыт `configure_workflow` и нужно настроить эту Jira — не пиши Groovy: перейди к read (`get_workflow` + `get_workflow_conditions`) → `configure_workflow` (`dryRun=true`) → таблица последствий → подтверждение → `start_operation`; если явно запрошен Groovy — укажи альтернативу `configure_workflow` и дай Groovy. Groovy `condition` нужен для OR-логики, сравнения значений полей (`approver != assignee`) и проверок связанных задач. Сначала дай полный Groovy, точный режим (Simple или Custom), переход и ограничения; неизвестные обязательные параметры оставляй незаданными с безопасным отказом (`false`), не подставляй `admin`. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
