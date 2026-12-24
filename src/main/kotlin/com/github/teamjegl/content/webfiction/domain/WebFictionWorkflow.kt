package com.github.teamjegl.content.webfiction.domain

import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.ReviewStatus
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

        fun afterAiPrecheck(
            contentId: UUID,
            status: AiPrecheckStatus,
            summary: String?,
            now: Instant,
        ): WebFictionVerificationWorkflow {
            require(status != AiPrecheckStatus.DISABLED) { "Pre-check status must reflect execution" }
            return WebFictionVerificationWorkflow(
                contentId = contentId,
                workflowType = VerificationWorkflowType.WEB_FICTION_REQUEST,
                verificationMode = VerificationMode.AI_PRIMARY_THEN_ADMIN,
                stage = VerificationStage.AI_PRECHECK_COMPLETED,
                aiPrecheckStatus = status,
                aiPrecheckSummary = summary?.take(SUMMARY_MAX),
                aiPrecheckedAt = now,
                decidedBy = null,
                decidedAt = null,
                createdAt = now,
                updatedAt = now,
            )
        }

        private const val SUMMARY_MAX = 500
    }
}

/**
 * Duet-D17 anti-scraping guard: blocks scraping directives, scraped HTML payloads,
 * webtoon/webnovel platform scraping URLs, and outbound HTTP scraping targets.
 */
class ScrapingGuard(
    private val blockedHosts: Set<String>,
    private val blockedProviderTokens: Set<String>,
) {
    private val normalizedHosts =
        blockedHosts.map { it.lowercase(Locale.ROOT).trim() }.filter { it.isNotEmpty() }.toSet()
    private val normalizedTokens =
        blockedProviderTokens.map { it.lowercase(Locale.ROOT).trim() }.filter { it.isNotEmpty() }.toSet()

    fun validateDraft(
        draft: ContentDraft,
        webFictionCategory: Boolean,
    ) {
        val violations = mutableListOf<FieldViolation>()
        checkAttributes(draft.attributes.values, webFictionCategory, violations)
        checkDescription(draft.description, webFictionCategory, violations)
        checkExternalIds(draft.externalIds, webFictionCategory, violations)
        if (violations.isNotEmpty()) throw InvalidInput(violations)
    }

    fun validateChange(
        change: ContentChange,
        webFictionCategory: Boolean,
    ) {
        val violations = mutableListOf<FieldViolation>()
        change.attributes?.let { checkAttributes(it, webFictionCategory, violations) }
        change.description?.value?.let { checkDescription(it, webFictionCategory, violations) }
        change.externalIds?.let { checkExternalIds(it, webFictionCategory, violations) }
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
        webFictionCategory: Boolean,
        violations: MutableList<FieldViolation>,
    ) {
        attributes.forEach { (key, value) ->
            val lowerKey = key.lowercase(Locale.ROOT)
            val forbiddenKey = FORBIDDEN_KEY_PATTERN.containsMatchIn(lowerKey)
            val forbiddenValue = value is String && containsScrapingContent(value, webFictionCategory)
            if (forbiddenKey || forbiddenValue) {
                violations += FieldViolation("/attributes/$key", CODE)
            }
        }
    }

    private fun checkDescription(
        description: String?,
        webFictionCategory: Boolean,
        violations: MutableList<FieldViolation>,
    ) {
        if (description != null && containsScrapingContent(description, webFictionCategory)) {
            violations += FieldViolation("/description", CODE)
        }
    }

    private fun checkExternalIds(
        externalIds: List<ExternalId>,
        webFictionCategory: Boolean,
        violations: MutableList<FieldViolation>,
    ) {
        externalIds.forEachIndexed { index, externalId ->
            val lowerProvider = externalId.provider.lowercase(Locale.ROOT)
            val lowerId = externalId.id.lowercase(Locale.ROOT)
            val blockedProvider = normalizedTokens.any { token -> lowerProvider.contains(token) }
            val forbiddenTarget =
                normalizedHosts.any { host -> lowerId.contains(host) } ||
                    (webFictionCategory && URL_SCHEME_PATTERN.containsMatchIn(lowerId))
            if (blockedProvider || forbiddenTarget) {
                violations += FieldViolation("/externalIds/$index", CODE)
            }
        }
    }

    private fun containsScrapingContent(
        text: String,
        webFictionCategory: Boolean,
    ): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        val hasHtml = HTML_PAYLOAD_PATTERN.containsMatchIn(lower)
        val hasBlockedHost = normalizedHosts.any { host -> lower.contains(host) }
        val hasDirectUrl = webFictionCategory && URL_SCHEME_PATTERN.containsMatchIn(lower)
        return hasHtml || hasBlockedHost || hasDirectUrl
    }

    private fun isBlockedHost(host: String): Boolean = normalizedHosts.any { host == it || host.endsWith(".$it") }

    companion object {
        const val CODE = "SCRAPING_FORBIDDEN"
        private val FORBIDDEN_KEY_PATTERN = Regex("(scrape|scraper|crawl|crawler|xpath|cssselector|sourcehtml|rawhtml)")
        private val HTML_PAYLOAD_PATTERN = Regex("(<\\s*!doctype\\s+html|<\\s*html\\b|<\\s*script\\b)")
        private val URL_SCHEME_PATTERN = Regex("https?://")
    }
}
