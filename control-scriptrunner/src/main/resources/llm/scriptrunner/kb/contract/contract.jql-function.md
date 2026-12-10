---
id: contract.jql-function
type: contract
title: "ScriptRunner DC — Custom JQL Function"
summary: "Custom JQL Function: сначала проверь обычный JQL; аргументы и контекст приходят в метод функции (например getValues с QueryLiteral), права обязательны, Lucene API Jira 9/10 не переносится в Jira 11."
revision: 1
kinds: [jql_function]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/jql-functions/custom-jql-functions.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/release-notes/breaking-changes/jira-11-search-api-upgrade-guide/upgrade-custom-jql-functions.md]
---
# Custom JQL Function

Если запрос выражается стандартным JQL или встроенной JQL-функцией ScriptRunner, собственный скрипт не нужен. Если без своей функции не обойтись, выбери документированную разновидность Custom JQL Function под тип операнда и возвращаемых литералов.

## Контракт вызова и производительность

Контекст поиска (`QueryCreationContext`), пользователь запроса и `FunctionOperand` передаются параметрами метода функции (например, `getValues(...)` для возврата `List<QueryLiteral>`), а не через bindings `issue` или `event`. Всегда соблюдай права вызывающего пользователя (не выполняй поиск в режиме обхода разрешений), ограничивай промежуточные выборки и не сканируй все задачи инстанса с разбором их полей или JSON на каждый поисковый вызов. Функция JQL никогда не мутирует данные.

## Межверсионная граница Jira Search API

Низкоуровневый поисковый API зависит от мажорной версии Jira: старые Lucene-классы и запросы из Jira 9/10 нельзя переносить в Jira 11 Search API. Привязывай низкоуровневые импорты к целевой версии Jira либо не выдумывай неподтверждённые сигнатуры. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
