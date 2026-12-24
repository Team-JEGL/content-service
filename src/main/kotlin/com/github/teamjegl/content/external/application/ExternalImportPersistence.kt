package com.github.teamjegl.content.external.application

import com.github.teamjegl.content.catalog.application.CatalogEvents
import com.github.teamjegl.content.catalog.application.ContentStore
import com.github.teamjegl.content.catalog.application.ContentWriteKey
import com.github.teamjegl.content.catalog.application.ContentWriteOperation
import com.github.teamjegl.content.catalog.application.Registration
import com.github.teamjegl.content.catalog.application.WriteContext
import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Unprocessable
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.event.ContentOutbox
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class ExternalImportPersistence(
    private val store: ContentStore,
    private val db: JdbcClient,
    private val outbox: ContentOutbox,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun findReplay(
        idempotencyKey: UUID,
        requestHash: String,
        context: WriteContext,
    ): Registration.Replayed? {
        val existing = findKey(context.viewer.principal.id, idempotencyKey)
        if (existing != null && existing.requestHash != requestHash) {
            throw Unprocessable("IDEMPOTENCY_KEY_MISMATCH")
        }
        return existing?.let(store::result)?.let(Registration::Replayed)
    }

    @Transactional
    fun registerApproved(
        draft: ContentDraft,
        idempotencyKey: UUID,
        requestHash: String,
        context: WriteContext,
    ): Registration {
        val registrant = context.viewer.principal
        val claim =
            ContentWriteKey(ContentWriteOperation.EXTERNAL_IMPORT, registrant.id, idempotencyKey, requestHash, newId())
        val previous = store.claimKey(claim)
        if (previous != null) {
            if (previous.requestHash != claim.requestHash) throw Unprocessable("IDEMPOTENCY_KEY_MISMATCH")
            return Registration.Replayed(checkNotNull(store.result(previous)))
        }
        requireUsableCategory(draft.categoryKey)
        val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
        val content = Content.registerApproved(claim.contentId, draft, registrant, now)
        store.insert(content)
        store.recordResult(claim, content)
        outbox.append(CatalogEvents.registered(content, traceparent = context.traceparent))
        return Registration.Created(content)
    }

    private fun requireUsableCategory(key: com.github.teamjegl.content.category.domain.CategoryKey) {
        when (store.categoryActive(key)) {
            null -> throw InvalidInput("/categoryKey", "NOT_FOUND")
            false -> throw InvalidInput("/categoryKey", "INACTIVE")
            true -> Unit
        }
    }

    private fun findKey(
        principal: UUID,
        key: UUID,
    ): ContentWriteKey? =
        db
            .sql(
                """
                SELECT request_hash, content_id FROM content_external_import_key
                WHERE principal_id = :principal AND idempotency_key = :key
                """.trimIndent(),
            ).param("principal", principal)
            .param("key", key)
            .query { row, _ ->
                ContentWriteKey(
                    operation = ContentWriteOperation.EXTERNAL_IMPORT,
                    principal = principal,
                    key = key,
                    requestHash = row.getString("request_hash"),
                    contentId = row.getObject("content_id", UUID::class.java),
                )
            }.optional()
            .orElse(null)
}
