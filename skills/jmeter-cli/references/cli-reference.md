# JMeter CLI Reference

This reference summarizes the CLI implemented by `org.gitee.jmeter.ai.cli.JmeterCli` and the IPC allowlist implemented by `org.gitee.jmeter.ai.ipc.IpcServer`.

## Global Options

- `--pid <pid>`: Target one JMeter GUI instance. Required when `list` shows more than one instance.
- `--token <t>`: Override the IPC token. Normally the CLI reads it from the port file.
- `--json`: Print the transport envelope `{success, content, error, durationMs, ...}` instead of the bare payload. `content` is ALWAYS a string: for `tree`/`get`/`find`/`query`/`parse`/`script-info`/`log`/`open` it is itself JSON (decode twice); for `create`/`update`/`validate`/`status`/`results`/`run` it is text. **`list` is the exception** — it prints a bare `InstanceInfo[]` array with no envelope. See "Reading `--json` output" in SKILL.md.
- `--jmeter-home <dir>`: Override `JMETER_HOME`.
- `--timeout <ms>`: HTTP timeout. Default is `310000`. For the `agent` command only, the default is derived from the target instance's published `agentTimeoutMs` (port file) + 10s grace — falling back to `310000` when the target is an older version that does not publish it. `/tool`-route commands (e.g. `run --wait`) always use the plain default.
- `-h`, `--help`, `help [command]`: Show help.

## Top-Level Commands

### `list`

List live JMeter AI GUI instances discovered under `<JMETER_HOME>/bin/jmeter-agent/ipc/`.

```bash
jmeter-cli list --json
```

### `health`

Probe the selected IPC server and report readiness.

```bash
jmeter-cli health --pid <pid> --json
```

### `open`

Load a `.jmx` file into the running GUI. Default replaces the current plan; `--merge true` merges into it.

```bash
jmeter-cli open --file <path.jmx> --includeProperties false --maxDepth -1 --json
jmeter-cli open --file <path.jmx> --merge true --json
```

Options: `--file <path>` required, `--merge <bool>`, `--includeProperties <bool>`, `--maxDepth <n>`.

`--includeProperties` defaults to **false** here (unlike `tree`). `--merge false` replaces the plan and **discards unsaved edits without prompting**; `--merge true` merges into whatever node the GUI currently has selected. The returned `loadedTree` is the live tree, so it does carry `elementId`s. Pass an absolute path — relative paths resolve inside the JMeter process.

### `parse`

Parse an external `.jmx` and return its tree WITHOUT loading it into the GUI (the open plan stays untouched).

```bash
jmeter-cli parse --file <path.jmx> --json
jmeter-cli parse --file <path.jmx> --elementType httpsampler --limit 50 --json
```

Options: `--file <path>` required; `--elementType <t>` switches to query mode — output becomes a paginated `{total, offset, limit, elements}` list (default 20, max 50) and `--maxDepth` then defaults to 0 (tree mode: -1); `--includeProperties <bool>`; `--maxDepth <n>`; `--limit <n>`/`--offset <n>` (query mode only, require `--elementType`). Property-name/value filters and `matchMode` are reachable via `tool parse_jmx_file --params {...}`.

Read-only: the GUI plan is untouched, and the output has **no `elementId`** — parsed nodes cannot be used with `update`/`move`/`delete`/`copy`. To modify a file, `open` it first. `--includeProperties` defaults to `true`; query mode defaults `--maxDepth` to 0. Pass an absolute path.

### `save`

Save the live test plan to disk through JMeter's own Save action (Ctrl+S equivalent). Without `--file` it writes back to the plan's associated `.jmx`; with `--file` it saves as that path and re-associates the plan with it.

```bash
jmeter-cli save --json
jmeter-cli save --file "D:/tests/api-v2.jmx" --json
jmeter-cli save --file "D:/tests/api.jmx" --overwrite --json
```

Options: `--file <path>` optional (absolute, ending in `.jmx`, parent directory must exist), `--overwrite` (required when `--file` points at an existing file).

The payload is `{filePath, fileName, mode, bytes}` with `mode` = `save` (back to the associated file) or `save_as`. It **overwrites** — run `script-info` first to see which file a plain `save` rewrites. A Save As moves the plan's association: later runs and saves target the new file, and JMeter resolves relative paths inside the plan (CSV files, includes) from the new directory.

Refused with exit code 1 and nothing written: a never-saved plan without `--file` (there is no associated file — pass `--file`); an existing `--file` target without `--overwrite`; a relative path, a non-`.jmx` extension or a missing parent directory; and a plain `save` while the association points at a file under `{workspace}/autosave/` (after opening a snapshot — pass `--file` to write the plan to a proper location).

### `get`

Get one element by `elementId`, or the current GUI selection when omitted.

```bash
jmeter-cli get --elementId <id> --includeProperties true --maxDepth 1 --json
jmeter-cli get --json
```

Options: `--elementId <id>`, `--includeProperties <bool>`, `--maxDepth <n>`.

With `--elementId` the payload is the same paginated wrapper as `find` — `{total, offset, limit, elements:[{elementId, name, elementType, path, properties, children}]}`; read `elements[0]`. Without it, the GUI selection is returned as a single node object.

### `find`

Find elements by `name`, `elementType`, `path`, or `elementId`.

```bash
jmeter-cli find --searchBy elementType --query threadgroup --json
jmeter-cli find --searchBy name --query "HTTP Request" --exactMatch false --limit 10 --json
jmeter-cli find --searchBy elementType --query JSR223Sampler --parentId <id>
```

There is no `testplan` elementType (the registry has no Test Plan key) — `find --searchBy elementType --query testplan` always errors. Get the root id from `jmeter-cli tree --includeProperties false --maxDepth 0`.

Options: `--searchBy <name|elementType|path|elementId>` required, `--query <q>` required, `--exactMatch <bool>`, `--includeProperties <bool>`, `--maxDepth <n>`, `--offset <n>`, `--limit <n>`.

`--searchBy path` joins element NAMES with `" > "`; a name containing `" > "` mis-slices, and duplicate names resolve to the first DFS match with exit 0. Prefer `--searchBy elementId`, or scope with `--parentId`. `--maxDepth` defaults to `0` here (the matched node only). Names are not unique in JMeter.

### `query`

Search elements by property content instead of name/type/path.

```bash
jmeter-cli query --propertyName HTTPSampler.domain --propertyValue example.com --json
jmeter-cli query --elementType httpsampler --matchMode exact --propertyValue "example.com" --json
```

Options: `--propertyName <n>` / `--propertyValue <v>` — at least one REQUIRED (server-enforced; use `tree`/`find` for unfiltered listing); `--elementType <t>` (secondary filter), `--matchMode exact|contains` (default `contains`), `--parentId <id>`, `--includeProperties <bool>`, `--maxDepth <n>`, `--offset <n>`, `--limit <n>`.

### `tree`

Dump the whole current test-plan tree (discover `elementId`s before create/move/copy).

```bash
jmeter-cli tree --json
jmeter-cli tree --includeProperties false --maxDepth 2 --json
```

Options: `--includeProperties <bool>` (default `true`), `--maxDepth <n>` (-1 = unlimited).

Defaults are `includeProperties=true` and `maxDepth=-1` — always pass both explicitly. `elementType` in this output is the **Java class simple name** (`HTTPSamplerProxy`), not the registry key (`httpsampler`) — the two vocabularies are not interchangeable, see [element-types.md](element-types.md). Property values longer than ~2048 characters end with `...(truncated)`; never feed a truncated value back through `update`.

A listener's `saveConfig` is returned as an object of booleans keyed by the listener schema's property names (`saveConfig.time`, `saveConfig.responseData`, ...), so you can see which result fields it saves. `saveConfig` is replaced as a whole on `update`: keys you leave out fall back to JMeter's defaults, not to the listener's current values. To change one key, send back the whole object you read, with that key changed.

### `script-info`

Show the currently-open `.jmx` path plus JMeter/Java versions and JMeter home. `scriptFilePath` / `scriptFileName` are JSON **`null`** when the plan is unsaved (not empty strings).

```bash
jmeter-cli script-info --json
```

### `log`

Read the JMeter LoggerPanel content by line range; default is tail mode (most recent 50 lines). Line numbers match the GUI log row numbers.

```bash
jmeter-cli log --json
jmeter-cli log --startLine 100 --endLine 120 --json
```

Options: `--startLine <n>`, `--endLine <n>`, `--maxLines <n>` (default 50, cap 500).

### `create`

Create a JMeter element.

```bash
jmeter-cli create --elementType threadgroup --elementName TG1 --parentId <testPlanId> --properties "{\"ThreadGroup.num_threads\":5}" --json
```

Options: `--elementType <type>` required, `--elementName <name>` required, `--parentId <id>` strongly recommended, `--properties <json>`.

The new id is the plain line `elementId: <n>` inside the payload (not a JSON field): `id=$(jmeter-cli create ... | sed -n 's/^elementId: //p')`. Omitting `--parentId` uses the GUI selection and the reply echoes the landing path — read that line. Only types with a bundled schema are creatable (75 of the 166 registry keys) — see [element-types.md](element-types.md); an uncreatable type returns `Unknown elementType: '...'. No schema definition found.`, which does not mean JMeter lacks the type.

### `copy`

Deep-clone an element (with all descendants) and paste it. Omit `--targetParentId` to duplicate in place.

```bash
jmeter-cli copy --elementId <id> --json
jmeter-cli copy --elementId <id> --targetParentId <parentId> --position first --json
```

Options: `--elementId <id>` required, `--targetParentId <id>`, `--position first|last|before:<id>|after:<id>`.

### `update`

Update selected properties on an existing element.

```bash
jmeter-cli update --elementId <id> --properties "{\"HTTPSampler.domain\":\"example.com\"}" --json
```

Options: `--elementId <id>` required, `--properties <json>` required.

`name` and `comment` are universal properties and may be updated directly (`--properties '{"name":"POST_login"}'`). Both `create` and `update` validate property names against the schema, so a misspelling fails with `Unknown parameter(s) [...] ... Available parameters: [...]` and **nothing is written**. Prefer canonical JSON literals: numeric fields take a JSON number (or a `${...}` reference), Double-typed fields need a decimal point (`600.0`, not `600`), booleans take `true` / `false`, enums take a listed literal, String-typed numeric fields take a quoted value. Literal quoted strings (`"5"`, `"true"`) are accepted and normalized to the declared type; `${...}` references are accepted only on numeric fields. That Boolean is excluded is a **plugin policy, not a JMeter limitation** — the JMeter engine also resolves `${...}` on boolean fields when it is carried as a `stringProp` (a `boolProp` cannot hold it and silently becomes false); the plugin requires a literal because an unresolved variable silently reads `false`. A wrong shape produces an error naming the expected type, the received value, and a worked example. See [property-recipes.md](property-recipes.md).

### `delete`

Delete an element and its descendants.

```bash
jmeter-cli delete --elementId <id> --json
```

### `batch-delete`

Delete several elements in one shot (max 50 ids). Descendants of another listed id are skipped.

```bash
jmeter-cli batch-delete --elementIds 5,6,7 --json
```

Options: `--elementIds <csv>` required.

Descendants of another listed id are skipped. Max 50 ids. Direct CLI deletes have **no snapshot and no undo** — back up the `.jmx` first if the plan has an associated file.

### `move`

Move an element under another parent.

```bash
jmeter-cli move --elementId <id> --targetParentId <parentId> --position last --json
```

Options: `--elementId <id>` required, `--targetParentId <id>` required, `--position first|last|before:<id>|after:<id>`.

### `batch-move`

Move several elements to one shared parent at a shared position in one shot (max 50 ids). All-or-nothing: any validation violation aborts the whole batch.

```bash
jmeter-cli batch-move --elementIds 5,6 --targetParentId <id> --position first --json
```

Options: `--elementIds <csv>` required, `--targetParentId <id>` required, `--position first|last|before:<id>|after:<id>`.

### `toggle`

Enable, disable, or toggle an element.

```bash
jmeter-cli toggle --elementId <id> --action disable --json
```

Options: `--elementId <id>` required, `--action enable|disable|toggle`.

### `batch-toggle`

Apply one shared enable/disable/toggle action to several elements (max 50 ids) with a single GUI refresh.

```bash
jmeter-cli batch-toggle --elementIds 5,6,7 --action disable --json
```

Options: `--elementIds <csv>` required, `--action enable|disable|toggle` (default `toggle`).

### `batch`

Apply the same properties to several elements.

```bash
jmeter-cli batch --elementIds 5,6,7 --properties "{\"HTTPSampler.domain\":\"example.com\"}" --json
```

Options: `--elementIds <csv>` required, `--properties <json>` required.

Every id must be the **same elementType** — a mixed list is rejected and **nothing is written**. Group ids by type and issue one call per type. Max 50 ids.

### `validate`

Statically validate the current test plan (structure + logic lint). Read-only: no plan mutation, no test execution, no goal evidence.

```bash
jmeter-cli validate --json
```

The payload starts with `## Test Plan Validation: PASS|FAIL`. **The exit code is 0 for both** — gate on the payload text, never on `$?`. It cannot see undefined `${var}` references or missing HTTP targets (definition sites are not statically enumerable) — the smoke run is the arbiter for those. See "Verify before reporting done" in SKILL.md.

### `run`

Start the current JMeter test plan (whole plan; cannot target a sub-tree). Returns once the engine confirms start; does not block until completion unless `--wait` is given. `--mode smoke` runs ALL thread groups at minimal cost (1 thread x 1 iteration, timers always skipped, assertions kept) and blocks until the verdict returns. NOTE: smoke actually EXECUTES the plan and sends real requests (write endpoints will be hit once) — it is not a static check.

```bash
jmeter-cli run --ignoreTimers true --wait --timeout 30000 --json
jmeter-cli run --mode smoke --json
```

Options: `--properties <json>` (global JMeter properties injected before start, like `-J`; read them as `${__P(name)}` or `props.get("name")` — values may be strings, numbers or booleans; `resultcollector.action_if_file_exists` is rejected because JMeter freezes it at startup), `--ignoreTimers <bool>` (skip timer delays; ignored in smoke mode), `--mode normal|smoke` (default `normal`), `--wait` (poll `status` until the test finishes, bounded by `--timeout`), `--timeout <ms>`.

**Smoke verdicts** (the payload text, not the exit code): `Smoke validation completed: PASS (zero errors)` · `Smoke validation completed: FAIL` · `Smoke validation completed: FAIL (zero samples executed ...)` — nothing ran, do not count as a pass · `Smoke validation still running` / `Turn budget exhausted` — **no verdict**, poll `status` then `results`. Smoke blocks up to **180 s** internally.

**`run` can rewrite the open `.jmx`.** JMeter defaults to `save_automatically_before_run=true`, so `run` (smoke included) saves the live tree to the plan's associated file before starting. Use `save` when the file must be written without a run, or written to a new path.

**`--wait` timing out does not stop the test.** The CLI exits 1 while the test keeps running and is never cancelled — poll `status` yourself or give it more `--timeout`.

**`run --wait` breaks `--json` output.** The captured `run_test` payload (for smoke, the PASS/FAIL verdict) is printed as **plain text to stdout before** the JSON envelope, with no `--json` guard. `run --wait --json | jq` therefore fails to parse. Drop `--json` for `--wait` runs and read the verdict from the text, or use `--json` without `--wait`.

### `stop`

Force-stop the running test immediately (JMeter `ACTION_STOP`). Errors if no test is running.

```bash
jmeter-cli stop --json
```

### `shutdown`

Gracefully stop the running test (JMeter `ACTION_SHUTDOWN` — lets in-flight samples finish). Errors if no test is running.

```bash
jmeter-cli shutdown --json
```

### `status`

Show the current test execution status: running state, elapsed, thread progress, and sample counts.

```bash
jmeter-cli status --json
```

Covers only the latest run in this GUI session (see `results` below). `**State**: Running` is the marker that a run is live; `**Started by**: USER|AGENT` tells you who started it.

### `results`

Show test results: summary statistics (incl. P50/P90/P95/P99 response-time percentiles, overall and per sampler) and/or individual sample details.

```bash
jmeter-cli results --format both --limit 20 --json
jmeter-cli results --format samples --statusFilter failure --includeDetails true --limit 10 --json
```

Options: `--format summary|samples|both` (default `summary`), `--limit <n>` (max 50, default 20), `--offset <n>`, `--includeDetails <bool>`, `--statusFilter all|success|failure`.

Results are process-global and cover **only the most recent run** in this GUI session — starting another run clears them, including runs a human starts from the GUI. `status` prints a `**Started by**: USER|AGENT` line; check it matches the run you started. Only the most recent **1000 samples** are retained (the sample table/details); summary statistics and percentiles always cover the **full run**. Failed-assertion messages appear only with `--includeDetails true`.

### `agent`

Send a natural-language message to the jmeter-agent loop running in the GUI.

```bash
jmeter-cli agent "add a thread group with 5 users named TG2" --json
jmeter-cli agent "/goal make the login flow pass with assertions" --json
```

Options: positional message or `--message <text>`, `--session <key>`, `--timeout <ms>`.

Omit `--session` to share the GUI panel's own session (the instance's `instanceId`) — that is what the GUI chat uses. Pass a key only for an isolated conversation; **never hardcode `jmeter-ai-chat`** (it is the legacy global key and opens a separate conversation).

Blocks until the turn ends: default wait is the instance's `agentTimeoutMs` + 10 s (310 s fallback). On timeout the turn is cancelled **server-side** (`cancelled: true`, `cancelReason: "timeout"`, `partialContent` holds any partial reply) and edits may be partially applied — re-read `tree` afterwards. A reply of `Message injected into current conversation.` means a turn was already running and your text was queued, **not** executed. See "Escalation" in SKILL.md.

### `tool`

Run an allowed IPC tool directly.

```bash
jmeter-cli tool get_test_plan_tree --params "{\"includeProperties\":false,\"maxDepth\":2}" --json
```

Options: `<name>` required, `--params <json>` defaults to `{}`.

## Allowed Raw Tools

The IPC server only allows these tools over `jmeter-cli tool`.

### Tree CRUD

- `create_jmeter_element`: `{ "elementType": "...", "elementName": "...", "parentId": 1, "properties": {...} }`
- `update_jmeter_element`: `{ "elementId": 1, "properties": {...} }`
- `batch_update_jmeter_elements`: `{ "elementIds": [1,2], "properties": {...} }`
- `delete_jmeter_element`: `{ "elementId": 1 }`
- `batch_delete_jmeter_elements`: `{ "elementIds": [1,2] }` (descendants of another listed id are skipped)
- `move_jmeter_element`: `{ "elementId": 1, "targetParentId": 2, "position": "last" }`
- `batch_move_jmeter_elements`: `{ "elementIds": [1,2], "targetParentId": 3, "position": "last" }` (all-or-nothing)
- `copy_paste_jmeter_element`: `{ "elementId": 1, "targetParentId": 2, "position": "last" }`
- `toggle_jmeter_element`: `{ "elementId": 1, "action": "enable|disable|toggle" }`
- `batch_toggle_jmeter_elements`: `{ "elementIds": [1,2], "action": "toggle" }`

### Static Validation

- `validate_test_plan`: `{}` (read-only structure/logic lint; direct IPC calls record no goal evidence)

### Inspection

- `get_script_info`: `{}`
- `get_selected_element`: `{ "includeProperties": true, "maxDepth": -1 }`
- `get_test_plan_tree`: `{ "includeProperties": true, "maxDepth": -1 }`
- `find_element`: `{ "searchBy": "name|elementType|path|elementId", "query": "...", "exactMatch": true, "includeProperties": true, "maxDepth": 0, "offset": 0, "limit": 20 }`
- `query_element_properties`: `{ "elementType": "...", "propertyName": "...", "propertyValue": "...", "matchMode": "exact|contains", "includeProperties": true, "maxDepth": 0, "offset": 0, "limit": 20 }`
- `get_log_panel_content`: `{ "startLine": 1, "endLine": 100, "maxLines": 100 }`; omit line bounds for tail mode.

### JMX Files

- `parse_jmx_file`: `{ "filePath": "path.jmx", "includeProperties": true, "maxDepth": -1 }`
- `parse_jmx_file` query mode: `{ "filePath": "path.jmx", "elementType": "httpsampler", "propertyName": "HTTPSampler.domain", "propertyValue": "example.com", "matchMode": "contains", "offset": 0, "limit": 20 }`
- `open_jmx_file`: `{ "filePath": "path.jmx", "merge": false, "includeProperties": false, "maxDepth": -1 }`
- `save_test_plan`: `{}` (save back to the associated file) or `{ "filePath": "path.jmx", "overwrite": true }` (Save As; `overwrite` required when the file exists) — prefer the `save` command.

### Test Execution

Prefer the dedicated top-level commands — `run`, `stop`, `shutdown`, `status`, `results` — over the raw tools below. The raw tools remain available via `tool` for parity.

- `run_test`: `{ "action": "start|stop|shutdown", "mode": "normal|smoke", "ignore_timers": false }`
- `get_test_status`: `{}`
- `get_test_results`: `{ "format": "summary|samples|both", "limit": 20, "offset": 0, "include_details": false, "status_filter": "all|success|failure" }`

## Common End-to-End Examples

Full task recipes (build / verify / diagnose / load-test / edit an existing `.jmx`) live in
[workflows.md](workflows.md). The minimal chain:

### Create a minimal HTTP test

```bash
jmeter-cli tree --includeProperties false --maxDepth 0 --json
#   -> the root node IS the Test Plan; its "elementId" is <testPlanId>
jmeter-cli create --elementType threadgroup --elementName TG1 --parentId <testPlanId> --properties "{\"ThreadGroup.num_threads\":5,\"ThreadGroup.ramp_time\":10}" --json
jmeter-cli create --elementType httpsampler --elementName "GET /health" --parentId <threadGroupId> --properties "{\"HTTPSampler.domain\":\"example.com\",\"HTTPSampler.path\":\"/health\",\"HTTPSampler.method\":\"GET\"}" --json
jmeter-cli get --elementId <threadGroupId> --includeProperties true --maxDepth 1 --json
```

There is no `testplan` elementType — the Test Plan node is not in the element registry, so
`find --searchBy elementType --query testplan` always errors. Take its id from the tree root.

### Load and inspect a JMX file

```bash
jmeter-cli tool parse_jmx_file --params "{\"filePath\":\"D:/tests/api.jmx\",\"includeProperties\":false,\"maxDepth\":2}" --json
jmeter-cli open --file "D:/tests/api.jmx" --includeProperties false --maxDepth 2 --json
```

`parse` is read-only and returns **no** `elementId`s; `open` replaces the live plan (unsaved edits
are discarded without prompting). Use absolute paths. See [workflows.md](workflows.md) Recipe E.

### Deliver the edited plan as a `.jmx`

```bash
jmeter-cli save --file "D:/tests/api-v2.jmx" --json   # mode: "save_as"
jmeter-cli save --json                                # rewrite the associated file instead
```

`--file` needs `--overwrite` when the target already exists; the payload carries `filePath` and `bytes`.

### Run and collect results

```bash
jmeter-cli validate --json          # payload says PASS or FAIL; exit code is 0 either way
jmeter-cli run --mode smoke --json  # require "Smoke validation completed: PASS (zero errors)"
jmeter-cli status --json
jmeter-cli results --format both --limit 20 --json
```
