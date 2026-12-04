# Deskhand

Turns the spare Nothing Phone (1) into a desk device: it gives AI agents hands in mobile apps
("skills"), repairs those skills every night, shows a dashboard of skill widgets, and works as a deck
for your personal laptop (agent over Wi-Fi) and your work laptop (Bluetooth keyboard, nothing
installed). Everything runs on the phone. The plan this implements is `../Deskhand Build Plan.md`;
rules for coding agents are in `CLAUDE.md`.

```
deskhand/
├── CLAUDE.md                 rules + skill schema for AI coding agents
├── android/                  the app (open this folder in Android Studio)
│   └── app/src/main/java/dev/deskhand/{core,skills,teach,llm,server,approvals,deck,store,service,a11y,hid,ui}
│   └── app/src/main/assets/dock/   dock HTML/CSS/JS + default layout
├── laptop-agent/             Python agent for your personal laptop (M8)
├── skills/                   skill JSON (hand-written M2 skills; export yours here to diff repairs)
└── tools/                    dh.py (CLI for every milestone check), install.sh, logcat.sh, mcp_smoke.py
```

## Status: what is built and what is checked

All milestones M0–M9 are implemented. "Later" items from the plan are not.

Checked while building (no phone was available):
- The whole app type-checks against the Android API 35 SDK, plus an API 30 (`minSdk`) pass where
  the only hits are constants behind `SDK_INT` checks.
- 60 JVM unit tests pass (`./gradlew :app:testDebugUnitTest`): skill format, runner (incl. 20/20
  battery runs on a fake Settings app and a clear failure record for a wrong selector), teach →
  compile → verify 3/3 with zero LLM calls, act skills stopping before the final tap, nightly
  repair of a broken selector with before/after log, Claude tool loop with cost caps and Haiku's
  tiered pricing, HTTP server (auth, keep-alive, chunked, `Expect: 100-continue`, origin check),
  WebSocket, MCP, ntfy approval round trip with nonce check, tap gate, HID key map, scheduler.
- 8 laptop-agent tests pass (`pytest`).
- The full server stack ran on a fake phone and was driven by real clients: `curl`; the official
  MCP Python SDK 2.3 (list/run/health, negotiates protocol 2025-11-25); **Claude Code**
  (`claude mcp add … && claude mcp list` → `deskhand … ✓ Connected`); the real laptop agent over
  WebSocket; and the dock page in headless Chromium.

Not checked, so check these first on your machine and phone:
- **The Gradle build itself.** Google's Maven repository wasn't reachable from the build machine,
  so AGP never ran. Expect Android Studio's first sync to work; if it complains, the fix is in
  `android/gradle/libs.versions.toml` or `android/app/build.gradle.kts`.
- **Everything on the device**: Nothing OS accessibility trees, gestures, screenshots, the
  foreground service across reboots, the WebView bridge, Bluetooth HID.
- **The two hand-written skills** (`skills/*.json`) use the usual AOSP / Google Clock IDs; confirm
  them with `tools/dh.py tree` on your phone (M2).

## Deviations from the plan (and why)

| Plan | Built | Why |
|---|---|---|
| Ktor (CIO) + official MCP Kotlin SDK | Small HTTP/1.1 + WebSocket + MCP server on `java.net` (`server/`) | Couldn't fetch or verify Ktor/MCP SDK here; your CLAUDE.md rule says prefer SDK APIs. Verified with curl, the MCP Python SDK and Claude Code. Swap in Ktor later if you want; routes are isolated in `Api.kt`. |
| Room | `SQLiteOpenHelper` (`store/SqliteStore.kt`) | No KSP/Kotlin version lock-step; same tables (+ `run_steps`, `screenshots`, `traces`, `repairs`, `meta`). |
| kotlinx.serialization classes | Its JSON tree API, hand-mapped | No compiler plugin; the parser reports every problem in a skill at once. |
| Ktor client | `HttpURLConnection` | SDK API. |
| `launch.fresh` force-stops | Clears the app's task (`FLAG_ACTIVITY_CLEAR_TASK`) | Force-stopping other apps needs root on Android 14+. |
| One bearer token | Admin token + read-only dock token + laptop token (only `/ws`) | Least privilege: the laptop and the dock page can't run skills or reach MCP. |
| High-risk approval | Asked at the skill's `confirmGate` (with live context), not before the run | One prompt instead of two; the irreversible tap still only happens after Approve. |
| Nightly replays everything | Act skills replay as dry runs (stop before the gate/commit tap) | So the nightly check never sends, buys or deletes anything. |
| Scheduled refreshes | Only while the dock is on screen (setting) | So a refresh never hijacks the phone while you're using it. |
| Repair = LLM | Selector re-match against the last good run first, LLM only if that fails | Most app-update breaks are renamed IDs; this costs $0. Both paths must pass 3/3. |

Skill format extensions (all optional): `read.extract`, `tap.commit`, `selector.sibling`, short
ids/class names, `scrollTo.direction`. See `CLAUDE.md`.

## Open decisions: the defaults I picked

- **Model**: `claude-haiku-5-5` for teach and repair (the plan says start cheap). Prices are built in
  ($0.10/$0.50 per M tokens under 100k-token prompts, $0.50/$2.50 above). Caps: $0.50 per teach,
  $0.30 per repair, $1.00 per night. All in Settings.
- **ntfy**: ntfy.sh with long random topics generated on first run, plus a per-request nonce. Self-hosted
  ntfy with an access token is supported (Settings).
- **Personal laptop**: macOS first (active app via `lsappinfo`, no extra permissions), Windows and
  Linux supported too.
- **First three skills**: up to you. Two starter skills are in `skills/`.

## Build and install

1. Install Android Studio (it brings the JDK and the Android SDK). Open `deskhand/android`. Let it
   sync; if it offers to install SDK Platform 35, accept.
2. Phone: do the plan's "Phone setup" checklist (separate Google account, no screen lock, USB
   debugging, charger + charge limit).
3. With the phone on USB: `tools/install.sh --desk` (builds, installs, grants permissions, enables
   the accessibility service, sets stay-awake-while-charging and unrestricted battery). Or press Run
   in Android Studio and use the setup buttons in the app.
4. In the app: copy the **server token**, set the **Claude API key**, and subscribe to the **request
   topic** in the ntfy app on your daily phone. Tap **Send a test notification**.
5. On your laptop:
   ```bash
   export DESKHAND=http://<phone-ip>:8790          # shown in the app and its notification
   export DESKHAND_TOKEN=<server token>
   python3 tools/dh.py health                       # → ok
   ```

Run the tests: `cd android && ./gradlew :app:testDebugUnitTest` and
`cd laptop-agent && pip install -e '.[test]' && pytest`.

## Milestone checks on the phone

Do them in order; commit at each green one.

**M0 Skeleton**
- [ ] `tools/dh.py health` prints `ok` from your laptop; `curl` without the token gets 401.
- [ ] Still `ok` after the screen has been off for an hour (on the charger), and after a reboot.

**M1 Accessibility bridge**
- [ ] `tools/dh.py m1-demo` opens Settings, taps Battery and prints the percentage, using only the debug endpoints.
- [ ] `tools/dh.py tree --json` on a typical screen shows `tokensEstimate` under ~3000.
- Also try `tools/dh.py tree`, `tools/dh.py act tap n12`, `tools/dh.py shot screen.jpg`.

**M2 Skill runner**
- [ ] Check the IDs in `skills/settings-battery.json` and `skills/clock-next-alarm.json` against
      `tools/dh.py tree` (open those screens first) and adjust, then `tools/dh.py save skills/…json`.
- [ ] `tools/dh.py reliability settings-battery` and `… clock-next-alarm`: at least 19/20 each.
- [ ] `tools/dh.py save tools/fixtures/broken-battery.json && tools/dh.py run broken-battery` fails at
      step 2; `tools/dh.py getrun <run-id> --trees` shows the screen it saw; `tools/dh.py runshot <run-id> f.jpg`.

**M3 Teacher** and **M4 Compiler**
- [ ] `tools/dh.py teach com.android.settings "Read the battery percentage" --refresh 30`, then
      `tools/dh.py trace <id> --wait`: status `compiled`, every step lists the node it touched.
- [ ] The same for one read task in a real third-party app.
- [ ] `tools/dh.py reliability <new-skill-id> 3`: 3/3 with no LLM calls, each under 10 s.

**M5 Nightly check and repair**
- [ ] Edit a working skill's selector to a wrong value and save it (`tools/dh.py save`), then
      `tools/dh.py nightly --wait` (or wait for 03:00): the item says `repaired`.
- [ ] `tools/dh.py repairs` shows before/after for the changed step; the 08:00 ntfy summary arrives.

**M6 Dock**
- [ ] Edit the layout on the dock (✎) to show three of your skills; leave the phone 24 h: values
      stay fresh (no `stale` tags) without touching it.
- [ ] Tapping a "run" button runs its skill and the dock comes back.
- [ ] `tools/check-cutout.sh` with the dock open (then the ✎ editor, then Settings): in portrait and both
      landscape rotations, nothing sits under the camera hole.

**M7 MCP and approvals**
- [ ] `claude mcp add --transport http deskhand http://<phone-ip>:8790/mcp --header "Authorization: Bearer <token>"`
      (Settings has a copy button), then `claude mcp list` shows Connected and Claude Code can list and run skills.
      `python3 tools/mcp_smoke.py` does the same from Python.
- [ ] A high-risk skill sends an Approve/Deny notification to your daily phone and only finishes after Approve.

**M8 Personal laptop deck**
- [ ] `cd laptop-agent && pip install -e . && cp config.example.toml ~/.config/deskhand/agent.toml`,
      fill in `phone_url` and the **laptop token**, run `deskhand-agent`. On macOS, allow the terminal
      in System Settings → Privacy & Security → Accessibility (for key presses).
- [ ] Ten deck buttons work, CPU/RAM update live, and the deck page changes within a second of switching apps.

**M9 Work laptop Bluetooth deck**
- [ ] Check with IT that a Bluetooth keyboard is allowed.
- [ ] Deskhand → "Pair the work laptop": allow Bluetooth, start the keyboard, make discoverable, pair
      from the laptop. Mute in Teams/Zoom works from a dock button; the "Sign-off" snippet types correctly.

## Troubleshooting

- `tools/logcat.sh` (`adb logcat -s Deskhand:*`) and give the exact output to your coding agent.
- 503 from `/debug/*`: the accessibility service is off (Settings → Accessibility → Deskhand skills).
- 409 from `/debug/*`: a skill run owns the screen; wait for it.
- A skill lands on a login screen: it fails as `login_required` and is not repaired; sign in on the phone.
- Approvals always deny: check the ntfy topics in Settings and that your daily phone is subscribed
  to the request topic.
