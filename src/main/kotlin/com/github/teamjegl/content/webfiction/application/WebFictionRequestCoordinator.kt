package com.github.teamjegl.content.webfiction.application

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.category.application.CategoryStore
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.ScrapingGuard
import com.github.teamjegl.content.webfiction.domain.WebFictionVerificationWorkflow
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
    val active: Boolean get() = true

    fun precheck(request: WebFictionPrecheckRequest): WebFictionPrecheckOutcome
}

interface WebFictionWorkflowStore {
    fun find(contentId: UUID): WebFictionVerificationWorkflow?

    fun upsert(workflow: WebFictionVerificationWorkflow)

    fun recordAiPrecheckIfAwaitingAdmin(
        contentId: UUID,
        status: AiPrecheckStatus,
        summary: String?,
        precheckedAt: Instant,
    )
}

interface WebFictionSettings {
    val targetCategories: Set<String>
    val aiPrecheckEnabled: Boolean
    val aiPrecheckTimeoutMs: Long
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
    private val precheckExecutor = Executors.newVirtualThreadPerTaskExecutor()

    @PreDestroy
    fun shutdown() {
        precheckExecutor.shutdownNow()
    }

    fun beforeRegister(draft: ContentDraft) {
        scrapingGuard.validateDraft(draft, isWebFictionCategory(draft.categoryKey))
    }

    fun beforeUpdate(
        current: Content,
        change: ContentChange,
    ) {
        val targetCategory = change.categoryKey ?: current.categoryKey
        scrapingGuard.validateChange(current, change, isWebFictionCategory(targetCategory))
    }

    fun requiresReverificationOnUpdate(
        current: Content,
        change: ContentChange,
    ): Boolean {
        val targetCategory = change.categoryKey
        return targetCategory != null &&
            targetCategory != current.categoryKey &&
            current.reviewStatus == ReviewStatus.APPROVED &&
            isWebFictionCategory(targetCategory)
    }

    /**
     * Persists the initial ADMIN_ONLY / AWAITING_ADMIN_REVIEW workflow inside the write transaction.
     * Returns true when a newly created or reset workflow should trigger post-commit AI pre-check.
     */
    fun recordPendingWorkflow(
        content: Content,
        resetExisting: Boolean,
    ): Boolean {
        val shouldRecord =
            content.reviewStatus == ReviewStatus.PENDING &&
                isWebFictionCategory(content.categoryKey) &&
                (resetExisting || workflowStore.find(content.id) == null)
        if (shouldRecord) {
            val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
            workflowStore.upsert(WebFictionVerificationWorkflow.adminOnly(content.id, now))
        }
        return shouldRecord
    }

    /**
     * Runs AI primary pre-check strictly outside the content write transaction with timeout enforcement.
     * When the flag is enabled without a real hook (or a hook returns DISABLED), falls back cleanly
     * to ADMIN_ONLY / AWAITING_ADMIN_REVIEW instead of failing with 500.
     */
    fun runAiPrecheckIfEnabled(content: Content) {
        if (!isWebFictionCategory(content.categoryKey) || !settings.aiPrecheckEnabled) return
        if (!aiPrecheckHook.active) {
            logger.warn(
                "Web-fiction AI pre-check is enabled without a configured hook; " +
                    "keeping ADMIN_ONLY workflow contentId={}",
                content.id,
            )
            return
        }
        val outcome = invokeAiPrecheckWithTimeout(content)
        if (outcome.status == AiPrecheckStatus.DISABLED) {
            logger.warn(
                "Web-fiction AI pre-check returned DISABLED; keeping ADMIN_ONLY workflow contentId={}",
                content.id,
            )
        } else {
            val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
            workflowStore.recordAiPrecheckIfAwaitingAdmin(
                contentId = content.id,
                status = outcome.status,
                summary = outcome.summary?.take(WebFictionVerificationWorkflow.SUMMARY_MAX),
                precheckedAt = now,
            )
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

    private fun invokeAiPrecheckWithTimeout(content: Content): WebFictionPrecheckOutcome {
        val request =
            WebFictionPrecheckRequest(
                contentId = content.id,
                categoryKey = content.categoryKey,
                title = content.title,
                originalTitle = content.originalTitle,
                description = content.description,
                tags = content.tags,
            )
        val future = precheckExecutor.submit<WebFictionPrecheckOutcome> { aiPrecheckHook.precheck(request) }
        return try {
            future.get(settings.aiPrecheckTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            logger.warn(
                "Web-fiction AI pre-check timed out contentId={} timeoutMs={}",
                content.id,
                settings.aiPrecheckTimeoutMs,
            )
            WebFictionPrecheckOutcome(AiPrecheckStatus.FAILED, TIMEOUT_SUMMARY)
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            logger.warn(
                "Web-fiction AI pre-check failed contentId={} reason={}",
                content.id,
                cause.javaClass.simpleName,
            )
            WebFictionPrecheckOutcome(AiPrecheckStatus.FAILED, UNAVAILABLE_SUMMARY)
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            WebFictionPrecheckOutcome(AiPrecheckStatus.FAILED, INTERRUPTED_SUMMARY)
        }
    }

    private companion object {
        const val TIMEOUT_SUMMARY = "AI_PRECHECK_TIMEOUT"
        const val UNAVAILABLE_SUMMARY = "AI_PRECHECK_UNAVAILABLE"
        const val INTERRUPTED_SUMMARY = "AI_PRECHECK_INTERRUPTED"
    }
}
