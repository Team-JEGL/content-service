package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.application.ContentStore
import com.github.teamjegl.content.catalog.application.ContentWriteKey
import com.github.teamjegl.content.catalog.application.ContentWriteOperation
import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.SqlArrayValue
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcContentStore(
    private val db: JdbcClient,
    private val mapper: JsonMapper,
) : ContentStore {
    private val externalIds = JdbcExternalIds(db, mapper)

    override fun find(id: UUID): Content? = select("SELECT $COLUMNS FROM content WHERE id = ?", id)

    override fun lock(
        id: UUID,
        shared: Boolean,
    ): Content? {
        // Preference writes need stable visibility, but may proceed concurrently with one another.
        if (shared) return select("SELECT $COLUMNS FROM content WHERE id = ? FOR SHARE", id)
        val locked =
            db
                .sql("SELECT id FROM content WHERE id = ? FOR NO KEY UPDATE")
                .param(id)
                .query(UUID::class.java)
                .optional()
        // A fresh statement sees identifiers committed by the previous holder of this row lock.
        return locked.map(::find).orElse(null)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun reviewQueue(
        status: ReviewStatus,
        request: PageRequest,
    ): Page<Content> {
        val total =
            db
                .sql("SELECT count(*) FROM content WHERE review_status = :status")
                .param("status", status.name)
                .query(Long::class.java)
                .single()
        val items =
            db
                .sql(
                    """
                    SELECT $COLUMNS FROM content WHERE review_status = :status
                    ORDER BY created_at ASC, id ASC
                    LIMIT :limit OFFSET :offset
                    """.trimIndent(),
                ).param("status", status.name)
                .param("limit", request.size)
                .param("offset", request.offset)
                .query { row, _ -> map(row) }
                .list()
        return Page(items, request, total)
    }

    private fun select(
        sql: String,
        id: UUID,
    ): Content? =
        db
            .sql(sql)
            .param(id)
            .query { row, _ -> map(row) }
            .optional()
            .orElse(null)

    override fun categoryActive(key: CategoryKey): Boolean? =
        db
            .sql("SELECT active FROM category WHERE category_key = ? FOR SHARE")
            .param(key.value)
            .query(Boolean::class.java)
            .optional()
            .orElse(null)

    override fun lineageReaches(
        id: UUID,
        target: UUID,
    ): Boolean =
        db
            .sql(
                """
                WITH RECURSIVE lineage (id, parent_id) AS (
                    SELECT id, parent_id FROM content WHERE id = :id
                    UNION
                    SELECT c.id, c.parent_id FROM content c JOIN lineage l ON c.id = l.parent_id
                    WHERE l.id <> :target
                )
                SELECT EXISTS (SELECT 1 FROM lineage WHERE id = :target)
                """.trimIndent(),
            ).param("id", id)
            .param("target", target)
            .query(Boolean::class.java)
            .single()

    override fun insert(content: Content) {
        db
            .sql(
                """
                INSERT INTO content (id, category_key, title, original_title, description, parent_id, release_date,
                    attributes, visibility, review_status, registered_by_type, registered_by_id, version,
                    created_at, updated_at, tags)
                VALUES (:id, :category, :title, :originalTitle, :description, :parent, :releaseDate,
                    CAST(:attributes AS jsonb), :visibility, :reviewStatus, :registrantType, :registrantId, :version,
                    :createdAt, :updatedAt, :tags)
                """.trimIndent(),
            ).bind(content)
            .update()
        if (content.externalIds.isNotEmpty()) externalIds.replace(content, emptyList())
    }

    override fun update(
        content: Content,
        previousExternalIds: List<ExternalId>,
    ) {
        val changed =
            db
                .sql(
                    """
                    UPDATE content SET category_key = :category, title = :title, original_title = :originalTitle,
                        description = :description, parent_id = :parent, release_date = :releaseDate,
                        attributes = CAST(:attributes AS jsonb), visibility = :visibility,
                        review_status = :reviewStatus, version = :version, updated_at = :updatedAt, tags = :tags
                    WHERE id = :id AND version = :version - 1
                    """.trimIndent(),
                ).bind(content)
                .update()
        check(changed == 1) { "Content row was not updated" }
        if (previousExternalIds != content.externalIds) externalIds.replace(content, previousExternalIds)
    }

    override fun lockHierarchy() {
        db
            .sql("SELECT pg_advisory_xact_lock(?)")
            .param(HIERARCHY_LOCK)
            .query { _, _ -> }
            .list()
    }

    override fun claimKey(key: ContentWriteKey): ContentWriteKey? {
        val inserted =
            db
                .sql(
                    """
                    INSERT INTO ${key.table} (principal_id, idempotency_key, request_hash, content_id,
                        created_at)
                    VALUES (:principal, :key, :hash, :content, clock_timestamp())
                    ON CONFLICT (principal_id, idempotency_key) DO NOTHING
                    """.trimIndent(),
                ).param("principal", key.principal)
                .param("key", key.key)
                .param("hash", key.requestHash)
                .param("content", key.contentId)
                .update()
        if (inserted == 1) return null
        return db
            .sql(
                """
                SELECT request_hash, content_id FROM ${key.table}
                WHERE principal_id = :principal AND idempotency_key = :key
                """.trimIndent(),
            ).param("principal", key.principal)
            .param("key", key.key)
            .query { row, _ ->
                key.copy(
                    requestHash = row.getString("request_hash"),
                    contentId = row.getObject("content_id", UUID::class.java),
                )
            }.single()
    }

    override fun recordResult(
        key: ContentWriteKey,
        content: Content,
    ) {
        val recorded =
            db
                .sql(
                    """
                    UPDATE ${key.table} k SET ${key.snapshot} = to_jsonb(content) ||
                        jsonb_build_object('external_ids', $EXTERNAL_IDS)
                    FROM content
                    WHERE content.id = :content AND k.principal_id = :principal AND k.idempotency_key = :key
                      AND k.content_id = content.id
                    """.trimIndent(),
                ).param("content", content.id)
                .param("principal", key.principal)
                .param("key", key.key)
                .update()
        check(recorded == 1) { "Content write result was not recorded" }
    }

    override fun result(key: ContentWriteKey): Content? =
        db
            .sql(
                """
                SELECT r.*, k.${key.snapshot}->'external_ids' AS external_ids,
                    :externalImported AS external_imported
                FROM ${key.table} k
                CROSS JOIN LATERAL jsonb_populate_record(NULL::content, k.${key.snapshot}) r
                WHERE k.principal_id = :principal AND k.idempotency_key = :key AND k.${key.snapshot} IS NOT NULL
                """.trimIndent(),
            ).param("principal", key.principal)
            .param("key", key.key)
            .param("externalImported", key.operation == ContentWriteOperation.EXTERNAL_IMPORT)
            .query { row, _ -> map(row) }
            .optional()
            .orElse(null)

    private val ContentWriteKey.table: String
        get() =
            when (operation) {
                ContentWriteOperation.REGISTER -> "content_registration_key"
                ContentWriteOperation.REVIEW -> "content_review_key"
                ContentWriteOperation.EXTERNAL_IMPORT -> "content_external_import_key"
            }

    private val ContentWriteKey.snapshot: String
        get() =
            when (operation) {
                ContentWriteOperation.REGISTER -> "registered"
                ContentWriteOperation.REVIEW -> "decided"
                ContentWriteOperation.EXTERNAL_IMPORT -> "imported"
            }

    @Suppress("SpreadOperator")
    private fun JdbcClient.StatementSpec.bind(content: Content) =
        param("id", content.id)
            .param("category", content.categoryKey.value)
            .param("title", content.title)
            .param("originalTitle", content.originalTitle)
            .param("description", content.description)
            .param("parent", content.parentId)
            .param("releaseDate", content.releaseDate)
            .param("attributes", mapper.writeValueAsString(content.attributes.values))
            .param("visibility", content.visibility.name)
            .param("reviewStatus", content.reviewStatus.name)
            .param("registrantType", content.registeredBy.type.name)
            .param("registrantId", content.registeredBy.id)
            .param("version", content.version)
            .param("createdAt", content.createdAt.atOffset(ZoneOffset.UTC))
            .param("updatedAt", content.updatedAt.atOffset(ZoneOffset.UTC))
            .param("tags", SqlArrayValue("text", *content.tags.toTypedArray()))

    internal fun map(row: ResultSet) =
        Content(
            id = row.getObject("id", UUID::class.java),
            categoryKey = CategoryKey(row.getString("category_key")),
            title = row.getString("title"),
            originalTitle = row.getString("original_title"),
            description = row.getString("description"),
            parentId = row.getObject("parent_id", UUID::class.java),
            releaseDate = row.getObject("release_date", LocalDate::class.java),
            attributes = ContentAttributes(attributes(mapper.readTree(row.getString("attributes")))),
            visibility = Visibility.valueOf(row.getString("visibility")),
            reviewStatus = ReviewStatus.valueOf(row.getString("review_status")),
            registeredBy =
                PrincipalRef(
                    PrincipalType.valueOf(row.getString("registered_by_type")),
                    row.getObject("registered_by_id", UUID::class.java),
                ),
            version = row.getInt("version"),
            createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            updatedAt = row.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
            tags = (row.getArray("tags")?.array as? Array<*>)?.map { it as String }.orEmpty(),
            externalIds =
                row
                    .getString("external_ids")
                    ?.let { mapper.readTree(it).iterator().asSequence() }
                    ?.map {
                        ExternalId(it.get("provider").stringValue(), it.get("id").stringValue())
                    }?.toList()
                    .orEmpty(),
            externalImported = row.getBoolean("external_imported"),
        )

    internal companion object {
        private const val EXTERNAL_IDS =
            "(SELECT coalesce(jsonb_agg(jsonb_build_object('provider', e.provider, 'id', e.external_id) " +
                "ORDER BY e.position), '[]'::jsonb) FROM content_external_id e WHERE e.content_id = content.id)"
        private const val EXTERNAL_IMPORTED =
            "EXISTS (SELECT 1 FROM content_external_import_key k WHERE k.content_id = content.id)"
        const val COLUMNS =
            "id, category_key, title, original_title, description, parent_id, release_date, attributes, visibility, " +
                "review_status, registered_by_type, registered_by_id, version, created_at, updated_at, tags, " +
                "$EXTERNAL_IDS AS external_ids, $EXTERNAL_IMPORTED AS external_imported"

        /** Advisory lock id for content parent changes ("contents" in ASCII). */
        private const val HIERARCHY_LOCK = 0x636f6e74656e7473L

        /** Attribute values as domain values: strings, booleans and numbers as BigDecimal. */
        private fun attributes(node: JsonNode): Map<String, Any> =
            node.properties().associate { (name, value) ->
                name to
                    when {
                        value.isString -> value.stringValue()
                        value.isBoolean -> value.booleanValue()
                        value.isNumber -> value.decimalValue()
                        else -> error("Unexpected attribute value type")
                    }
            }
    }
}

private class JdbcExternalIds(
    private val db: JdbcClient,
    private val mapper: JsonMapper,
) {
    fun replace(
        content: Content,
        previous: List<ExternalId>,
    ) {
        val ids = content.externalIds
        if (ids.toSet().size != ids.size) throw ContentConflict(EXTERNAL_ID_EXISTS)
        val encoded = mapper.writeValueAsString(ids)
        // Claim new keys in a consistent order before deleting or updating any existing keys.
        val stored =
            db
                .sql(
                    """
                    INSERT INTO content_external_id (provider, external_id, content_id, position)
                    SELECT item->>'provider', item->>'id', :content, ordinal - 1
                    FROM jsonb_array_elements(CAST(:ids AS jsonb)) WITH ORDINALITY AS input(item, ordinal)
                    WHERE NOT EXISTS (
                        SELECT 1 FROM content_external_id e
                        WHERE e.content_id = :content AND e.provider = item->>'provider' AND e.external_id = item->>'id'
                    )
                    ORDER BY (item->>'provider') COLLATE "C", (item->>'id') COLLATE "C"
                    ON CONFLICT (provider, external_id) DO NOTHING
                    """.trimIndent(),
                ).param("content", content.id)
                .param("ids", encoded)
                .update()
        if (stored != (ids.toSet() - previous.toSet()).size) throw ContentConflict(EXTERNAL_ID_EXISTS)
        if (previous.isNotEmpty()) reconcileExternalIds(content.id, encoded)
    }

    private fun reconcileExternalIds(
        contentId: UUID,
        encoded: String,
    ) {
        db
            .sql(
                """
                UPDATE content_external_id e SET position = ordinal - 1
                FROM jsonb_array_elements(CAST(:ids AS jsonb)) WITH ORDINALITY AS input(item, ordinal)
                WHERE e.content_id = :content AND e.provider = item->>'provider' AND e.external_id = item->>'id'
                  AND e.position <> ordinal - 1
                """.trimIndent(),
            ).param("content", contentId)
            .param("ids", encoded)
            .update()
        db
            .sql(
                """
                DELETE FROM content_external_id e WHERE e.content_id = :content AND NOT EXISTS (
                    SELECT 1 FROM jsonb_array_elements(CAST(:ids AS jsonb)) item
                    WHERE e.provider = item->>'provider' AND e.external_id = item->>'id'
                )
                """.trimIndent(),
            ).param("content", contentId)
            .param("ids", encoded)
            .update()
    }

    private companion object {
        const val EXTERNAL_ID_EXISTS = "CONTENT_EXTERNAL_ID_EXISTS"
    }
}
