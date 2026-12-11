package com.github.teamjegl.content.tag.adapter

import com.github.teamjegl.content.catalog.domain.Viewer
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
internal class JdbcTagStore(
    private val jdbc: JdbcClient,
) {
    fun search(
        query: TagQuery,
        viewer: Viewer,
    ): List<TagUsage> {
        // PostgreSQL text cannot contain NUL, so this prefix cannot match any stored tag.
        if ('\u0000' in query.prefix) return emptyList()
        return jdbc
            .sql(
                """
                SELECT entry.tag COLLATE "C" AS tag, COUNT(DISTINCT c.id) AS usage_count
                FROM content c
                CROSS JOIN LATERAL unnest(c.tags) AS entry(tag)
                WHERE (
                    :reviewer
                    OR (c.registered_by_type = :principalType AND c.registered_by_id = :principalId)
                    OR (c.review_status = 'APPROVED' AND c.visibility = 'PUBLIC')
                )
                AND starts_with(entry.tag COLLATE "C", :prefix)
                GROUP BY 1
                ORDER BY usage_count DESC, tag ASC
                LIMIT :limit
                """.trimIndent(),
            ).param("reviewer", viewer.reviewer)
            .param("principalType", viewer.principal.type.name)
            .param("principalId", viewer.principal.id)
            .param("prefix", query.prefix)
            .param("limit", query.limit)
            .query { row, _ -> TagUsage(row.getString("tag"), row.getLong("usage_count")) }
            .list()
    }
}
