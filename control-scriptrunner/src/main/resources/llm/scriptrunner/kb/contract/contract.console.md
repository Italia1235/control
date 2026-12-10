---
id: contract.console
type: contract
title: "ScriptRunner DC — Script Console"
summary: "Script Console — разовый ручной запуск администратором с явно заданными входами (например Issues.getByKey(key)), без issue/event bindings и без записи при запросах на чтение."
revision: 2
kinds: [console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/script-console.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/best-practices/binding-variables.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/search-for-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-issues.md]
---
# Script Console

Script Console предназначена для разового ручного запуска администратором. В ней нет issue-specific bindings (`issue`, `event`, `transientVars`) и не стоит полагаться на наличие `log` во всех режимах: задавай входные параметры явно в начале скрипта (например `final String issueKey = ...`, затем `def issue = Issues.getByKey(issueKey)`) и возвращай явный результат выражения.

## Вывод результата

- **Запрещено использовать `print`, `println`, `printf`, `System.out`, `System.err`**: в Jira DC Script Console stdout уходит в серверный лог (`catalina.out`) и не отображается в UI консоли.
- **Канонический паттерн вывода:** собирай все строки отчёта (включая dry-run, сводку и ошибки) в `List<String> lines = []` или `StringBuilder` и возвращай их итоговым выражением `return lines.join('\n')`.

## Границы безопасности

- Для запросов на диагностику, проверку или просмотр скрипт обязан быть строго read-only без мутаций.
- Если запрошена разовая запись, проверяй входные параметры и актуальное состояние до изменения и ограничивай объём выборки.
- Не выдавай чтение за сохранение, а подготовленный черновик — за уже выполненную операцию на сервере; удалённый запуск Console через внешние вызовы не используется.

Сначала верни полный Groovy-скрипт с явными входными константами и ранним выходом при незаданных обязательных параметрах, затем кратко укажи порядок ручного запуска и ограничения. Не подставляй вымышленные ключи или `admin`. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; ответ не исполняет код.
