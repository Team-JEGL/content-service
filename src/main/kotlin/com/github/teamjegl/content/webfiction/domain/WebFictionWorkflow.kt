package com.github.teamjegl.content.webfiction.domain

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.catalog.domain.or
import com.github.teamjegl.content.shared.domain.FieldViolation
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Unprocessable
import java.net.URI
import java.time.Instant
import java.util.Locale
import java.util.UUID

enum class VerificationWorkflowType { WEB_FICTION_REQUEST }

enum class VerificationMode { ADMIN_ONLY, AI_PRIMARY_THEN_ADMIN }

enum class VerificationStage {
    AWAITING_ADMIN_REVIEW,
    AI_PRECHECK_COMPLETED,
    ADMIN_APPROVED,
    ADMIN_REJECTED,
}

enum class AiPrecheckStatus { DISABLED, PASSED, FLAGGED, FAILED }

data class WebFictionVerificationWorkflow(
    val contentId: UUID,
    val workflowType: VerificationWorkflowType,
    val verificationMode: VerificationMode,
    val stage: VerificationStage,
    val aiPrecheckStatus: AiPrecheckStatus,
    val aiPrecheckSummary: String?,
    val aiPrecheckedAt: Instant?,
    val decidedBy: PrincipalRef?,
    val decidedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun completeAdminDecision(
        decision: ReviewStatus,
        reviewer: PrincipalRef,
        decidedAt: Instant,
    ): WebFictionVerificationWorkflow {
        val nextStage =
            when (decision) {
                ReviewStatus.APPROVED -> VerificationStage.ADMIN_APPROVED
                ReviewStatus.REJECTED -> VerificationStage.ADMIN_REJECTED
                ReviewStatus.PENDING -> error("Admin decision must be APPROVED or REJECTED")
            }
        return copy(
            stage = nextStage,
            decidedBy = reviewer,
            decidedAt = decidedAt,
            updatedAt = maxOf(updatedAt, decidedAt),
        )
    }

    companion object {
        fun adminOnly(
            contentId: UUID,
            now: Instant,
        ) = WebFictionVerificationWorkflow(
            contentId = contentId,
            workflowType = VerificationWorkflowType.WEB_FICTION_REQUEST,
            verificationMode = VerificationMode.ADMIN_ONLY,
            stage = VerificationStage.AWAITING_ADMIN_REVIEW,
            aiPrecheckStatus = AiPrecheckStatus.DISABLED,
            aiPrecheckSummary = null,
            aiPrecheckedAt = null,
            decidedBy = null,
            decidedAt = null,
            createdAt = now,
            updatedAt = now,
        )

        const val SUMMARY_MAX = 500
    }
}

/**
 * Duet-D17 anti-scraping guard:
 * - Content payload validation applies ONLY to webtoon/webnovel categories (and their subcategories).
 * - Outbound HTTP host blocking applies globally in ExternalHttpClient.
 */
class ScrapingGuard(
    blockedHosts: Set<String>,
    blockedProviderTokens: Set<String>,
) {
    private val normalizedHosts =
        blockedHosts.map { it.lowercase(Locale.ROOT).trim() }.filter { it.isNotEmpty() }.toSet()
    private val normalizedTokens =
        blockedProviderTokens.map { it.lowercase(Locale.ROOT).trim() }.filter { it.isNotEmpty() }.toSet()

    fun validateDraft(
        draft: ContentDraft,
        webFictionCategory: Boolean,
    ) {
        if (!webFictionCategory) return
        val violations = mutableListOf<FieldViolation>()
        checkAttributes(draft.attributes.values, violations)
        checkDescription(draft.description, violations)
        checkExternalIds(draft.externalIds, violations)
        if (violations.isNotEmpty()) throw InvalidInput(violations)
    }

    fun validateChange(
        current: Content,
        change: ContentChange,
        webFictionCategory: Boolean,
    ) {
        if (!webFictionCategory) return
        val effectiveAttributes =
            change.attributes?.let { current.attributes.values + it } ?: current.attributes.values
        val effectiveDescription = change.description.or(current.description)
        val effectiveExternalIds = change.externalIds ?: current.externalIds
        val violations = mutableListOf<FieldViolation>()
        checkAttributes(effectiveAttributes, violations)
        checkDescription(effectiveDescription, violations)
        checkExternalIds(effectiveExternalIds, violations)
        if (violations.isNotEmpty()) throw InvalidInput(violations)
    }

    fun assertOutboundAllowed(uri: URI) {
        val host = uri.host?.lowercase(Locale.ROOT) ?: return
        if (isBlockedHost(host)) {
            throw Unprocessable(CODE)
        }
    }

    private fun checkAttributes(
        attributes: Map<String, Any>,
        violations: MutableList<FieldViolation>,
    ) {
        attributes.forEach { (key, value) ->
            val lowerKey = key.lowercase(Locale.ROOT)
            val forbiddenKey = FORBIDDEN_KEY_PATTERN.containsMatchIn(lowerKey)
            val forbiddenValue = value is String && containsScrapingContent(value)
            if (forbiddenKey || forbiddenValue) {
                violations += FieldViolation("/attributes/$key", CODE)
            }
        }
    }

    private fun checkDescription(
        description: String?,
        violations: MutableList<FieldViolation>,
    ) {
        if (description != null && containsScrapingContent(description)) {
            violations += FieldViolation("/description", CODE)
        }
    }

    private fun checkExternalIds(
        externalIds: List<ExternalId>,
        violations: MutableList<FieldViolation>,
    ) {
        externalIds.forEachIndexed { index, externalId ->
            val lowerProvider = externalId.provider.lowercase(Locale.ROOT)
            val lowerId = externalId.id.lowercase(Locale.ROOT)
            val blockedProvider = normalizedTokens.any { token -> lowerProvider.contains(token) }
            val forbiddenTarget =
                normalizedHosts.any { host -> lowerId.contains(host) } ||
                    URL_SCHEME_PATTERN.containsMatchIn(lowerId)
            if (blockedProvider || forbiddenTarget) {
                violations += FieldViolation("/externalIds/$index", CODE)
            }
        }
    }

    private fun containsScrapingContent(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return HTML_PAYLOAD_PATTERN.containsMatchIn(lower) ||
            normalizedHosts.any { host -> lower.contains(host) } ||
            URL_SCHEME_PATTERN.containsMatchIn(lower)
    }

    private fun isBlockedHost(host: String): Boolean = normalizedHosts.any { host == it || host.endsWith(".$it") }

    companion object {
        const val CODE = "SCRAPING_FORBIDDEN"
        private val FORBIDDEN_KEY_PATTERN = Regex("(scrape|scraper|crawl|crawler|xpath|cssselector|sourcehtml|rawhtml)")
        private val HTML_PAYLOAD_PATTERN = Regex("(<\\s*!doctype\\s+html|<\\s*html\\b|<\\s*script\\b)")
        private val URL_SCHEME_PATTERN = Regex("https?://")
    }
}
