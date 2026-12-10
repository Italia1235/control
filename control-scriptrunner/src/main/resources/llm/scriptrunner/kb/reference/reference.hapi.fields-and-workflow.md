---
id: reference.hapi.fields-and-workflow
type: reference
title: "HAPI — поля, создание и переход"
summary: "issue.set { … } для текущей задачи перехода до сохранения, issue.update { … } для отдельной сохранённой задачи. Issues.create(projectKey, typeName) { … }; issue.transition(actionName) выполняет действие, а не установку статуса."
revision: 1
kinds: [listener, post_function, validator, condition, behaviour, scheduled_job, script_field, jql_function, mail_handler, rest_endpoint, fragment, console]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/update-fields.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/create-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/hapi/transition-issues.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/workflows/post-functions/custom-post-functions.md]
---
# Поля, создание и переход

Для текущей задачи post-function меняй объект перехода через `issue.set { … }` до стандартного сохранения. Для другой сохранённой задачи и для обычного редактирования — `issue.update { … }`, с проверкой необходимости записи. Если условие зависит от значения custom field, получи его по подтверждённому имени или numeric ID и используй фактический тип; пользователь, option, дата и Assets-объект не взаимозаменяемы. Опцию проверяй в контексте целевой задачи. Для коллекций добавляй/удаляй требуемое значение, не подменяй весь набор.

`Issues.create(projectKey, typeName) { setSummary(summary) }` создаёт задачу при условии, что заполнены все обязательные поля и actor имеет соответствующие права. `parent.createSubTask(typeName) { … }` — именно подзадача, не обычная Task со связью. Для обычной Task сначала создай её, затем установи нужную связь; верни/заложи в отчёт ключ созданной задачи при сбое связи. Не утверждай откат или отсутствие гонки после обычной проверки наличия.

`issue.transition(actionName) { … }` запускает действие workflow по имени, не пишет напрямую статус. Для нужного комментария **в составе** перехода или обновления применяй `setComment(body)` внутри соответствующего блока; не заменяй отдельный комментарий полным обновлением. Обычные права, conditions и validators сохраняются. Не делай повторный переход той же задачи внутри её custom post-function.
