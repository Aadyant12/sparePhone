package dev.deskhand.approvals

import dev.deskhand.skills.Risk

enum class Decision {
    APPROVED, DENIED, TIMEOUT, UNAVAILABLE;

    val approved: Boolean get() = this == APPROVED
}

/**
 * Asks you (on your daily phone) before anything risky happens. Suspends up to 5 minutes;
 * no answer means deny. Implementations must fail closed.
 */
interface ApprovalGate {
    suspend fun request(summary: String, risk: Risk, details: Map<String, String> = emptyMap()): Decision
}

/** Used when approvals are not configured: everything that needs approval is refused. */
object DenyAllApprovals : ApprovalGate {
    override suspend fun request(summary: String, risk: Risk, details: Map<String, String>) = Decision.UNAVAILABLE
}
