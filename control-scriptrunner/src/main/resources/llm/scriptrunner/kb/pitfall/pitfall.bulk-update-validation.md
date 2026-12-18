---
id: pitfall.bulk-update-validation
type: pitfall
title: IssueUpdateValidationException при массовом issue.update
summary: Сохрани HAPI, пропусти невалидные задачи и покажи ключи с причиной. Обход валидации требует отдельного согласия.
revision: 1
kinds: [console, scheduled_job]
status: documented
critical: true
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-issues.md]
---
Если массовый `issue.update` падает на валидации другого поля (например, Assets Filter Scopes), не меняй это поле и не переписывай скрипт на ComponentAccessor.

Импортируй `com.adaptavist.hapi.jira.issues.exceptions.IssueUpdateValidationException`. Перед циклом объяви `def skipped = []`. Внутри `.each` оберни только `issue.update { … }` в `try`, затем `catch (IssueUpdateValidationException e) { skipped << (issue.key + ': ' + e.message); return }`. Не лови `Throwable`. Засчитывай только успешные записи. В отчёте покажи `skipped` с ключами и причинами в формате `KEY-123: customfield_N …` из сообщения Jira.

Спроси: «Оставляем пропущенные задачи для разбора или нужен принудительный точечный апдейт в обход валидации чужого поля?» Без отдельного согласия не добавляй обход даже как fallback. При согласии ограничь запись согласованными задачами и полем, объясни риск и используй `Users.loggedInUser`, не `ComponentAccessor.jiraAuthenticationContext`.
