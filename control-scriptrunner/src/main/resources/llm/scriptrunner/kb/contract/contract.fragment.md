---
id: contract.fragment
type: contract
title: "ScriptRunner DC — UI Fragment (Web Item и Web Panel)"
summary: "Fragment: Web Item для ссылки/кнопки (jiraHelper, issue зависит от страницы), Web Panel для рендера (context, writer). Без мутаций при рендере; скрытие UI-элемента не заменяет серверную авторизацию."
revision: 1
kinds: [fragment]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/fragments/web-item.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/fragments/web-panel.md]
---
# UI Fragment: Web Item и Web Panel

Выбери **Web Item** для добавления ссылки или кнопки в секцию интерфейса, либо **Web Panel** для рендеринга информационного блока на странице.

## Входы по типу фрагмента и месту

Доступные переменные зависят от вида фрагмента и конкретной UI-локации (`location`):
- В условии (**Condition**) Web Item документированы `jiraHelper` и `issue`, только если выбранная секция действительно находится на странице задачи — вне контекста задачи `issue` может отсутствовать (`null`).
- В провайдере/рендере **Web Panel** документированы `context` и `writer` — не путай их с переменными условия Web Item и не предполагай наличие `context.issue` во всех локациях.

## Границы

Никогда не изменяй данные Jira при вычислении условия видимости или рендеринге панели. UI-видимость **не является авторизацией**: скрытие кнопки или ссылки в интерфейсе не защищает целевой REST endpoint, переход workflow или страницу — права всегда проверяются на сервере в самой целевой операции. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
