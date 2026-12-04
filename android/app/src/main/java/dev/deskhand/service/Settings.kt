package dev.deskhand.service

import dev.deskhand.core.Ids

/**
 * App settings. AndroidSettings stores them in SharedPreferences with the Claude API key encrypted
 * by an Android Keystore key; MemorySettings is for tests and the JVM simulator.
 */
interface Settings {
    /** Bearer token for every REST/MCP request. Generated on first run. */
    var serverToken: String
    /** Separate token the laptop agent uses for /ws only. */
    var laptopToken: String

    var claudeApiKey: String?
    var model: String
    /** Price override in USD per million tokens; null = built-in table. */
    var priceInputPerM: Double?
    var priceOutputPerM: Double?
    var teachCostCapUsd: Double
    var repairCostCapUsd: Double
    var nightlyBudgetUsd: Double

    var ntfyServer: String
    var ntfyRequestTopic: String
    var ntfyResponseTopic: String
    var ntfyToken: String?

    var nightlyHour: Int
    var nightlyMinute: Int
    var summaryHour: Int

    /** Scheduled widget refreshes only run while the dock is in front (so they never hijack you). */
    var refreshOnlyWhenDockVisible: Boolean
    var returnToDock: Boolean
    /** Hold a partial wake lock while charging so the server answers with the screen off. */
    var keepAwakeWhileCharging: Boolean

    var hidLastDevice: String?

    val ntfyConfigured: Boolean
        get() = ntfyServer.isNotBlank() && ntfyRequestTopic.isNotBlank() && ntfyResponseTopic.isNotBlank()

    companion object {
        const val DEFAULT_MODEL = "claude-haiku-5-5"
        const val DEFAULT_NTFY = "https://ntfy.sh"
        const val PORT = 8790

        fun newTopic(kind: String) = "deskhand-$kind-" + Ids.token(24)
    }
}

class MemorySettings : Settings {
    override var serverToken: String = Ids.token()
    override var laptopToken: String = Ids.token()
    override var claudeApiKey: String? = null
    override var model: String = Settings.DEFAULT_MODEL
    override var priceInputPerM: Double? = null
    override var priceOutputPerM: Double? = null
    override var teachCostCapUsd: Double = 0.50
    override var repairCostCapUsd: Double = 0.30
    override var nightlyBudgetUsd: Double = 1.00
    override var ntfyServer: String = Settings.DEFAULT_NTFY
    override var ntfyRequestTopic: String = Settings.newTopic("req")
    override var ntfyResponseTopic: String = Settings.newTopic("resp")
    override var ntfyToken: String? = null
    override var nightlyHour: Int = 3
    override var nightlyMinute: Int = 0
    override var summaryHour: Int = 8
    override var refreshOnlyWhenDockVisible: Boolean = true
    override var returnToDock: Boolean = true
    override var keepAwakeWhileCharging: Boolean = true
    override var hidLastDevice: String? = null
}
