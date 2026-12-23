# Release history

Before upgrading, wait until running operations finish. After upgrading, reconnect your MCP client so it reloads the tool catalog.

## 1.5.0 — 2026-12-23

### ScriptRunner

- `get_listeners`: reads ScriptRunner listeners (state, events, projects); for a Custom Listener read by ID it returns the whole inline code with secrets masked.
- `configure_listener`: creates, changes, enables and disables a ScriptRunner Custom Listener with inline Groovy code after a preview and confirmation; the syntax is checked before anything is written. There is no undo and no deletion. On a ScriptRunner version outside 9.46.x the preview warns; only an incompatible structure is refused.
- `get_scheduled_jobs`: reads ScriptRunner Jobs (schedule, user, state); for a Custom scheduled job read by ID it returns the whole inline code with secrets masked.
- `configure_scheduled_job`: creates, changes, enables and disables a ScriptRunner Custom scheduled job with a cron expression, user and inline Groovy code after a preview and confirmation. Jobs are not run or deleted and there is no undo. On a ScriptRunner version outside 9.46.x the preview warns; only an incompatible structure is refused.
- `configure_behaviour_script`: creates a ScriptRunner Behaviour with inline Groovy, or edits any existing one, including those made by hand: replaces the Initialiser and field scripts, adds project and issue type mappings, turns it on and off. The syntax is checked before anything is written. There is no undo and no deletion.
- `get_behaviours` accepts `id` (and optionally `field`) and then returns the whole inline code of that Behaviour with secrets masked.
- `configure_behaviour` rules can check whether a field is filled with `IS_EMPTY` and `IS_NOT_EMPTY`, and combine checks in `ANY`/`ALL` groups up to two levels deep (for example: make a field required when any of several fields is filled). The number 0 counts as filled; a select set to None and text of only spaces count as empty. Behaviours with only the earlier rule kinds keep the same generated script, so existing managed Behaviours are not rewritten on upgrade.
- When a Behaviour rule is not supported, `configure_behaviour` names the condition at fault and how to fix it instead of a generic error.
- `get_behaviours` accepts the exact name of an issue type as well as its ID.
- `get_behaviours` explains how to read a Behaviour script in full: an inline script shows its first 2,000 characters in a list and all of it when read by `id`, and a file script is read with `get_script_source` by its `scriptPath`. `unsupported: true` means Control does not manage that code, not that it cannot be read; only scripts of an unrecognized kind stay hidden.

### Security

- Added an optional Control administrator whitelist (`Manage apps -> Control -> Settings`, `/plugins/servlet/control/settings`, off by default) managed by active Jira system administrators (with WebSudo and XSRF/Origin checks) to restrict MCP, REST, Audit, and Drafts working access by user key without a `SYSTEM_ADMIN` bypass, failing closed if the stored policy is corrupted or unavailable.
- Inactive Jira administrator accounts are now denied access to Control even when the administrator whitelist is disabled.

### Workflows

- `configure_workflow`: added a default `comment_required` transition screen setting on the Control Settings page (`/plugins/servlet/control/settings`, managed by Jira system administrators). When `addValidators` adds `comment_required` to a transition without a usable transition screen and the request does not explicitly set or clear a screen, Control automatically substitutes the configured screen (`screenSource: "SETTINGS"` and `SET_SCREEN` in preview, no new screen created) and checks that the setting and screen have not changed before apply (`PREVIEW_STALE`).
- `configure_workflow` `copy_existing` (security): `argOverrides` now replaces only the `field` argument of a ScriptRunner `CustomScriptFunction`; any other function can still be copied, without overrides. The preview shows the old and the new value in full, with control and invisible characters escaped.

## 1.4.1 — 2026-12-18

### Workflows

- `previous_status` in `configure_workflow` now adds ScriptRunner's built-in condition "Checks the issue has been in a status previously" instead of a condition of Control's own, so it needs ScriptRunner like `project_role`. `invert` is no longer accepted, and ANY_PREVIOUS now also counts the status the issue is in. A transition that got the condition from 1.4.0 stops working after the upgrade: remove that condition with `removeConditions` and add it again.

## 1.4.0 — 2026-12-18

### Fixes

- A repeated tool-call line in an MCP client can now be told from a repeated execution: the server writes one trace line per MCP message to the `ru.rasulov.control.mcp.trace` log (turn it on at INFO in Jira's Logging and profiling), carries the same ids in the `_meta` of every tool result, and issues an `Mcp-Session-Id` to clients that send none. The trace holds ids, tool names and a hash of the arguments, never argument values, results or plan ids.
- Model rules: a reply that approves and asks for a change ("ok, but change X") approves only the table that was shown, an unchanged Groovy block or setup instruction is not repeated in later messages, a reindex recommendation from a preview stays in the final report, and the ScriptRunner knowledge search is not repeated while its kbVersion is unchanged.

### Workflows

- New `migrate_workflow_status` moves the issues of one step of an active workflow to another step of the same workflow (all projects, native migration, no transitions, no Undo), after a preview that shows the issue count and projects. With `configure_workflow` and `publish_workflow_draft` it replaces a status of an active workflow in place, keeping the workflow name and its project assignments: add the new status and publish, move the issues, remove the empty step and publish; each step has its own confirmation. `REPLACE_STATUS` of an active step is still refused, and the refusals of `REPLACE_STATUS` and `REMOVE_STATUS` and the `get_workflow` capabilities now point to the new tool.
- `configure_workflow` `addPostFunctions` template `copy_existing` copies an existing post-function (for example a ScriptRunner one) from another transition of the same workflow: the source is addressed by `fromActionId`, `position` and the `fingerprint` from `get_workflow_postfunctions`, `argOverrides` replaces only arguments the source already has (such as `field`), the copy is inserted before the history function, the preview shows `copied from <actionId> position <n>` without the script text, and a change of the source after the preview is `PREVIEW_STALE`; Control installs no script.
- `configure_workflow` can now write nested AND/OR groups of transition conditions: the new `transitionRules[].conditionTree` takes the whole target tree as flat rows (`GROUP`, `LEAF`, `KEEP`), keeps every existing condition (including unrecognized ones, with their arguments) only when it is carried over by its path and fingerprint from `get_workflow_conditions`, and refuses a tree that drops, repeats, reorders or moves one. The preview lists each operation with source and final paths and the expression before and after, warns that adding an OR alternative, changing AND to OR or wrapping conditions in OR can widen access, and shows every project and scheme that uses the workflow. `get_workflow_conditions` returns a new `expression` for every transition: the whole tree on one line, every group in parentheses, `NOT` only before an inverted leaf.
- `configure_workflow` can add the condition "issue in previous status" (`previous_status`: `statusId`, `mode` IMMEDIATELY_PREVIOUS for the status the issue came from or ANY_PREVIOUS for a status it has ever left, optional `invert`) to a transition; `get_workflow_conditions` reads it as `PREVIOUS_STATUS` and `removeConditions` removes it. The condition is checked by the Control plugin itself, so while Control is disabled the transition is unavailable.
- `get_workflow` now returns sorted step meta `properties` (`{key, value, kind}`: `SYSTEM`, `EDIT_LOCK`, `PERMISSION`, `OTHER`) on each step and reports step property changes in `draftDiff`; `publish_workflow_draft` includes the same lines in `changes.changedStepProperties`.
- `configure_workflow` (`existing.changes`) adds `ADD_STEP_PROPERTY`, `UPDATE_STEP_PROPERTY` and `REMOVE_STEP_PROPERTY` (addressed by `stepId` + `statusId`) for editing workflow step properties such as `jira.issue.editable` and `jira.permission.*` (`denied`, `group`, `projectrole` resolving names to role ID, `user`, `assignee`, `reporter`, `lead`) with protected-key guards, `STEP_PROPERTY` preview objects and `EDIT_*`/`PERMISSION_*` warnings.

### Screen schemes

- `get_screen_contents` and its errors now point to `list_screens` for finding the `screenId` of a screen the user named (including transition and standalone screens), alongside `get_project_screens`.

### ScriptRunner

- New read-only tool `get_script_source` shows the source of a ScriptRunner script to an administrator: a `.groovy` or `.java` file from the script roots (`scriptPath`) or the whole script of a workflow validator, condition or post-function (by the `fingerprint` from `get_workflow_validators`, `get_workflow_conditions` or `get_workflow_postfunctions`); secrets are replaced by `[REDACTED]`, the text is cut at 100,000 characters (`truncated`), and paths outside the script roots, links that lead out of them and files over 4 MiB are refused.
- Administrators can use `get_behaviours` to inspect existing ScriptRunner Behaviours, their mappings, configured field rules, and potential overlaps. Optional details show redacted script previews without reading files, running scripts, or changing settings.
- Administrators can use `configure_behaviour` to preview and apply Control-managed ScriptRunner Behaviours from typed Create/Edit form rules (visibility, required, read-only, and empty-only defaults by field value, status, or project role) with Field Configuration and overlap conflict checks, `PREVIEW_STALE` protection, and verified compensation.
- Optional, off by default: administrators can keep a short-lived log of ScriptRunner draft checks in Control settings to help improve those checks. It is temporary and will be removed in a later version.

### Reliable outcomes

- `start_operation` now waits up to 10 seconds for the operation it started and returns its terminal state and domain result, so a quick apply no longer needs a separate `get_operation`. A slower operation is answered as before with its `operationId` and `QUEUED`/`RUNNING`; repeating the start with the same `planId` still returns the same operation with `alreadyStarted:true`.

### MCP clients

- The server instructions end with a `TOOL INDEX` of every tool and its arguments, and tell Code Mode clients (opencode) to choose tools from it instead of searching the catalog by general words, and to look up only the exact tools they need.

### Projects

- Added `get_project_roles` (read-only lookup of project roles, paginated actors, direct/group/effective membership without email) and `set_project_role_actors` (preview-confirmed targeted ADD/REMOVE of users and groups in a single project with stale detection, warnings, and post-write confirmation).

## 1.3.0 — 2026-12-10

### ScriptRunner

- New read-only tools that help the model write ScriptRunner Groovy for Jira Data Center. `search_scriptrunner_knowledge` returns the authoring contract, mandatory pitfalls and HAPI/reference summaries for one of 12 extension points (`listener`, `post_function`, `validator`, `condition`, `behaviour`, `scheduled_job`, `script_field`, `jql_function`, `mail_handler`, `rest_endpoint`, `fragment`, `console`), or `select` when the request does not name one. `get_scriptrunner_knowledge` reads up to five full cards. `check_scriptrunner_draft` statically checks a Groovy draft and its planned UI configuration before it is shown to you: it does not compile, run, install the script or query Jira.
- Each answer states its assurance: `VERIFIED_ON_PAIR` (checked on Jira Data Center 10.3.24 / ScriptRunner 9.47.0) or `DOCUMENTED_ONLY`. If the installed version pair is not in the catalog, the reference material is returned with both version pairs marked as a mismatch, not as a claim of compatibility.
- Cards guide drafts rather than restrict which APIs they can use. Control does not install or run the generated script, and the tools never fetch web pages.
- `check_scriptrunner_draft` reports a call to the non-existent `ApplicationUsers.admin()`, and its `HARDCODED_ADMIN` rule also catches `Users.getByName/getByKey('admin')` and `userManager.getUserByKey('admin')`.
- ScriptRunner support ships inside the same plugin JAR. It needs no external database, and the plugin still installs and works without ScriptRunner.

### Lookups

- New read-only `list_priorities` (with an optional `project`, only the priorities of that project's Priority Scheme), `list_issue_link_types` and `list_issue_events`.
- New read-only `lookup_principals` checks whether up to 10 named users, groups or project roles exist, returning only existence, `active` for users and the id of a project role, without directory listings or personal data.

### Workflows

- `get_workflow` returns the event each transition fires (`eventTypeId`, `eventTypeName`) and reads Jira's built-in system workflow `jira`.
- `get_workflow_validators`, `get_workflow_conditions` and `get_workflow_postfunctions` now return deterministic SHA-256 `fingerprint` values (plus `path` on condition tree nodes, `cannedScript` and `removable` on post-functions, and optional `functionId`) for stable rule addressing, and bounded secret-redacted `details` (`note`, `scriptPath`, `scriptPreview`, sorted `parameters`, with per-rule caps and a 16,000-character response budget signaled by `otherDetailsTruncated`) for `OTHER` rules without dumping raw XML.
- `configure_workflow` can now remove transition validators in the same preview as additions: `transitionRules[].removeValidators` deletes the validator at a `position` whose `expectedFingerprint` matches the one `get_workflow_validators` returned (existing workflows with `actionId` only), and `removeRequiredFields` takes fields out of the unconditional ScriptRunner "Field(s) required" validators of a transition (the validator is removed when no field is left). Removal runs before the screen and the additions of the same transition, so one plan can replace a validator; a stale or mismatched address is `VALIDATION_ERROR`, conditional and uncaptured validators are removed only explicitly, the preview shows `REMOVE_VALIDATOR` / `UPDATE_VALIDATOR_FIELDS` lines without scripts or raw arguments and warns that removal weakens the checks of every project that uses the workflow.
- `configure_workflow` can now remove transition conditions in the same preview as additions: `transitionRules[].removeConditions` deletes the condition or whole group at a `path` whose `expectedFingerprint` matches the one `get_workflow_conditions` returned (existing workflows with `actionId` only, the root is not addressed, so removing all conditions means removing all its children). A group left without children goes with its last child and the transition's `restrict-to` is dropped when nothing is left, a group left with one child becomes `AND`, a stale or mismatched address is `VALIDATION_ERROR`, and a removal plus `addConditions` in one plan replaces a condition. The preview shows `REMOVE_CONDITION` / `REMOVE_EMPTY_CONDITION_GROUP` / `CLEAR_CONDITIONS` / `NORMALIZE_CONDITION_GROUP` lines with the effect (`WIDENS`, `NARROWS`, `REMOVES_ALL`) and warns that access changes for every project that uses the workflow; in a draft it takes effect only after the separate `publish_workflow_draft`.
- `configure_workflow` can now remove and replace post-functions of a transition: `transitionRules[].removePostFunctions` deletes the function at a `position` whose `expectedFingerprint` matches the one `get_workflow_postfunctions` returned (existing workflows with `actionId` only, local and global transitions with one unconditional result). Removal runs before `addPostFunctions` of the same rule, so `removePostFunctions` plus `addPostFunctions` in one plan replaces `assign_to_reporter` with `assign_to_current_user` or changes the value of `update_issue_field` without a conflict; removing and adding the same function is `VALIDATION_ERROR`. System Jira functions (status, create, comment, history, reindex, event) are never removed (`UNSUPPORTED_DESCRIPTOR`), the resolution writer is changed only through `UPDATE_TRANSITION` `resolution` (it is `removable: false` in `get_workflow_postfunctions` now), and a stale or mismatched address is `VALIDATION_ERROR`. The preview shows `REMOVE_POST_FUNCTION` lines, the final list in `transitions[].postFunctions` and a warning that removal changes what the transition does for every project that uses the workflow; a draft takes effect only after the separate `publish_workflow_draft`.

### Build

- The source is now a Maven multi-module project (`control-common`, `control-scriptrunner`, `control`). The installable plugin is still one `control-<version>.jar`; build instructions are in the README.

### Screen schemes

- New read-only `list_screens` searches the Jira screen catalog by id or name substring (`total`, `limit` up to 100, `tabCount`/`fieldCount`), so existing standalone and transition screens, such as a comment screen, can be found and reused instead of duplicated.
- `edit_screen_layout` and `remove_field_from_screens` previews now show `workflowUsage`: the live, inactive and draft workflows and transitions bound to the screen and the projects using them, with `WORKFLOW_TRANSITION_SCREEN` and `WORKFLOW_USAGE_UNKNOWN` warnings.

## 1.2.5 — 2026-12-01

### Screen schemes

- New `create_screen_scheme`: creates an unconnected Screen Scheme with a DEFAULT screen and optional CREATE/EDIT/VIEW screens. It does not change any existing schemes or project links. To connect it, use `set_issue_type_screen_scheme_mappings`. The tool reports `CREATED` only when Jira read-back matches the preview. No undo.

### Fields

- `plan_field_screens` can show where a field sits relative to `anchorFieldId` and suggest its target placement on each screen. Use `projects` and `exclude` to narrow the plan by project and issue type. Requests without these inputs are unchanged.
- `add_field_to_screens` with `ensurePlacement` and `placement` adds or moves one field immediately after an anchor across up to 200 screens in one preview and confirmation. If the anchor is absent, use `FIRST` or `LAST` as the fallback. Correctly placed fields are left alone. A layout change on any planned screen invalidates the preview. No undo.

### Workflows

- `configure_workflow` can add Jira's native Only Reporter (`only_reporter`), Only Assignee (`only_assignee`), and Hide transition from user (`hide_transition`) conditions. They do not require ScriptRunner.
- `configure_workflow` can add ScriptRunner 9.46.0's User(s) condition (`users`, by Jira user key) and User in field(s) condition (`user_in_fields`, by user/group field ID). Both support inversion. The preview warns that inverted conditions do not block anonymous users if Jira permissions otherwise allow them to execute the transition. `get_workflow_conditions` reads all five new condition types.
- `configure_workflow` can add Jira's native post-functions using `addPostFunctions`: set a fixed priority, summary, description, or environment, assign to the reporter, or assign to the current user. Control places them in request order before the history, reindex or event function, without removing, replacing or reordering existing functions. Only plain local and global transitions support these additions.
- New `get_workflow_postfunctions` reads the post-functions of every transition in the active or draft workflow, with their kind and position. It lists other functions, including ScriptRunner ones, by class name.

## 1.2.4 — 2026-11-15

Includes the changes of 1.2.3 (2026-11-13).

### Screen schemes

- New `set_issue_type_screen_scheme_mappings`: edits the rows (issue type → Screen Scheme) of an existing Issue Type Screen Scheme in place, for every project that uses it. Rows are `ADD` / `REPLACE` / `REMOVE`; adding a row that already exists is treated as a replace with an `ADD_AS_REPLACE` warning.
- New `set_screen_scheme_operations`: edits the rows (operation → screen) of an existing Screen Scheme in place, for every Issue Type Screen Scheme and project that uses it.
- New `assign_issue_type_screen_scheme`: switches one project to an existing Issue Type Screen Scheme (or back to the default one). Only the project link changes; schemes and screens are neither edited nor copied, and issues are not migrated.
- The previews of all three tools show the effective CREATE/EDIT/VIEW screens before → after per issue type, how many projects are linked and how many actually change, and warnings for an orphaned or shared scheme and for required fields missing from the new create screen.
- The outcome is read back from Jira: `CHANGED` only when Jira matches the plan, otherwise `PARTIALLY_CHANGED`, `FAILED` or `UNKNOWN`. These tools are forward-only: there is no rollback.

### Projects

- `create_project` creates Business projects (Project Management, Task Management, Process Management) and Software projects (Scrum, Kanban, Basic) from supported templates. `action:"list_templates"` reads the template catalog; `action:"create"` requires a `templateKey`. Jira Service Management and third-party templates are not supported.
- **Breaking:** the old `create_project` request without `action`/`templateKey` is rejected.
- Rollback of a Software project created through Control is refused: its board and filter are not tracked by Control.
- Software templates have only been verified by unit tests, not on a live Jira.

### Workflows

- **Breaking:** `edit_workflow` is removed without an alias. Its structural edits now go to `configure_workflow` under `existing.changes`, in the same plan as screens and rules: rename and add transitions, change sources, targets and resolution, add and remove steps.
- New statuses can be added to an existing workflow by name and category (`ADD_STATUS.newStatus`); a status with the same name is reused, an ambiguous name is refused.

### Fields

- `get_field_contexts` accepts an optional `project` and returns the global contexts plus the contexts that include that project.

### Fixes

- A failed read of option defaults while changing options is no longer masked as an empty set.
- Matching an existing workflow graph now takes the transition view into account, not only screen metadata.
- Cancelling `configure_workflow` between native steps returns `CANCELLED` instead of `JIRA_ERROR`.

### Security

- **Breaking:** every `/rest/control/1.0/changes/*` endpoint now requires `Authorization: Bearer <PAT>` and rejects a foreign `Origin`, like `/mcp`. Requests with only a session cookie or Basic auth get 401, a foreign `Origin` gets 403.

## 1.2.2 — 2026-11-08

### Workflows

- **Breaking:** one `configure_workflow` tool replaces `create_workflow`, `configure_workflow_validators` and `configure_workflow_conditions`. A new workflow, or additions to an existing one, are a single plan: graph, transition screens (existing or new), validators, conditions and resolution. One preview, one confirmation, one operation.
- An active workflow is changed through a draft and is not published; publishing stays a separate `publish_workflow_draft`.
- Validators: `Field(s) required` and `Comment required` (ScriptRunner). Missing required fields are added as a separate validator; existing validators are never rewritten.
- Conditions: `User in group` (built into Jira) and `Project role(s) condition` (ScriptRunner, with `invert`), combined with AND. Conditions narrow access for every project that uses the workflow.
- New read tools `get_workflow_validators` and `get_workflow_conditions`. Reading works without ScriptRunner; writing ScriptRunner rules requires a verified ScriptRunner version (9.46.0).
- The whole operation is forward-only: no rollback and no automatic retries. `get_operation` shows a step-by-step execution record, with honest `PARTIAL` / `UNKNOWN` outcomes and a separate read-back check.
- The `configure_workflow` input schema is flat (no `$ref` or `oneOf`), so clients can display its arguments. Parse errors name the field path, for example `transitionRules[0].addValidators[0].type`.

### License

- Licensed under the Business Source License 1.1. `LICENSE` and `THIRD-PARTY-NOTICES.md` are included in the JAR.

### Security

- `POST /rest/control/1.0/mcp` accepts only `Authorization: Bearer <PAT>`. Requests with only a session cookie or Basic auth get 401 before anything is parsed; a foreign `Origin` gets 403. Previously a cookie request without `Content-Type` could pass Jira's XSRF filter and run `start_operation`.

## 1.2.0 — 2026-11-03

### Reliable outcomes

- A failure in the middle of a write no longer loses what was already done. `add_field_to_screens`, `clone_project_screens`, `set_field_required`, `assign_workflow` and `clone_project_workflows` return the partial result (`PARTIAL*`, `UNKNOWN`, `NOT_ATTEMPTED`) with what was confirmed and what was not, instead of a bare `FAILED`.
- `get_operation` returns the id of each custom field already created, even when a later field in the batch fails.
- A cancel requested after the last write of a forward-only tool no longer replaces its result with `CANCELLED`.
- Audit shows a mix of successful and failed items as `PARTIAL`, not as a neutral `MIXED`.
- The most important model rules are at the start of `rules.md`, because some clients pass only the first 4,000 characters of server instructions.

### Fields

- Assets object fields: `get_field_contexts`, `create_field_context` and `update_field_contexts` read and set the object schema and the filter scope AQL per context.
- Options of an existing select, radio, checkbox, multi-select or cascading select context can be added, renamed, disabled, enabled and reordered through `update_field_contexts`. The preview shows before → after and how many issues use a renamed or disabled option. Options are never deleted.

### Workflows

- `clone_project_workflows` no longer refuses when a workflow has a draft: the main version is copied and the preview warns that the draft is not.

### Security and build

- The SDK no longer opens a remote debugger on `*:5005` by default.
- Jackson 1.9 is replaced with Jackson 2.22, bundled privately inside the plugin.

## 1.1.0 — 2026-10-21 … 2026-10-30

The first release line. Main features:

- **Operations.** Every write is preview (`dryRun:true`) → confirmation → `start_operation` → `get_operation`. A plan is bound to the administrator and to the relevant Jira state; a changed state or an expired plan gives `PREVIEW_STALE`. A repeated identical `start_operation` returns the operation already started (`alreadyStarted:true`). `get_operation` can wait for the final state for up to 20 seconds.
- **Audit.** A log of applies made through the plugin: Manage apps → Control → Audit (administrators only), plus a read-only REST `GET /rest/control/1.0/applies`. Direct per-tool REST endpoints were removed, so every apply goes through `start_operation` and reaches the log.
- **Custom fields and contexts.** `create_custom_fields` (including Apwide File Field and Table Grid NG settings), `get_field_contexts`, `update_field_contexts`, `create_field_context` with its own option list.
- **Screens.** `get_screen_contents`, `add_field_to_screens` with positions (`place`, `anchor`), `remove_field_from_screens`, `edit_screen_layout` (add, move and remove on one screen in one plan), `create_screen`, `clone_project_screens`, `set_project_operation_screens` for any number of issue types in one plan.
- **Required fields and field configurations.** `set_field_required` for several fields and issue types in one plan, giving the selected types their own copy of a shared Field Configuration; `get_field_configurations`, `create_field_configuration`, `create_field_configuration_scheme`, `assign_field_configuration_scheme`, `set_field_configuration_mappings`, `clone_project_field_configurations`.
- **Workflows.** `assign_workflow` with issue migration and status mappings, `clone_project_workflows`, `copy_workflow`, `publish_workflow_draft`, `rename_workflow`, `update_status`, resolution on transitions.
- **Issue types, projects and resolutions.** `create_issue_types` in batches, `create_project` and `set_project_issue_types` with the final set of issue types in one plan, `create_resolution`.
- **Reports.** Create tools return a `report` of created and reused objects with links to the Jira admin pages.
- Target platform: Jira 10.3, Java 17.
