---
name: easy-yapi-workflow
description: Use EasyYapi MCP to preview changed Java Controller APIs, maintain the sync list, export OpenAPI YAML, and prepare API handoffs from the generated document. Use for local changes, Git ranges, selected commits, or an existing sync list.
---

# EasyYapi API workflow

Use the connected IntelliJ IDEA MCP server. Pass the open project's absolute `projectPath` on every call. Check that the installed tool signatures include the requested inputs.

## Select the scope

- For named controllers, methods or files, use `easyapi_scan_endpoints` if discovery is needed. A bare `methods` entry includes every overload. Use `selectors` with a full signature to select one overload.
- For the whole saved list, pass `syncList: true` directly to `easyapi_export`.
- For changes, preview `easyapi_sync_list` with one source per call. Use `local_changes` for uncommitted work, `branch` with `baseBranch` for changes since the merge base, `since_commit` with `from`, `revision_range` with `from` and `to`, or `recent` with a positive `count` along first parents. These history comparisons return net changes. For the union of individual commits, use `commits` with an array of commit hashes. Specify `repository` for multiple Git roots.
- When both committed and local edits are requested, combine previews by exact `items[].selector`. Include already-listed entries in the current selection. Report empty results and warnings. A DTO-only change can be missed. Git selects methods, while definitions come from the current workspace.

## Use the selection

1. For local documentation always pass `channel: "openapi"`. Omission publishes to YApi. Pass only one target group. For a preview, copy its selected signatures into `selectors` unchanged. Never substitute the whole saved list for an empty selection.
2. Set `options.output` to the requested YAML file or existing directory. The default is `.easyapi/tmp/OpenAPI.yaml`. Check for `error`, `failed`, and `notWritten`, then read the successful call's `outputPath`. Follow local schema references to report request and response fields. Mark missing details as unknown. Do not infer field constraints from names or use a stale file after failure.
3. Only when asked to maintain the saved list, call `easyapi_sync_list` with `action: "append"` and the reviewed subset of signatures from that source. Pin a net comparison with `revision_range` using the preview's resolved `scope.from` and `scope.to`. If targets changed, preview again. Report actual `appendedSelectors`.
4. Publish with `channel: "yapi"` only for an explicitly requested remote update. Check the intended scope first. This operation can overwrite or move matching routes without prompting. Report each failure or skipped write.
