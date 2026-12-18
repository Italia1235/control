---
id: contract.select
type: contract
title: "ScriptRunner DC — выбор: штатный control или точка расширения"
summary: "Сначала штатный control (set_field_required, configure_workflow → dryRun=true); иначе выбери kind: listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console."
revision: 3
kinds: [select]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/best-practices/binding-variables.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/jobs/custom-jobs.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/behaviours/api-quick-reference.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/validators/custom-validators.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/jql-functions/custom-jql-functions.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/mail-handler.md]
---
# Выбор: штатный `control` или ScriptRunner DC

## 1. Штатный `control` vs Groovy
- Обязательность на Create: `set_field_required` (динамика формы → `behaviour`).
- Переход — валидатор: `configure_workflow` (`required_fields`, `comment_required`); условная проверка (при смене поля) → `validator`.
- Доступ к переходу (AND): `configure_workflow` (`group`, `project_role`, `only_reporter`, `only_assignee`, `hide_transition`, `users`, `user_in_fields`, `previous_status`); OR/сравнение полей → `condition`.
- Переход — действие: `configure_workflow` (`assign_to_reporter`, `assign_to_current_user`, `update_issue_field` для `priority`/`summary`/`description`/`environment`, `copy_existing`, `resolution`); custom fields, расчёты, другая задача → `post_function`.

Для настройки этой Jira штатным `control`: чтение → `dryRun=true` → таблица → подтверждение → `start_operation`, без Groovy. Если явно запрошен Groovy — укажи альтернативу и дай Groovy.

## 2. Выбор `kind` → `search_scriptrunner_knowledge(kind=...)`
- Событие Jira: `listener`; действие перехода: `post_function`; отказ перехода: `validator`; видимость перехода: `condition`.
- Форма Create/Edit/Transition: `behaviour`; расписание: `scheduled_job`; read-only поле: `script_field`; JQL: `jql_function`.
- Входящая почта (не `Mail.send`): `mail_handler`; HTTP (если мало REST): `rest_endpoint`; UI-элемент (не права): `fragment`; разово: `console`.

При развилке задай один вопрос. Не переноси `event`/`issue`/`FormField`. `DOCUMENTED_ONLY` — документация DC без стендовой проверки.
