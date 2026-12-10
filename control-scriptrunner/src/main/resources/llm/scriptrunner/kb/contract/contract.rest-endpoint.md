---
id: contract.rest-endpoint
type: contract
title: "ScriptRunner DC — Custom REST Endpoint"
summary: "REST Endpoint: штатный REST первым; ограничивай группы доступа, валидируй вход и проверяй права вызывающего пользователя на саму задачу. Импорты servlet зависят от версии: SR 9.x — javax, SR 10.x — jakarta."
revision: 1
kinds: [rest_endpoint]
status: documented
sources: [https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/rest-endpoints.md, https://github.com/Adaptavist/scriptrunner-skills/blob/d92804c797b528655b7d92e47110276a3076558f/skills/scriptrunner-documentation/references/docs/data-center/features/rest-endpoints/get-the-user-making-the-request.md]
---
# Custom REST Endpoint

Для стандартного чтения или интеграции сначала используй штатный REST API Jira Data Center. Если необходим собственный endpoint, ограничь доступ нужными группами (`groups`), валидируй параметры query/path/body и формируй минимальный явный ответ.

## Авторизация и безопасность

Определяй фактического аутентифицированного пользователя запроса и проверяй его права на конкретную целевую задачу (например, `Browse` для чтения): сам по себе допуск к HTTP-маршруту endpoint не даёт права видеть или менять произвольные задачи. Не превращай запрос на закрытое чтение в мутацию или анонимный публичный endpoint и не переключай выполнение на `admin` ради обхода прав.

## Межверсионная граница Servlet API

Сигнатура closure и пакеты servlet зависят от линейки версий: в документированных примерах для ScriptRunner 9.x (Jira 10) используется `javax.servlet` (`javax.servlet.http.HttpServletRequest`), а для ScriptRunner 10.x (Jira 11) — `jakarta.servlet`. Указывай вариант под целевую пару и не обещай универсальный импорт сразу для обеих линеек. `DOCUMENTED_ONLY` — документация Adaptavist DC без стендовой проверки; код не устанавливается и не выполняется.
