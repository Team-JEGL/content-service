package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.adapter.JdbcContentStore.Companion.COLUMNS
import com.github.teamjegl.content.catalog.application.ContentSearch
import com.github.teamjegl.content.catalog.application.ContentSearchStore
import com.github.teamjegl.content.catalog.application.ContentSort
import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class JdbcContentSearchStore(
    private val db: JdbcClient,
    private val contentStore: JdbcContentStore,
) : ContentSearchStore {
    override fun findAll(ids: Set<UUID>): List<Content> =
        db
            .sql("SELECT $COLUMNS FROM content WHERE id IN (:ids)")
            .param("ids", ids)
            .query { row, _ -> contentStore.map(row) }
            .list()

    override fun findByExternalId(externalId: ExternalId): Content? =
        db
            .sql(
                """
                SELECT $COLUMNS FROM content
                WHERE id = (SELECT content_id FROM content_external_id WHERE provider = :provider AND external_id = :id)
                """.trimIndent(),
            ).param("provider", externalId.provider)
            .param("id", externalId.id)
            .query { row, _ -> contentStore.map(row) }
            .optional()
            .orElse(null)

    override fun children(
        parentId: UUID,
        page: PageRequest,
        viewer: Viewer,
    ): Page<Content> {
        val filter = ContentSearch(null, null, null, parentId, false, page, null)
        return query(filter, viewer, includeAll = viewer.reviewer)
    }

    override fun search(
        filter: ContentSearch,
        viewer: Viewer,
    ): Page<Content> = query(filter, viewer, includeAll = false)

    private fun query(
        filter: ContentSearch,
        viewer: Viewer,
        includeAll: Boolean,
    ): Page<Content> {
        val params =
            mutableMapOf<String, Any>(
                "registrantType" to viewer.principal.type.name,
                "registrantId" to viewer.principal.id,
            )
        val owned = "(registered_by_type = :registrantType AND registered_by_id = :registrantId)"
        val visibility =
            when {
                includeAll -> "TRUE"
                filter.mine -> owned
                else -> "($owned OR (review_status = 'APPROVED' AND visibility = 'PUBLIC'))"
            }
        val conditions = mutableListOf(visibility)
        filter.query?.let {
            params["query"] = it
            conditions += "$MATCH_POSITION > 0"
        }
        filter.tag?.let {
            params["tag"] = it
            conditions += "tags @> ARRAY[CAST(:tag AS text)]"
        }
        filter.parentId?.let {
            params["parent"] = it
            conditions += "parent_id = :parent"
        }
        val categories =
            filter.category
                ?.let {
                    params["category"] = it.value
                    conditions += "category_key IN (SELECT category_key FROM category_tree)"
                    CATEGORY_TREE
                }.orEmpty()
        val where = conditions.joinToString(" AND ")
        val total =
            db
                .sql("$categories SELECT count(*) FROM content WHERE $where")
                .params(params)
                .query(Long::class.java)
                .single()
        val items =
            db
                .sql(
                    "$categories SELECT $COLUMNS FROM content WHERE $where " +
                        "ORDER BY ${searchOrder(filter)}, id ASC LIMIT :limit OFFSET :offset",
                ).params(params)
                .param("limit", filter.page.size)
                .param("offset", filter.page.offset)
                .query { row, _ -> contentStore.map(row) }
                .list()
        return Page(items, filter.page, total)
    }

    private fun searchOrder(filter: ContentSearch): String {
        val sort = filter.sort
        if (sort == null) return if (filter.query == null) "created_at DESC" else RELEVANCE
        val column =
            when (sort.field) {
                ContentSort.Field.TITLE -> "title"
                ContentSort.Field.RELEASE_DATE -> "release_date"
                ContentSort.Field.CREATED_AT -> "created_at"
            }
        return "$column ${if (sort.ascending) "ASC" else "DESC"} NULLS LAST"
    }

    private companion object {
        const val CATEGORY_TREE = """
            WITH RECURSIVE category_tree AS (
                SELECT category_key FROM category WHERE category_key = :category
                UNION
                SELECT c.category_key FROM category c JOIN category_tree t ON c.parent_key = t.category_key
            )
        """
        const val TITLE_POSITION = "strpos(lower(title), lower(:query))"
        const val ORIGINAL_POSITION = "strpos(lower(original_title), lower(:query))"
        const val MATCH_POSITION = "greatest($TITLE_POSITION, $ORIGINAL_POSITION)"
        const val RELEVANCE = """
            CASE
                WHEN lower(title) = lower(:query) OR lower(original_title) = lower(:query) THEN 0
                WHEN $TITLE_POSITION = 1 OR $ORIGINAL_POSITION = 1 THEN 1
                ELSE 2
            END, created_at DESC
        """
    }
}
