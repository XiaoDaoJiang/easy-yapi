# EasyYapi Usage Guide

This guide walks through the most common EasyYapi workflows — installation, first export, the API Explorer, search, field conversion, pre/post scripts, AI-assisted rule creation, and calling EasyYapi from an MCP client.

> For the full rule key catalog and filter syntax, see the [Rule Authoring Guide](rule-guide.md). For settings reference, see the [Settings Guide](settings-guide.md). For Postman-compatible Groovy scripting, see the [Postman Script Reference](postman-script-reference.md).

---

## Table of Contents

1. [Install](#install)
2. [First Export](#first-export)
3. [Export Local Changes](#export-local-changes)
4. [Add selected APIs to the sync list](#add-selected-apis-to-the-sync-list)
5. [From Local Changes](#from-local-changes)
6. [Export Sync List](#export-sync-list)
7. [API Explorer](#api-explorer)
8. [Search](#search)
9. [Field Conversion](#field-conversion)
10. [Pre/Post Scripts](#prepost-scripts)
11. [AI-assisted Rule Creation](#ai-assisted-rule-creation)
12. [Using EasyYapi from an MCP Client](#using-easyyapi-from-an-mcp-client)

---

## Install

1. Open **IntelliJ IDEA → Settings → Plugins → Marketplace**.
2. Search for **EasyYapi** (or **EasyYapi**).
3. Click **Install**, then restart the IDE.
4. After restart, open **Settings → EasyYapi** to configure the plugin.

### Manual install (from source)

```bash
git clone https://github.com/tangcent/easy-yapi.git
cd easy-yapi
./gradlew buildPlugin
# The plugin zip is in build/distributions/
# Install via Settings → Plugins → ⚙ → Install Plugin from Disk
```

---

## First Export

EasyYapi can export API endpoints to YApi, Postman, Markdown, cURL, or IntelliJ HTTP Client.

### Export to YApi

1. Configure your YApi server and tokens in **Settings → EasyYapi → YApi**.
2. Right-click a controller class (or package) in the Project view.
3. Select **EasyYapi → Export to YApi**.
4. The plugin scans the selected elements, resolves types, and uploads to YApi.
5. A notification appears when the upload completes.

### Export to Postman

1. (Optional) Configure your Postman token and workspace in **Settings → EasyYapi → Postman**.
2. Right-click a controller class and select **EasyYapi → Export to Postman**.
3. If a token is configured, the collection is uploaded directly. Otherwise, a JSON file is saved.

### Export to Markdown

1. Right-click a controller class and select **EasyYapi → Export to Markdown**.
2. Choose a destination file. The plugin writes a `.md` file with endpoint tables.

### Export to cURL

1. Right-click an endpoint method and select **EasyYapi → Export to cURL**.
2. The cURL command is copied to the clipboard (or saved to a file).

---

## Export Local Changes

In **EasyYapi → Sync APIs**, choose **Export Local Changes...** or **Export Sync List...** to open the export dialog. Commands under **Add to Sync List** prepare a list for later export. **From Local Changes** updates the list directly. The other commands let you select methods first.

Invoke **EasyYapi → Sync APIs → Export Local Changes...** to inspect Java files in IDEA Local Changes, including unversioned files. EasyYapi selects the changed method when a method body, signature, annotation, or JavaDoc changes; a class-level declaration, annotation, or JavaDoc change selects the whole Controller; a new Controller also selects the whole class. The normal export dialog opens with the generated endpoints so you can review them and choose any enabled channel.

The initial implementation intentionally ignores non-Controller files, imports, fields, initializer blocks, inner classes, whitespace-only edits, and deleted source files. A deleted line inside a surviving method is accepted only when the previous method maps exactly to the current fully qualified class, method name, and parameter types. Unresolved changes are reported instead of guessed.

---

## Add selected APIs to the sync list

In the editor, place the caret in an endpoint method or on a controller declaration, or select text across methods. In the Project view, select one or more source files or folders. Right-click and choose **EasyYapi → Sync APIs → From Selected Code...**. Folders include controllers in their subfolders.

Expand a controller to review individual methods and their routes. Search by controller, interface name, Java method, HTTP verb, or route path. Checking a controller affects its visible methods. Filtering or collapsing the tree preserves your other selections. Selecting a method includes all of its routes.

The preview marks entries already covered by the list. **Add to Sync List** saves the signatures of the methods selected in this preview to `.easyapi/sync/sync-apis.txt`. Use **Open Sync List** in the notification to inspect it, then **Export Sync List...** when ready to export.

## From Local Changes

Invoke **EasyYapi → Sync APIs → From Local Changes** to collect the same trusted Java-only Local Changes candidates used by Export Local Changes. EasyYapi appends missing selectors to `<project>/.easyapi/sync/sync-apis.txt`; it does not export APIs or open an export confirmation dialog.

Recommended workflow: use **EasyYapi → Sync APIs → From Local Changes**, inspect/maintain the manifest, then use **EasyYapi → Sync APIs → Export Sync List...**. Both actions are located in the **Sync APIs** submenu. After reviewing or maintaining the manifest, invoke **Export Sync List...** to open the normal export dialog.

---

## Append APIs from Git History

Track the comparison in IDEA's background tasks. The progress text shows the current Java file and its position in the diff, then the workspace class and API scan. For multiple selected commits, the file count restarts for each commit. Cancel the task to stop before the preview opens.

The Git range determines which methods appear. The current workspace supplies the endpoint definitions. A warning above the search box indicates uncommitted changes in a selected repository, including staged changes, untracked files and unsaved edits. Review the routes before adding methods. The warning does not change the comparison range.

For a net comparison to the current **HEAD**, choose the shortcut that matches your workflow:

- **Whole feature branch**. Open **EasyYapi → Sync APIs → From Branch Changes...** and choose the base branch. The comparison starts at the current common ancestor (Git merge base). If you merged the base branch into your feature, that ancestor may be newer than the original fork. Remote-tracking branches use local data. Fetch first if you need updated refs.
- **Since a previous sync**. Right-click one commit in **Git Log** and choose **Preview APIs Since This Commit...**. This compares the two snapshots directly. Choose the original fork commit here to pin an exact starting point. The starting commit's own changes are excluded when it is an ancestor of HEAD.
- **Last few commits**. Open **EasyYapi → Sync APIs → From Recent Commits...** and enter a positive count. Git follows first parents, so a merge counts as one step. The ancestor `HEAD~N` must be available locally.

For projects with multiple Git repositories, the menu shortcuts prompt for a repository. The Git Log shortcut uses the selected commit's repository. All three comparisons ignore uncommitted changes and changes reverted within the range. The preview still resolves endpoints against the current workspace.

In **Git Log**, right-click one commit and choose **Preview APIs in This Commit...** to see only that commit. For several commits, choose **Preview APIs in Selected Commits...**. This combines changes from each selected commit relative to its first parent. To see the net change between two revisions in one repository, select both and choose **Compare APIs Between Commits...**, then pick the comparison direction.

The preview shows the selected Git range above a searchable tree of APIs from your current workspace. Hover over the range to see the repository paths and full commit hashes. Expand a controller to review methods and routes. All selectable methods start checked. Filter by controller, method, API name, HTTP verb, or path. While a filter is active, checking a controller or choosing **Select Matches** or **Deselect Matches** affects matching methods only. Selections outside the filter are preserved. Hover over a controller to see its full name. The **Skipped** row summarizes counts by reason. Expand it to inspect affected files and methods. Small lists open in full. For longer lists, expand individual reasons. Items to review appear first. This count excludes non-controllers and files without changed declarations. A skipped entry does not necessarily represent a missing API.

Choose **Add to Sync List** to save the checked method signatures to `.easyapi/sync/sync-apis.txt`. Checking an entire controller saves its currently selected methods, so methods added later require another preview. Each selected method includes all its routes. Cancel closes the preview without writing. If the workspace changes, reopen the preview. Run **Export Sync List...** when ready to export.

## Export Sync List

Create the UTF-8 file `<project>/.easyapi/sync/sync-apis.txt` and list one Controller API method per line:
The dedicated `sync` subdirectory keeps the manifest outside the non-recursive `.easyapi` rule-file scan.

```text
# Equivalent simple forms when the method is not overloaded
com.example.user.controller.UserController#getProfile
com.example.user.api.UserApi.queryUserList

# Equivalent signature forms for overloaded methods
com.acme.user.UserController#createUser(com.acme.user.CreateUserRequest)
com.acme.user.UserController.createUser(com.acme.user.CreateUserRequest)

# Equivalent whole Controller forms
com.acme.user.UserController#*
com.acme.user.UserController.*
```

Use either `<fully qualified Controller>#<method>` or `<fully qualified Controller>.<method>`. If the method is overloaded, append `(<canonical parameter types>)`; EasyYapi reports ambiguous simple selectors instead of guessing. Use `#*` or `.*` to select every endpoint in a Controller. A whole Controller selector wins over method selectors for the same class. Blank lines and lines whose first non-space character is `#` are ignored.

Invoke **EasyYapi → Sync APIs → Export Sync List...** or press **Alt+Shift+Y**. EasyYapi reads the file without modifying it, resolves the methods to current endpoints, and opens the normal export dialog so you can review endpoints and choose any enabled export channel.

---

## API Explorer

The **API Explorer** is a tool window (bottom of the IDE) that shows a tree view of all API endpoints in your project.

### Opening the explorer

- **View → Tool Windows → API Explorer**, or click the explorer icon in the bottom tool bar.

### Browsing

- Endpoints are grouped by module → class → method.
- Click an endpoint to see its details (path, method, parameters, headers, body, response).
- Double-click to jump to the source code.

### Sending requests

- Select an endpoint, fill in the parameters, and click **Send**.
- The response appears in the bottom panel.
- Request parameters are persisted between sessions.

---

## Search

The API Explorer includes a search bar that filters endpoints by:

- **Path** — match against the URL path
- **Name** — match against the API name
- **HTTP method** — filter by GET/POST/PUT/DELETE/etc.

Type in the search bar to filter the tree in real time.

---

## Field Conversion

EasyYapi resolves field types from source code. When the source type doesn't match the API schema you want (e.g., `Mono<User>` should be documented as `User`), use **type conversion rules**.

### Example: Unwrap Reactor `Mono`

Create a rule file (Settings → Rules → add a `.rules` file) with:

```
#regex:reactor\.core\.publisher\.Mono<(.*?)>?json.rule.convert=${1}
```

This tells EasyYapi: whenever you encounter a type matching `Mono<X>`, treat it as `X` for documentation purposes.

### Example: Map `LocalDateTime` to `string`

```
#regex:java\.time\.LocalDateTime?json.rule.convert=string
```

See the [Rule Authoring Guide](rule-guide.md#rule-key-catalog) for the full list of JSON-related rule keys.

---

## Pre/Post Scripts

EasyYapi supports Postman-compatible **pre-request** and **post-response** scripts written in Groovy. These run before/after API calls initiated from the API Explorer.

### Quick example

```groovy
// Pre-request: set a timestamp header
pm.request.headers.add("X-Timestamp", System.currentTimeMillis().toString())
```

```groovy
// Post-response: assert status code
pm.test("Status is 200") {
    pm.expect(pm.response.code).to.eql(200)
}
```

### Where to define scripts

In API Explorer, select the project, a folder, or a class to edit the scripts for that group. The **No folder** node applies to endpoints without a folder. A tree with a single named folder shows that folder at the top.

If the editor offers **Load legacy script**, preview the previously saved scripts and click **Save** on the node where they should run. Legacy entries sometimes used a shared name, so check that the script belongs to the selected node before saving.

For Postman exports, define scripts using the rule keys below.

- **Per-endpoint** — use the `postman.prerequest` / `postman.test` rule keys in a `.rules` file.
- **Per-class** — use `postman.class.prerequest` / `postman.class.test`.
- **Collection-level** — use `postman.collection.prerequest` / `postman.collection.test`.

For the full `pm.*` API reference, see the [Postman Script Reference](postman-script-reference.md).

---

## AI-assisted Rule Creation

EasyYapi 3.0 includes an AI assistant that can author rules for you in natural language.

### Prerequisites

1. Configure an AI provider in **Settings → EasyYapi → AI** (the dedicated AI tab).
2. Click **Test Connection** to verify.

### Workflow

1. Open **Settings → EasyYapi → Rules**.
2. Add or edit a rule file to open the Rule File Editor dialog, then click **Chat** in its bottom bar to reveal the inline AI panel, or **Magic** to run a built-in review-and-detect instruction.
3. Type a request, e.g.:
   - "Rename all endpoints in `UserController` to start with `fetch_`"
   - "Add the tag `internal` to all classes in the `internal` package"
   - "Ignore all fields named `password` or `secret`"
4. The assistant reads your existing rules, reasons about the request, and proposes rule content.
5. Review the proposal card. You can **Edit** the content before saving.
6. Click **Save…** — choose Global (`~/.easyapi/`) or Project (`<project>/.easyapi/`) scope + filename.
7. The rule file is written into the chosen folder and the config is reloaded immediately (the folder is the source of truth — no settings-list registration needed).

### What the assistant can do

- **Read** your current rules (`list_rule_keys`, `get_existing_rules`, `read_rule_file`)
- **Read** plugin documentation (`get_plugin_doc`)
- **Propose** new rule content (`propose_rule_content`)
- **Save** to a rule file (with your approval)

The assistant **never writes files without your explicit approval** — every action tool requires an Approve click.

For the full rule key catalog, see the [Rule Authoring Guide](rule-guide.md).

---

## Using EasyYapi from an MCP Client

IntelliJ IDEA 2025.2 and later ship a built-in MCP (Model Context Protocol) server. When enabled, it exposes three EasyYapi tools to connected agents:

- `easyapi_scan_endpoints` is read-only: it reports the endpoints EasyYapi would export for the classes, methods or source files the agent names.
- `easyapi_sync_list` previews changed Java Controller methods and optionally appends them to the project sync list.
- `easyapi_export` writes local OpenAPI YAML with `channel: "openapi"`. **Omitting the channel publishes to YApi.**

Unlike the built-in AI assistant ([AI-assisted Rule Creation](#ai-assisted-rule-creation)), which works inside the IDE and writes rules for you, the tools let an external agent drive the running EasyYapi. Each tool describes its parameters, its result and its error codes to the client; this section covers the workflow around them.

### Setup

1. IntelliJ IDEA 2025.2 or later, with the bundled **MCP Server** plugin enabled.
2. Turn the server on in **Settings → Tools → MCP Server**, then connect your client as described in the [IntelliJ IDEA MCP Server documentation](https://www.jetbrains.com/help/idea/mcp-server.html).
3. Enable the EasyYapi tools you need in the server's tool list.
4. For local YAML, enable **OpenAPI (Beta)** in **Settings → EasyYapi → Features → Export Channels**. For YApi, see [Before the first export](#before-the-first-export).

### Preview and append changed APIs

Call `easyapi_sync_list` with `projectPath` and one source. The default action `preview` reads the list without writing it.

| Source | Additional arguments | Selection |
| --- | --- | --- |
| `local_changes` | None | IDEA Local Changes including untracked Java files |
| `commits` | `commits` array of hashes | Union of changes introduced by each commit relative to its first parent |
| `revision_range` | `from`, `to` | Net difference between the two snapshots, in order |
| `since_commit` | `from` | Net difference between the selected commit and HEAD |
| `branch` | `baseBranch`, for example `origin/main` | Merge base with the selected branch to HEAD |
| `recent` | Positive integer `count` | Net difference from HEAD~count to HEAD along first parents |

For Git sources, use locally available commits and branches. Supply `repository` when the project has several Git roots.
Git determines which methods to select. The **current workspace** supplies the routes and schemas, including any local edits.
Inspect `scope`, `warnings` and `items`. DTO-only edits and deleted APIs can be absent. One method may have several routes.

For example, preview a branch with `{"source":"branch","baseBranch":"origin/main"}`. To append reviewed signatures, repeat the request with
`"action":"append"` and a nonempty `selectors` array copied from `items[].selector`. Omitting `selectors` appends all current candidates.
Append rechecks membership, skips covered entries and returns `appendedSelectors`. For a fixed comparison use `revision_range` with the returned `scope.from` and `scope.to`.
An empty preview selects nothing. Never fall back to exporting the cumulative list for an empty preview.

### Export local OpenAPI YAML

Use exactly one input group for `easyapi_export`: ordinary `classes` / `methods` / `files`, sync-list `selectors`, or `syncList: true` for all entries in `.easyapi/sync/sync-apis.txt`.
The last two use the [sync list syntax](#export-sync-list), including exact overload signatures and `#*`. Invalid or unresolved entries stop the export.
Pass the open project's absolute `projectPath` on every call. Examples below omit it for brevity.

```json
{"channel":"openapi","selectors":["com.example.UserController#create(com.example.CreateRequest)"],"options":{"output":"docs/iteration.yaml"}}
```

```json
{"channel":"openapi","syncList":true,"options":{"output":"docs/release/OpenAPI.yaml"}}
```

`options.output` accepts a local absolute or project-relative `.yaml` or `.yml` path, or an existing directory.
Missing parent directories are created. The default is `.easyapi/tmp/OpenAPI.yaml`. An existing directory receives `OpenAPI.yaml`.
Avoid links and `..` segments. Re-export replaces only unmodified EasyYapi MCP output. For edited files, choose a new path.
Read `outputPath` from the successful response. The counts `created` and `updated` reflect file creation and replacement.
Check `failed` and `notWritten` for omissions such as gRPC. The YAML describes the local OpenAPI model. YApi save rules can change the remote representation.

### Scanning endpoints

The agent names the targets in `classes`, `methods` (`ClassName#methodName`) or `files` (paths relative to the project root), and the project in `projectPath` (see [Choosing the project](#choosing-the-project)). Only the targets are scanned, with the same scanner and rules as a normal export, and every target must resolve, or nothing is scanned. A target without endpoints — a request or response model, a service, an unmapped method, or a class whose export failed (see `idea.log`) — is listed in `skipped` with the reason; if you changed a model or a service, pass the controllers or methods that use it.

### Files changed outside the IDE

Before the targets resolve, the IDE loads from disk the files they live in and the other changes under the project root it has already noticed, so a call made right after the agent wrote a file sees the new content. Pass a class created outside the IDE by its file, in `files`.

- **Unsaved changes in the IDE stop the call** (`UNSAVED_IN_IDE`) when they are in a file to scan, or in another file under the project root that also changed on disk. Save them, or drop them with **File | Reload from Disk**.
- **In IntelliJ IDEA 2025.2, a modal dialog stops the call.** That version loads the files only while no modal dialog, such as Settings, is open, so the call fails with `SYNC_TIMEOUT` after about 10 seconds, even if no file changed. Later versions load the files while a dialog is open (checked with 2026.2).
- **Limits:** a request or response class changed together with a target may not be reloaded yet, or at all outside the project root: add its file to `files` (outside the root, its name to `classes`); it then shows in `skipped`, as expected. A file that is not a target, has unsaved editor changes and changed on disk may be scanned as the editor shows it: save before calling.

### Exporting to YApi

With `channel: "yapi"` (the default), `easyapi_export` runs **Export to YAPI** with the same rules, server and export mode, without any dialog. Check the source freshness limits above before publishing.

#### Before the first export

1. Fill in **Yapi Server** under **Settings → EasyYapi → Yapi**.
2. Pass a token in `options.token` (checked with YApi first, never saved; every endpoint of the call then goes to that token's project), or add `<destination>=<token>` under **Tokens** on the same page. An endpoint's destination is its `yapi.project` rule (the built-in rules map the `@project` and `@module` doc tags to it), else the module of its class, else the project name.

A call never asks anything: a missing server or token comes back in the result.

#### What gets overwritten

The result has one item per endpoint:

- `updated`: an API with the same path and method was overwritten. YApi matches path and method across the whole YApi project, so one in another folder is moved into the target folder (`movedFrom`), whatever the export mode; that folder may be left empty.
- `created`: no such API was found in the YApi project before the save.
- `not_written`: kept by the **Export Mode** (`NEVER_UPDATE`, or `UPDATE_IF_CHANGED` when nothing changed; `ALWAYS_ASK` counts as yes), or not taken by YApi, such as a gRPC endpoint; `reason` says which.
- `failed`: `reason` says why; a destination without a token fails only its own endpoints. The call succeeds as long as one endpoint did not fail, so `failed` above 0 means a partial export.

No dialog or success notification appears; a warning about failing rules does, as for any export.

#### The token and `idea.log`

The token never appears in the result, in an error, or in what the tool writes to the EasyYapi console. But EasyYapi's HTTP log writes every request address to `idea.log`, and YApi's GET requests carry the token in the address, so a token used by an export, passed or from the token table, lands in `idea.log` in plain text, as for **Export to YAPI** in the IDE.

### Errors

A call that fails returns `{"error": {"code": …, "message": …}}` instead of its result; the message says what to do.

| `code` | Meaning |
|--------|---------|
| `TARGETS_REQUIRED` | No target was given. |
| `INVALID_SELECTION` | Conflicting export inputs, invalid sync list or unresolved selection. |
| `INVALID_ARGUMENTS` | Check the sync action and the arguments required by the selected source. |
| `INVALID_MANIFEST`, `MANIFEST_IO` | Correct the indicated sync-list lines or check the file and permissions. |
| `GIT_UNAVAILABLE`, `GIT_ERROR` | Check the Git plugin, local history, branch and commit hashes. |
| `REPOSITORY_AMBIGUOUS`, `REPOSITORY_NOT_FOUND` | Set `repository` to a Git root registered in this project. |
| `TARGETS_UNRESOLVED` | A target did not resolve; `failures` lists each one. |
| `NO_ENDPOINTS` | No target yields an endpoint; `skipped` says why. |
| `TARGETS_CHANGED` | A target changed during the scan. Retry. |
| `INDEX_NOT_READY` | The IDE is indexing, as it does after many files changed outside it at once. Retry when it is done. |
| `UNSAVED_IN_IDE` | The listed `files` have unsaved changes in the IDE. Save or reload them, then retry. |
| `SYNC_TIMEOUT` | The IDE did not load the files changed outside it within 10 seconds. Retry; if it times out again, close any modal dialog open in the IDE, such as Settings, and retry a little later. |
| `CHANNEL_NOT_FOUND` | Export: unknown channel; `channels` lists those that can export. |
| `CHANNEL_NOT_SUPPORTED` | Export: the channel needs a dialog; `channels` lists those that can export. |
| `CHANNEL_DISABLED` | Export: turn the channel on under **Settings → EasyYapi → Features → Export Channels**. |
| `OPTIONS_INVALID` | Export: an unknown option or an empty value; `acceptedOptions` lists the accepted ones (`name`, `description`). |
| `EXPORT_FAILED` | Export: nothing was written; `items` lists each endpoint, when known. |
| `PROJECT_AMBIGUOUS` | Several projects are open and `projectPath` was not passed. |
| `PROJECT_NOT_FOUND` | No open project contains `projectPath`. |
| `INTERNAL_ERROR` | Something unexpected failed; see `idea.log`. |

### Choosing the project

Pass `projectPath` on every call: the absolute path of the project's root or of anything inside it, such as the agent's working directory. The innermost open project that contains it answers, and `project` in every successful result names it. Without `projectPath`, a call fails with `PROJECT_AMBIGUOUS` when several projects are open (a project named only in a request header or in `_meta` does not count); with one open, IntelliJ IDEA 2025.2 accepts it. Newer IDE versions (2026.2, for example) check the project before the tool runs, and reject a call they cannot place with their own error text, not an `{"error": …}` result.
