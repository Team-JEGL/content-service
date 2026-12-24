package com.github.teamjegl.content.webfiction.application

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.category.application.CategoryStore
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.ScrapingGuard
import com.github.teamjegl.content.webfiction.domain.WebFictionVerificationWorkflow
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Metadata-only input for future AI primary pre-check (never contains scraping URLs or HTML). */
data class WebFictionPrecheckRequest(
    val contentId: UUID,
    val categoryKey: CategoryKey,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val tags: List<String>,
)

data class WebFictionPrecheckOutcome(
    val status: AiPrecheckStatus,
    val summary: String? = null,
)

/**
 * Extension point for future AI primary verification (Duet-D17, D-V41-67).
 * Kept OFF by default until AI verification authority is approved; even when ON,
 * admin review remains mandatory.
 */
interface WebFictionAiPrecheckHook {
    fun precheck(request: WebFictionPrecheckRequest): WebFictionPrecheckOutcome
}

interface WebFictionWorkflowStore {
    fun find(contentId: UUID): WebFictionVerificationWorkflow?

    fun upsert(workflow: WebFictionVerificationWorkflow)
}

interface WebFictionSettings {
    val targetCategories: Set<String>
    val aiPrecheckEnabled: Boolean
}

@Service
class WebFictionRequestCoordinator(
    private val settings: WebFictionSettings,
    private val scrapingGuard: ScrapingGuard,
    private val categoryStore: CategoryStore,
    private val workflowStore: WebFictionWorkflowStore,
    private val aiPrecheckHook: WebFictionAiPrecheckHook,
    private val clock: Clock,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun beforeRegister(draft: ContentDraft) {
        val isWebFiction = isWebFictionCategory(draft.categoryKey)
        scrapingGuard.validateDraft(draft, isWebFiction)
    }

    fun afterRegister(content: Content) {
        if (!isWebFictionCategory(content.categoryKey)) return
        val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
        val workflow = createInitialWorkflow(content, now)
        workflowStore.upsert(workflow)
    }

    fun beforeUpdate(
        current: Content,
        change: ContentChange,
    ) {
        val targetCategory = change.categoryKey ?: current.categoryKey
        val isWebFiction = isWebFictionCategory(targetCategory)
        scrapingGuard.validateChange(change, isWebFiction)
    }

    fun afterUpdate(content: Content) {
        if (!isWebFictionCategory(content.categoryKey)) return
        if (workflowStore.find(content.id) == null) {
            val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
            workflowStore.upsert(createInitialWorkflow(content, now))
        }
    }

    fun afterReviewDecision(
        decided: Content,
        reviewer: PrincipalRef,
    ) {
        val existing = workflowStore.find(decided.id)
        val workflow =
            existing
                ?: if (isWebFictionCategory(decided.categoryKey)) {
                    WebFictionVerificationWorkflow.adminOnly(decided.id, decided.createdAt)
                } else {
                    null
                }
        if (workflow != null) {
            workflowStore.upsert(workflow.completeAdminDecision(decided.reviewStatus, reviewer, decided.updatedAt))
        }
    }

    fun isWebFictionCategory(key: CategoryKey): Boolean {
        if (key.value in settings.targetCategories) return true
        return categoryStore.lineage(key).any { ancestor -> ancestor.value in settings.targetCategories }
    }

    private fun createInitialWorkflow(
        content: Content,
        now: java.time.Instant,
    ): WebFictionVerificationWorkflow {
        if (!settings.aiPrecheckEnabled) {
            return WebFictionVerificationWorkflow.adminOnly(content.id, now)
        }
        val outcome = invokeAiPrecheck(content)
        return WebFictionVerificationWorkflow.afterAiPrecheck(
            contentId = content.id,
            status = outcome.status,
            summary = outcome.summary,
            now = now,
        )
    }

    private fun invokeAiPrecheck(content: Content): WebFictionPrecheckOutcome {
        val request =
            WebFictionPrecheckRequest(
                contentId = content.id,
                categoryKey = content.categoryKey,
                title = content.title,
                originalTitle = content.originalTitle,
                description = content.description,
                tags = content.tags,
            )
        return runCatching { aiPrecheckHook.precheck(request) }
            .onFailure { failure ->
                logger.warn(
                    "Web-fiction AI pre-check failed contentId={} reason={}",
                    content.id,
                    failure.javaClass.simpleName,
                )
            }.getOrElse {
                WebFictionPrecheckOutcome(AiPrecheckStatus.FAILED, "AI_PRECHECK_UNAVAILABLE")
            }
    }
}
