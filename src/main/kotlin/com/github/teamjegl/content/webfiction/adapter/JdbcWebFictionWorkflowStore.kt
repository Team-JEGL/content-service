package com.github.teamjegl.content.webfiction.adapter

import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.webfiction.application.WebFictionWorkflowStore
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.VerificationMode
import com.github.teamjegl.content.webfiction.domain.VerificationStage
import com.github.teamjegl.content.webfiction.domain.VerificationWorkflowType
import com.github.teamjegl.content.webfiction.domain.WebFictionVerificationWorkflow
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcWebFictionWorkflowStore(
    private val db: JdbcClient,
) : WebFictionWorkflowStore {
    override fun find(contentId: UUID): WebFictionVerificationWorkflow? =
        db
            .sql(
                """
                SELECT content_id, workflow_type, verification_mode, stage, ai_precheck_status,
                    ai_precheck_summary, ai_prechecked_at, decided_by_type, decided_by_id, decided_at,
                    created_at, updated_at
                FROM content_verification_workflow
                WHERE content_id = :contentId
                """.trimIndent(),
            ).param("contentId", contentId)
            .query { row, _ -> map(row) }
            .optional()
            .orElse(null)

    override fun upsert(workflow: WebFictionVerificationWorkflow) {
        db
            .sql(
                """
                INSERT INTO content_verification_workflow (
                    content_id, workflow_type, verification_mode, stage, ai_precheck_status,
                    ai_precheck_summary, ai_prechecked_at, decided_by_type, decided_by_id, decided_at,
                    created_at, updated_at
                )
                VALUES (
                    :contentId, :workflowType, :verificationMode, :stage, :aiPrecheckStatus,
                    :aiPrecheckSummary, :aiPrecheckedAt, :decidedByType, :decidedById, :decidedAt,
                    :createdAt, :updatedAt
                )
                ON CONFLICT (content_id) DO UPDATE SET
                    verification_mode = EXCLUDED.verification_mode,
                    stage = EXCLUDED.stage,
                    ai_precheck_status = EXCLUDED.ai_precheck_status,
                    ai_precheck_summary = EXCLUDED.ai_precheck_summary,
                    ai_prechecked_at = EXCLUDED.ai_prechecked_at,
                    decided_by_type = EXCLUDED.decided_by_type,
                    decided_by_id = EXCLUDED.decided_by_id,
                    decided_at = EXCLUDED.decided_at,
                    updated_at = EXCLUDED.updated_at
                """.trimIndent(),
            ).param("contentId", workflow.contentId)
            .param("workflowType", workflow.workflowType.name)
            .param("verificationMode", workflow.verificationMode.name)
            .param("stage", workflow.stage.name)
            .param("aiPrecheckStatus", workflow.aiPrecheckStatus.name)
            .param("aiPrecheckSummary", workflow.aiPrecheckSummary)
            .param("aiPrecheckedAt", workflow.aiPrecheckedAt?.atOffset(ZoneOffset.UTC))
            .param("decidedByType", workflow.decidedBy?.type?.name)
            .param("decidedById", workflow.decidedBy?.id)
            .param("decidedAt", workflow.decidedAt?.atOffset(ZoneOffset.UTC))
            .param("createdAt", workflow.createdAt.atOffset(ZoneOffset.UTC))
            .param("updatedAt", workflow.updatedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    @Transactional
    override fun recordAiPrecheckIfAwaitingAdmin(
        contentId: UUID,
        status: AiPrecheckStatus,
        summary: String?,
        precheckedAt: Instant,
    ) {
        require(status != AiPrecheckStatus.DISABLED) { "Pre-check status must reflect execution" }
        db
            .sql(
                """
                UPDATE content_verification_workflow
                SET verification_mode = :mode,
                    stage = :stage,
                    ai_precheck_status = :status,
                    ai_precheck_summary = :summary,
                    ai_prechecked_at = :precheckedAt,
                    updated_at = GREATEST(updated_at, :precheckedAt)
                WHERE content_id = :contentId
                  AND stage = 'AWAITING_ADMIN_REVIEW'
                """.trimIndent(),
            ).param("mode", VerificationMode.AI_PRIMARY_THEN_ADMIN.name)
            .param("stage", VerificationStage.AI_PRECHECK_COMPLETED.name)
            .param("status", status.name)
            .param("summary", summary)
            .param("precheckedAt", precheckedAt.atOffset(ZoneOffset.UTC))
            .param("contentId", contentId)
            .update()
    }

    private fun map(row: ResultSet): WebFictionVerificationWorkflow {
        val decidedType = row.getString("decided_by_type")
        val decidedId = row.getObject("decided_by_id", UUID::class.java)
        val decidedBy =
            if (decidedType != null && decidedId != null) {
                PrincipalRef(PrincipalType.valueOf(decidedType), decidedId)
            } else {
                null
            }
        return WebFictionVerificationWorkflow(
            contentId = row.getObject("content_id", UUID::class.java),
            workflowType = VerificationWorkflowType.valueOf(row.getString("workflow_type")),
            verificationMode = VerificationMode.valueOf(row.getString("verification_mode")),
            stage = VerificationStage.valueOf(row.getString("stage")),
            aiPrecheckStatus = AiPrecheckStatus.valueOf(row.getString("ai_precheck_status")),
            aiPrecheckSummary = row.getString("ai_precheck_summary"),
            aiPrecheckedAt = row.getObject("ai_prechecked_at", OffsetDateTime::class.java)?.toInstant(),
            decidedBy = decidedBy,
            decidedAt = row.getObject("decided_at", OffsetDateTime::class.java)?.toInstant(),
            createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            updatedAt = row.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
        )
    }
}
