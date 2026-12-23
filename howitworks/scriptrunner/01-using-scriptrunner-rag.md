# 1. How to use the ScriptRunner knowledge base

For a Jira Data Center administrator who asks the assistant to write Groovy. How it is built and works inside the plugin: [part 2](02-scriptrunner-rag-in-control.md).

**What you get:** a script draft. Control gives the model local documentation through MCP, the model writes the code. A request "write a script" does not create a listener, run Groovy or send an email.

Installing a Listener (`configure_listener`), setting up a Custom scheduled job (`configure_scheduled_job`) and installing or changing inline Groovy in a Behaviour (`configure_behaviour_script`) each need a separate explicit request: the model shows a preview with the full code, the scope and the warnings, and writes only after your "yes".

## Instructions: from request to code

1. Connect the `jira-control` MCP to your client with Jira administrator rights. Connecting a client is described in the [README](../../README.md#connecting-a-client).
2. Write **what happened**, **under which condition** and **what should change**. Name the project, address or required values if you already know them. Do not list HAPI classes and do not tell the model which cards to read.
3. Check the first substantive answer: the full Groovy, then the subscription event, the scope and any required parameters left unset. Before showing a Groovy block, the assistant checks it with `check_scriptrunner_draft`; a block is presented as ready only if the last check of exactly that code and configuration returned `CHECKED` without errors. Otherwise the answer must say that the draft is not verified.
4. When the script is for the connected Jira and needs IDs (a custom field and its options, a priority, a link type, a transition event, a project role), the assistant reads them with Control's read-only tools and substitutes a value only on exactly one exact match. If there is no single exact match (for example, the login of a separate assignee is unknown), the draft may keep the parameter explicitly unset; until it is filled, the code must exit without side effects.
5. To run the script, set it up separately in ScriptRunner and test it on test data. Use a test address for email. Neither the generated code, nor the check, nor the samples in the knowledge base prove that it works on your instance.

If Control can do the job itself (a required field, workflow validators, conditions and post functions), the assistant offers the usual preview and confirmation instead of Groovy. If you explicitly asked for Groovy, it mentions the native alternative and still returns the script.

```mermaid
sequenceDiagram
    participant U as User
    participant A as Assistant
    participant C as Control MCP
    U->>A: Event, condition, action
    A->>C: search_scriptrunner_knowledge
    C-->>A: Contract, mandatory pitfalls, catalog
    opt API details needed
        A->>C: get_scriptrunner_knowledge with the chosen IDs
        C-->>A: Full card texts
    end
    A->>C: check_scriptrunner_draft with the Groovy and its configuration
    C-->>A: CHECKED or UNPARSEABLE, errors, warnings, questions
    A-->>U: Groovy and the settings to check
```

### An example request without API names

> Write a listener for Jira DC. In DEMO, when the assignee of an existing issue changes from empty to someone, send an email to `qa@example.test`: subject — the issue key, body — "Assignee set". Do not send an email when an issue is created with an assignee or when it is reassigned.

The model must find the mail reference itself and use `Mail.send`. A known email is not a reason to look up a Jira user or change the assignee through `Users`. If an action with watchers is added to the email, the API for it is chosen separately: using HAPI for one action does not oblige the model to find a HAPI counterpart for another one if there is none.

| Check on a test issue | Expected |
|---|---|
| Empty → assigned | One request to send the email in a normal sequential scenario; correct address, subject and body |
| Assignee A → B | No email is queued |
| Assigned → unassigned, or only the description changed | No email is queued |
| Issue created with an assignee, or outside DEMO | No email is queued |

`Mail.send` puts the email into the Jira mail queue. Checking the queue and checking delivery are different checks. If you need a guarantee against repeated delivery of the event, that is a separate requirement: one test with a manual issue change does not prove it.

### How to write conditions that depend on history

| If you need | Write it like this |
|---|---|
| To react to a state | "On issue update, if it currently has no assignee" |
| To react to a change in this event | "If this update changed the assignee from empty to someone" |
| To react to a count over the issue's lifetime | "Only on the second assignment in the whole history; count the assignment at creation, do not count reassignment A → B" |

The current state is read from the issue, a change in the current event from `event.changeLog`. A count over the issue's lifetime needs the stored history (the `reference.jira.issue-history` card, `ChangeHistoryManager`) and an explicit counting rule; the absence of records does not prove that there were no assignments.

## If the answer is not right

| What you see | What to check |
|---|---|
| A simple task, but the model asks to compare versions instead of writing code | In the `search` trace, check whether the contract came back. `MISMATCH` with the reference received does not forbid writing a draft. |
| For the email the model used the Jira mail queue directly | Check that the catalog contains `reference.hapi.mail` and that the model requested it through `get`. If it did and still bypassed the known HAPI, the problem is the choice of API, not a missing card. |
| Only one of two actions is implemented | Go through the answer for both effects. Getting a user or the list of watchers does not mean changing them or sending an email. |
| The knowledge base returned a refusal | A draft on known APIs with a short note about the actual limitation is expected. A permission refusal does not allow bypassing MCP, and without ScriptRunner the code will not run on this instance. |
| The code looks plausible, but does not compile or does the wrong thing | Name the line, the exact error and the test event. A card being present, a correct MCP request and `CHECKED` prove nothing about running the generated script. |

Besides listeners, the knowledge base covers post functions, validators, conditions, behaviours, scheduled jobs, script fields, JQL functions, mail handlers, REST endpoints, fragments and the console; if the kind of script is unclear from the request, the model first asks the knowledge base to choose it. The general Mail, Users, Groups and Issues references fit several kinds. Do not use `event.issue` just because the listener example contains `event`: the inputs and the moment of execution depend on the kind of script.
