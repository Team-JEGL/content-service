package com.github.teamjegl.content.category.adapter

import com.github.teamjegl.content.category.application.CategoryStore
import com.github.teamjegl.content.category.domain.Category
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.category.domain.LocalizedNames
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcCategoryStore(
    private val db: JdbcClient,
    private val mapper: JsonMapper,
) : CategoryStore {
    override fun find(key: CategoryKey): Category? =
        db
            .sql("SELECT $COLUMNS FROM category WHERE category_key = ?")
            .param(key.value)
            .query { row, _ -> map(row) }
            .optional()
            .orElse(null)

    override fun lineage(key: CategoryKey): List<CategoryKey> =
        db
            .sql(
                """
                WITH RECURSIVE lineage (category_key, parent_key, depth) AS (
                    SELECT category_key, parent_key, 0 FROM category WHERE category_key = :key
                    UNION ALL
                    SELECT c.category_key, c.parent_key, l.depth + 1
                    FROM category c JOIN lineage l ON c.category_key = l.parent_key
                    WHERE l.depth < :maxDepth
                )
                SELECT category_key FROM lineage ORDER BY depth
                """.trimIndent(),
            ).param("key", key.value)
            .param("maxDepth", MAX_DEPTH)
            .query { row, _ -> CategoryKey(row.getString("category_key")) }
            .list()

    override fun page(
        parent: CategoryKey?,
        request: PageRequest,
    ): Page<Category> {
        val filter = if (parent == null) "" else "WHERE parent_key = :parent"
        val total =
            db
                .sql("SELECT count(*) FROM category $filter")
                .apply { if (parent != null) param("parent", parent.value) }
                .query(Long::class.java)
                .single()
        val items =
            db
                .sql("SELECT $COLUMNS FROM category $filter ORDER BY category_key LIMIT :limit OFFSET :offset")
                .apply { if (parent != null) param("parent", parent.value) }
                .param("limit", request.size)
                .param("offset", request.offset)
                .query { row, _ -> map(row) }
                .list()
        return Page(items, request, total)
    }

    override fun insert(category: Category) {
        db
            .sql(
                """
                INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
                VALUES (:id, :key, :parent, CAST(:names AS jsonb), :active, :createdAt, :updatedAt)
                """.trimIndent(),
            ).bind(category)
            .update()
    }

    override fun update(category: Category) {
        val changed =
            db
                .sql(
                    """
                    UPDATE category SET parent_key = :parent, names = CAST(:names AS jsonb), active = :active,
                        updated_at = :updatedAt
                    WHERE id = :id AND category_key = :key
                    """.trimIndent(),
                ).bind(category)
                .update()
        check(changed == 1) { "Category row was not updated" }
    }

    override fun lockHierarchy() {
        db
            .sql("SELECT pg_advisory_xact_lock(?)")
            .param(HIERARCHY_LOCK)
            .query { _, _ -> }
            .list()
    }

    private fun JdbcClient.StatementSpec.bind(category: Category) =
        param("id", category.id)
            .param("key", category.key.value)
            .param("parent", category.parentKey?.value)
            .param("names", mapper.writeValueAsString(category.names.values))
            .param("active", category.active)
            .param("createdAt", category.createdAt.atOffset(ZoneOffset.UTC))
            .param("updatedAt", category.updatedAt.atOffset(ZoneOffset.UTC))

    private fun map(row: ResultSet) =
        Category(
            id = row.getObject("id", UUID::class.java),
            key = CategoryKey(row.getString("category_key")),
            parentKey = row.getString("parent_key")?.let(::CategoryKey),
            names = LocalizedNames(mapper.readValue(row.getString("names"), namesType)),
            active = row.getBoolean("active"),
            createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            updatedAt = row.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
        )

    private companion object {
        const val COLUMNS = "id, category_key, parent_key, names, active, created_at, updated_at"
        const val MAX_DEPTH = 1000

        /** Advisory lock id for category hierarchy changes ("category" in ASCII). */
        const val HIERARCHY_LOCK = 0x63617465676f7279L
        val namesType = object : TypeReference<Map<String, String>>() {}
    }
}
