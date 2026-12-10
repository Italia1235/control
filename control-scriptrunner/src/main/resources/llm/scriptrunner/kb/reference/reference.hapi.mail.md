---
id: reference.hapi.mail
type: reference
title: HAPI — Отправить письмо
summary: Mail.send { setTo(address); setSubject(subject); setBody(body) } ставит письмо в очередь Jira. Для готового адреса Jira-пользователя не ищи; очередь не подтверждает доставку.
revision: 2
kinds: [listener, post_function, scheduled_job, mail_handler, rest_endpoint, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/send-emails.md]
---
Общая справка для Groovy-скриптов ScriptRunner for Jira Data Center. Здесь `recipientAddress`, `subjectText` и `bodyText` — строки, подготовленные вызывающим скриптом. Передай готовый email в `setTo`: для этого не надо искать Jira-пользователя или менять исполнителя.

```groovy
import com.adaptavist.hapi.jira.mail.Mail

Mail.send {
    setTo(recipientAddress)
    setSubject(subjectText)
    setBody(bodyText)
}
```

Нужен настроенный исходящий SMTP Jira. Вызов ставит письмо в очередь; успешный возврат не подтверждает доставку. Если автоматизация повторно обработает то же событие и снова вызовет `Mail.send`, письмо может уйти повторно. Пример показывает API, а не стендовую проверку доставки.
