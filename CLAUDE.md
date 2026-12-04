# Deskhand — rules for AI coding agents

Deskhand turns a spare Nothing Phone (1) into a desk device: app skills that agents can call, nightly
self-repair, a widget dock, and decks for two laptops. The full plan is `Deskhand Build Plan.md` (one
folder up). Work on **one milestone at a time** and stop when its acceptance check passes on the phone.

## Stack and boundaries

- **Kotlin only in the Android app** (`android/`). **Python only in `laptop-agent/`.**
- Android: one app, `dev.deskhand`, `minSdk 30`, `targetSdk 35`, AGP 8.13.2, Kotlin 2.2.20, Gradle 8.14.3.
- Everything runs inside the foreground service `DeskhandService` via `service/AppGraph.kt`.
- Packages (`android/app/src/main/java/dev/deskhand/`):

| Package | Job | Android-free? |
|---|---|---|
| `core/` | logging, clock, ids/tokens, JSON helpers | yes |
| `skills/` | skill model + codec, UiTree, selector matcher, validators, templating, `ScreenBridge`, `SkillRunner`, `RunQueue` | yes |
| `teach/` | `Teacher` (LLM agent), `Compiler` (trace → skill, verify 3/3), `Repairer` | yes |
| `llm/` | `LlmClient` → Claude Messages API with tool use, pricing, cost caps. **The only code that calls Claude.** | yes |
| `server/` | HTTP/1.1 server, WebSocket, REST routes (`Api.kt`), MCP endpoint (`Mcp.kt`) | yes |
| `approvals/` | `ApprovalGate`, ntfy client + approval flow | yes |
| `deck/` | deck actions, `TapGate`/`UserTap`, laptop hub, dock layout | yes |
| `store/` | `Store` interface, `MemoryStore` (tests), `SqliteStore` (phone) | interface yes |
| `service/` | `Engine` (the one facade), `Nightly`, `Scheduler`, settings, the service, `AppGraph` | Engine/Nightly/Scheduler/Settings yes |
| `a11y/` | `AccessibilityService`, tree dump, `A11yScreenBridge` | no |
| `hid/` | Bluetooth HID keyboard + media (`HidKeys.kt` is Android-free) | no |
| `ui/` | dock WebView + JS bridge, settings, pairing (all built in code, no layout XML) | no |

`ArchitectureTest` enforces the Android-free column, and these rules:

- **Only buttons you tap can send keys.** The Bluetooth keyboard (`hid/`) is reachable only from
  `ui/DockBridge.kt` and `ui/PairingActivity.kt`, and every send needs a fresh `UserTap` from
  `TapGate` (a real touch on the dock in the last 1.5 s, no skill run or injected gesture in progress).
  Never add a REST route, MCP tool, scheduler hook or skill step that reaches `hid/` or deck outputs.
- Every REST/MCP request needs a bearer token. Admin token = everything; dock token = read-only
  `/api/dock/*`; laptop token = `/ws` only. Static `/dock/*` assets are public (no data).
- Medium-risk skills need approval when an agent (MCP) runs them; high-risk skills always stop at
  their `confirmGate`. Approvals fail closed (no ntfy, no answer in 5 minutes → deny).
- Scheduled refreshes never run act skills. Nightly checks run act skills as **dry runs** (stop
  before the `confirmGate` / `commit` tap, only checking the target is on screen).

## Dependencies

Never add a dependency without saying why. Prefer Android SDK APIs over libraries. Current list:
`kotlinx-coroutines-android` (service, queue, scheduler, server) and `kotlinx-serialization-json`
(JSON tree API only — no `@Serializable`, no compiler plugin), `junit` for tests.
Deliberately *not* used: Ktor, the MCP Kotlin SDK, Room/KSP, AndroidX (see README, "Deviations").
Laptop agent: `websockets`, `psutil`, `pynput`.

## Tests

Every feature gets a unit test or a script in `tools/` that exercises it on a device.

- `cd android && ./gradlew :app:testDebugUnitTest` — JVM tests with fakes: `testing/Fakes.kt` has a
  scripted fake phone (`FakeApp` implements `ScreenBridge`), `FakeClock`, `ScriptedLlm`.
- `cd laptop-agent && python -m pytest`
- On the phone: `tools/dh.py …` (see README for each milestone's check), logs via `tools/logcat.sh`
  (`adb logcat -s Deskhand:*`). When stuck, paste the exact logcat output, not a description.

## Skill format (the contract every part shares)

A skill is one JSON document: which app, what inputs, a list of steps, and what it returns.

```json
{
  "id": "package-eta",
  "version": 3,
  "name": "Read package ETA",
  "app": { "package": "com.example.delivery", "minVersionSeen": "5.12.0" },
  "kind": "read",
  "risk": "low",
  "params": [
    { "name": "order", "type": "string", "required": false, "default": "latest" }
  ],
  "steps": [
    { "op": "launch", "package": "com.example.delivery", "fresh": true },
    { "op": "waitFor", "sel": { "id": "com.example.delivery:id/orders_tab" }, "timeoutMs": 8000 },
    { "op": "tap", "sel": { "id": "com.example.delivery:id/orders_tab" } },
    { "op": "tap", "sel": { "textContains": "{{order}}", "class": "android.widget.TextView" }, "optional": true },
    { "op": "read", "sel": { "id": "com.example.delivery:id/eta_text" }, "into": "eta" },
    { "op": "read", "sel": { "id": "com.example.delivery:id/status" }, "into": "status" }
  ],
  "outputs": {
    "eta":    { "type": "string", "pattern": "^(Today|Tomorrow|[A-Z][a-z]{2}).*" },
    "status": { "type": "string", "enum": ["Ordered", "Shipped", "Out for delivery", "Delivered"] }
  },
  "schedule": { "refreshMinutes": 30, "nightlyCheck": true }
}
```

**Step ops (v1).** The runner implements exactly these.

| Op | Does | Key fields |
|---|---|---|
| `launch` | Opens an app by package; `fresh` clears its task first (force-stop is impossible without root on Android 14+) | `package`, `fresh` |
| `waitFor` | Waits until a selector matches (polls every 200 ms) | `sel`, `timeoutMs` (default 8000) |
| `tap` | Clicks the matched node (or its nearest clickable ancestor; falls back to a gesture at its centre) | `sel`, `optional`, `timeoutMs`, `commit` |
| `type` | Sets text in a field; supports `{{param}}` | `sel`, `text` |
| `scrollTo` | Scrolls a container until a selector is visible | `container`, `sel`, `maxScrolls`, `direction` |
| `read` | Saves a node's text (or content description) into an output | `sel`, `into`, `extract` |
| `back` / `home` | Presses the system button | none |
| `assert` | Fails the run if a selector is (or isn't) present | `sel`, `present` |
| `confirmGate` | Stops here until the user approves (act skills only) | `summary` |

`tap`, `type`, `read` and `assert` also poll for their selector for `timeoutMs` (default 3000 ms;
`assert` 1500 ms). Any step may set `"optional": true` (a miss is skipped instead of failing).

**Deskhand extensions to the plan's format** (all optional):
- `read.extract`: regex applied to the node text; group 1 if present, else the whole match (`"(\\d+)%"`).
- `tap.commit: true`: marks the final irreversible tap of an act skill; dry runs stop before it.
- `selector.sibling`: the node must share its parent with a node matching this selector
  (anchors a changing value to a stable label: `{"id":"android:id/summary","sibling":{"text":"Battery"}}`).
- Short ids (`"id": "title"`) match any package's `:id/title`; simple class names (`"class": "Button"`) match the last segment.
- `scrollTo.direction`: `down` (default), `up`, `left`, `right`.

**Selectors** match accessibility nodes. Preference order when generating: `id`, `desc`,
`text`/`textContains`, `class`, `index` (nth match). Fields are ANDed. Never store screen
coordinates as the primary selector.

**Risk levels**: `low` = only reads, never asks. `medium` = reversible change; asks when an agent
calls it, not when you tap a dock button. `high` = money/messages/deletes/bookings; always asks, and
must contain a `confirmGate` before the final tap. Act skills are medium or high.

**Output validators** (`type`: string|number|integer|boolean, `pattern` (searched, so anchor it),
`enum`, `minLength`, `required`): a run that "succeeds" but returns a value failing its validator
counts as broken (`validation_failed`). Validation runs in `SkillCodec.validate`, which reports every
problem at once.

## Interfaces (implement against these)

| Interface | Methods | Used by |
|---|---|---|
| `ScreenBridge` | `dumpTree()`, `act(action)`, `screenshot()`, `launch(pkg, fresh)` | runner, teacher, repairer |
| `SkillRunner` | `run(skill, params, options): RunResult` | queue, engine, scheduler, compiler |
| `Teacher` | `teach(request, traceId): Trace` | `/teach` |
| `Compiler` | `compile(trace): CompileResult`, `verify(skill, times = 3): VerifyResult` | teach flow, repairer |
| `Repairer` | `repair(skill, failedRun, costCapUsd?): RepairResult` | nightly |
| `ApprovalGate` | `request(summary, risk, details): Decision` (≤ 5 min) | engine (MCP medium), runner (`confirmGate`) |
| `LlmClient` | `runToolLoop(system, userContent, tools, executor, maxSteps, costCapUsd)`, `structured(...)` | teacher, compiler, repairer |
| `DeckOutput` | `send(action, tap: UserTap)` → `LaptopHub`, `BluetoothHidOutput` | dock buttons only |
