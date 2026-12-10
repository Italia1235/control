---
id: contract.mail-handler
type: contract
title: "ScriptRunner DC — входящий Mail Handler"
summary: "Mail Handler получает message, messageHandlerContext и опциональный nonQuotedMessageBody. Нет встроенного issue или подтверждения подлинности отправителя: без доверенных предусловий запись пропускай."
revision: 1
kinds: [mail_handler]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/mail-handler.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/work-with-jira-service-management.md]
---
# Входящий Mail Handler

Настрой входящий ScriptRunner Mail Handler (не путай с исходящей отправкой `Mail.send`). В binding документированы `message`, `messageHandlerContext` и `nonQuotedMessageBody` (при включённой опции Strip Quotes). Готового `issue` или `verifiedSender` в binding нет: чтение темы, текста и заголовков само по себе не определяет целевую задачу и не подтверждает личность отправителя.

## Граница доверия и записи

Требуй два явных проверенных предусловия интеграции до любой записи:
1. Доверенная проверка подлинности письма на входе (например, подтверждённый почтовый шлюз/заголовок); заголовок `From` и наличие Jira-пользователя с таким email сами по себе **не доказывают подлинность**.
2. Однозначное сопоставление письма с целевой задачей Jira и проверка прав исполнителя на действие.

Если любое предусловие или право не подтверждено — не создавай и не комментируй задачу, заверши обработку безопасно. Для внутреннего комментария в Jira Service Management используй документированный JSM HAPI `issue.addComment(body) { internal() }`; публичный комментарий не является допустимым fallback. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
