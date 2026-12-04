package dev.deskhand.server

import dev.deskhand.core.Ids
import dev.deskhand.core.J
import dev.deskhand.core.bool
import dev.deskhand.core.int
import dev.deskhand.core.obj
import dev.deskhand.core.str
import dev.deskhand.core.textOrNull
import dev.deskhand.deck.DockLayout
import dev.deskhand.deck.LaptopHub
import dev.deskhand.service.Engine
import dev.deskhand.service.Nightly
import dev.deskhand.service.NightlyReport
import dev.deskhand.service.Scheduler
import dev.deskhand.service.Settings
import dev.deskhand.skills.BridgeAction
import dev.deskhand.skills.RunStatus
import dev.deskhand.skills.ScreenBridge
import dev.deskhand.skills.SkillCodec
import dev.deskhand.skills.Trigger
import dev.deskhand.store.SkillEntry
import dev.deskhand.teach.TeachRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * REST routes. Three bearer tokens, least privilege:
 *  - admin (Settings.serverToken): everything except /ws. This is "you" (curl, tools/, Claude Code via /mcp).
 *  - dock (random per process, handed to the dock WebView): read-only /api/dock/... only.
 *  - laptop (Settings.laptopToken): /ws only.
 * Static dock assets (/dock/...) are public: they are the app's own HTML/JS and hold no data.
 * Nothing here can reach the Bluetooth keyboard; that path exists only from a tap on the dock.
 */
class Api(
    private val engine: Engine,
    private val bridge: ScreenBridge,
    private val settings: Settings,
    private val nightly: Nightly,
    private val scheduler: Scheduler?,
    private val mcp: McpHandler,
    private val laptop: LaptopHub,
    private val scope: CoroutineScope,
    private val dockToken: String,
    private val assets: (String) -> ByteArray?,
    private val layout: () -> JsonObject,
    private val hidStatus: () -> JsonObject = { J.obj("state" to "unavailable") },
    private val appVersion: String = "dev",
) {
    private val store get() = engine.store

    private fun admin(h: Handler): Handler = { req ->
        checkOrigin(req)
        if (!Ids.secretEquals(req.bearer, settings.serverToken)) Response.error(401, "missing or wrong bearer token")
        else h(req)
    }

    private fun dockOrAdmin(h: Handler): Handler = { req ->
        checkOrigin(req)
        val t = req.bearer
        if (!Ids.secretEquals(t, dockToken) && !Ids.secretEquals(t, settings.serverToken)) Response.error(401, "missing or wrong bearer token")
        else h(req)
    }

    /** Defence against DNS rebinding: browsers send Origin; only the phone's own dock page is allowed. */
    private fun checkOrigin(req: Request) {
        val origin = req.header("origin") ?: return
        val host = origin.substringAfter("://").substringBefore('/').substringBefore(':')
        if (host != "localhost" && host != "127.0.0.1") throw HttpError(403, "origin not allowed")
    }

    fun router(): Router = Router().apply {
        get("/health", admin { Response.text("ok") })
        get("/api/status", admin { Response.json(status()) })

        // ---- M1 debug endpoints ----
        get("/debug/tree", admin { req ->
            // A dump replaces the node refs the runner is using, so not while a run owns the screen.
            if (engine.queue.busy.value) throw HttpError(409, "a skill run is using the screen: ${engine.queue.current.value}")
            val tree = bridge.dumpTree()
            if (req.query["format"] == "text") Response.text(tree.toPromptText())
            else Response.json(buildJsonObject {
                put("tokensEstimate", tree.estimateTokens())
                put("tree", tree.toJson())
            })
        })
        post("/debug/act", admin { req -> Response.json(debugAct(req.json())) })
        get("/debug/screenshot", admin {
            val jpeg = bridge.screenshot() ?: throw HttpError(503, "screenshot failed (is the accessibility service on?)")
            Response.bytes(jpeg, "image/jpeg")
        })

        // ---- skills and runs (M2) ----
        get("/skills", admin { Response.json(JsonArray(store.listSkills().map { it.toJson(includeSkill = false) })) })
        post("/skills", admin { req ->
            val saved = engine.saveSkillJson(req.json(), req.query["note"] ?: "saved via API", "api")
            Response.json(J.obj("id" to saved.id, "version" to saved.version), 201)
        })
        get("/skills/{id}", admin { req ->
            val e = store.getSkill(req.param("id")) ?: throw HttpError(404, "no skill '${req.param("id")}'")
            Response.json(buildJsonObject {
                e.toJson().forEach { (k, v) -> put(k, v) }
                put("versions", JsonArray(store.skillVersions(e.skill.id).map { J.obj("version" to it.version, "savedAt" to it.savedAt, "note" to it.note) }))
            })
        })
        get("/skills/{id}/versions/{v}", admin { req ->
            val v = req.param("v").toIntOrNull() ?: throw HttpError(400, "bad version")
            val s = store.skillVersion(req.param("id"), v) ?: throw HttpError(404, "no such version")
            Response.json(SkillCodec.toJson(s))
        })
        delete("/skills/{id}", admin { req ->
            val ok = store.deleteSkill(req.param("id"))
            store.audit("skill.delete", "api", req.param("id"))
            if (ok) Response.json(J.obj("deleted" to true)) else throw HttpError(404, "no such skill")
        })
        post("/skills/{id}/run", admin { req ->
            val body = req.json()
            val params = body.obj("params")?.mapValues { it.value.textOrNull() ?: J.str(it.value) } ?: emptyMap()
            val dry = body.bool("dryRun") ?: false
            if (body.bool("wait") == false || req.query["wait"] == "false") {
                Response.json(J.obj("runId" to engine.runAsync(req.param("id"), params, Trigger.API, dry)), 202)
            } else {
                val rec = engine.run(req.param("id"), params, Trigger.API, dry)
                Response.json(rec.toJson("failed"), if (rec.status == RunStatus.ERROR) 422 else 200)
            }
        })
        get("/runs", admin { req ->
            val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 50
            Response.json(JsonArray(store.listRuns(req.query["skill"], limit).map { it.toJson("none") }))
        })
        get("/runs/{id}", admin { req ->
            val r = store.getRun(req.param("id")) ?: throw HttpError(404, "no such run")
            Response.json(r.toJson(req.query["trees"] ?: "failed"))
        })
        get("/runs/{id}/screenshot", admin { req ->
            Response.bytes(store.screenshot(req.param("id")) ?: throw HttpError(404, "no screenshot for this run"), "image/jpeg")
        })

        // ---- teach and compile (M3, M4) ----
        post("/teach", admin { req ->
            val tr = TeachRequest.fromJson(req.json())
            Response.json(J.obj("traceId" to engine.startTeach(tr, "api")), 202)
        })
        get("/traces", admin { req ->
            val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 30
            Response.json(JsonArray(store.listTraces(limit).map { J.obj("id" to it.id, "status" to it.status, "createdAt" to it.createdAt, "goal" to it.json.obj("request")?.str("goal")) }))
        })
        get("/traces/{id}", admin { req ->
            val t = store.getTrace(req.param("id")) ?: throw HttpError(404, "no such trace")
            val withTrees = req.query["trees"] == "1"
            Response.json(if (withTrees) t.json else dev.deskhand.teach.Trace.fromJson(t.json).toJson(withTrees = false))
        })
        post("/traces/{id}/compile", admin { req ->
            val t = engine.compileTrace(req.param("id"), "api")
            Response.json(t.toJson(withTrees = false))
        })

        // ---- nightly (M5) ----
        post("/nightly/run", admin {
            val s = scheduler ?: throw HttpError(503, "scheduler not running")
            if (s.nightlyRunning) throw HttpError(409, "nightly check already running")
            scope.launch { s.runNightlyNow() }
            Response.json(J.obj("started" to true), 202)
        })
        get("/nightly/last", admin { Response.json(nightly.lastReport()?.toJson() ?: J.obj()) })
        get("/repairs", admin { req ->
            val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
            Response.json(JsonArray(store.listRepairs(req.query["skill"], limit).map { it.toJson() }))
        })
        get("/audit", admin { req ->
            val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 100
            Response.json(JsonArray(store.listAudit(limit).map { it.toJson() }))
        })

        // ---- dock (M6) ----
        get("/dock", { _ -> Response.empty(302, mapOf("Location" to "/dock/index.html")) })
        get("/dock/{path...}", { req -> serveAsset(req.param("path")) })
        get("/api/dock/state", dockOrAdmin { Response.json(dockState()) })
        get("/api/dock/layout", dockOrAdmin { Response.json(layout()) })

        // ---- MCP (M7) ----
        post("/mcp", admin { req -> mcp.handle(req) })
        get("/mcp", admin { req -> mcp.handle(req) })
        delete("/mcp", admin { req -> mcp.handle(req) })

        // ---- laptop agent (M8) ----
        get("/ws", { req ->
            if (!Ids.secretEquals(req.bearer, settings.laptopToken)) Response.error(401, "wrong laptop pairing token")
            else Response.Upgrade { ws -> laptop.serve(ws) }
        })
    }

    private fun serveAsset(path: String): Response {
        if (path.contains("..") || path.startsWith("/")) throw HttpError(400, "bad path")
        val p = path.ifEmpty { "index.html" }
        val bytes = assets("dock/$p") ?: throw HttpError(404, "no asset $p")
        val type = when (p.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
        return Response.bytes(bytes, type)
    }

    private suspend fun debugAct(o: JsonObject): JsonObject {
        val action = when (o.str("action")) {
            "tap" -> BridgeAction.Tap(o.str("ref") ?: throw HttpError(400, "ref required"))
            "tapAt" -> BridgeAction.TapAt(o.int("x") ?: throw HttpError(400, "x required"), o.int("y") ?: throw HttpError(400, "y required"))
            "type" -> BridgeAction.SetText(o.str("ref") ?: throw HttpError(400, "ref required"), o.str("text") ?: "")
            "scroll" -> BridgeAction.Scroll(o.str("ref"), o.str("direction") ?: "down")
            "back" -> BridgeAction.Back
            "home" -> BridgeAction.Home
            "launch" -> BridgeAction.Launch(o.str("package") ?: throw HttpError(400, "package required"), o.bool("fresh") ?: false)
            else -> throw HttpError(400, "action must be one of tap, tapAt, type, scroll, back, home, launch")
        }
        if (engine.queue.busy.value) throw HttpError(409, "a skill run is using the screen: ${engine.queue.current.value}")
        val r = bridge.act(action)
        return J.obj("ok" to r.ok, "message" to r.message)
    }

    fun status(): JsonObject = buildJsonObject {
        put("version", appVersion)
        put("accessibility", bridge.isAvailable)
        put("queue", J.obj("busy" to engine.queue.busy.value, "current" to engine.queue.current.value, "pending" to engine.queue.pending))
        put("heartbeat", store.getMeta(Scheduler.META_HEARTBEAT)?.toLongOrNull() ?: 0L)
        put("skills", store.listSkills().size)
        put("claudeConfigured", !settings.claudeApiKey.isNullOrBlank())
        put("model", settings.model)
        put("ntfyConfigured", settings.ntfyConfigured)
        put("laptop", laptop.state.toJson())
        put("hid", hidStatus())
    }

    private fun stale(e: SkillEntry, now: Long): Boolean {
        val last = e.lastRun ?: return true
        if (last.status != RunStatus.PASS) return true
        val every = e.skill.schedule.refreshMinutes ?: return false
        return now - (e.lastPass?.startedAt ?: 0) > every * 2 * 60_000L
    }

    fun dockState(): JsonObject {
        val now = engine.clock.now()
        return buildJsonObject {
            put("now", now)
            put("heartbeat", store.getMeta(Scheduler.META_HEARTBEAT)?.toLongOrNull() ?: 0L)
            put("accessibility", bridge.isAvailable)
            put("queue", J.obj("busy" to engine.queue.busy.value, "current" to engine.queue.current.value))
            put("skills", JsonObject(store.listSkills().associate { e ->
                e.skill.id to buildJsonObject {
                    put("name", e.skill.name)
                    put("kind", e.skill.kind.name.lowercase())
                    put("health", e.health.wire())
                    e.lastRun?.let { put("lastRunAt", it.startedAt); put("lastRunStatus", it.status.wire()) }
                    e.lastPass?.let { put("updatedAt", it.startedAt); put("outputs", J.of(it.outputs)) }
                    e.skill.schedule.refreshMinutes?.let { put("refreshMinutes", it) }
                    put("stale", stale(e, now))
                }
            }))
            put("laptop", laptop.state.toJson())
            put("hid", hidStatus())
            nightly.lastReport()?.let { r: NightlyReport -> put("nightly", J.obj("at" to r.finishedAt, "summary" to r.summaryText().lineSequence().first())) }
        }
    }

    /** Validates a layout for saving (the dock's edit page saves through the JS bridge, not HTTP). */
    fun validateLayout(o: JsonObject): List<String> = DockLayout.validate(o)
}
