package com.github.teamjegl.content.preference.adapter

import com.github.teamjegl.content.preference.application.PreferenceStore
import com.github.teamjegl.content.preference.domain.ContentLike
import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.preference.domain.LikeState
import com.github.teamjegl.content.preference.domain.ReviewVisibility
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcPreferenceStore(
    private val db: JdbcClient,
) : PreferenceStore {
    override fun insertLike(like: ContentLike): Boolean =
        db
            .sql(
                """
                INSERT INTO content_like (like_id, content_id, user_id, active, version, changed_at)
                VALUES (:likeId, :contentId, :userId, :active, :version, :changedAt)
                ON CONFLICT (content_id, user_id) DO NOTHING
                """.trimIndent(),
            ).bindLike(like)
            .update() == 1

    override fun lockLike(
        contentId: UUID,
        userId: UUID,
    ): ContentLike? =
        db
            .sql("SELECT $LIKE_COLUMNS FROM content_like WHERE content_id = ? AND user_id = ? FOR UPDATE")
            .param(contentId)
            .param(userId)
            .query { row, _ -> like(row) }
            .optional()
            .orElse(null)

    override fun updateLike(like: ContentLike) {
        val updated =
            db
                .sql(
                    """
                    UPDATE content_like SET active = :active, version = :version, changed_at = :changedAt
                    WHERE like_id = :likeId AND content_id = :contentId AND user_id = :userId
                    """.trimIndent(),
                ).bindLike(like)
                .update()
        check(updated == 1) { "Like ${like.likeId} was not updated" }
    }

    override fun likeState(
        contentId: UUID,
        userId: UUID,
        ownOnly: Boolean,
    ): LikeState =
        db
            .sql(
                """
                SELECT count(*) AS total, coalesce(bool_or(user_id = :userId), false) AS liked
                FROM content_like WHERE content_id = :contentId AND active AND (NOT :ownOnly OR user_id = :userId)
                """.trimIndent(),
            ).param("contentId", contentId)
            .param("userId", userId)
            .param("ownOnly", ownOnly)
            .query { row, _ -> LikeState(contentId, row.getBoolean("liked"), row.getLong("total")) }
            .single()

    override fun insertReview(review: ContentReview): Boolean =
        db
            .sql(
                """
                INSERT INTO content_user_review
                    (id, content_id, author_id, body, visibility, version, created_at, updated_at, deleted_at)
                VALUES (:id, :contentId, :authorId, :body, :visibility, :version, :createdAt, :updatedAt, :deletedAt)
                ON CONFLICT (content_id, author_id) WHERE deleted_at IS NULL DO NOTHING
                """.trimIndent(),
            ).bindReview(review)
            .update() == 1

    override fun findReview(reviewId: UUID): ContentReview? = selectReview("", reviewId)

    override fun lockReview(reviewId: UUID): ContentReview? = selectReview(" FOR UPDATE", reviewId)

    private fun selectReview(
        lock: String,
        reviewId: UUID,
    ): ContentReview? =
        db
            .sql("SELECT $REVIEW_COLUMNS FROM content_user_review WHERE id = ?$lock")
            .param(reviewId)
            .query { row, _ -> review(row) }
            .optional()
            .orElse(null)

    override fun updateReview(review: ContentReview) {
        val updated =
            db
                .sql(
                    """
                    UPDATE content_user_review
                    SET body = :body, visibility = :visibility, version = :version,
                        updated_at = :updatedAt, deleted_at = :deletedAt
                    WHERE id = :id AND content_id = :contentId AND author_id = :authorId
                    """.trimIndent(),
                ).bindReview(review)
                .update()
        check(updated == 1) { "Review ${review.reviewId} was not updated" }
    }

    override fun reviews(
        contentId: UUID,
        page: PageRequest,
        viewerId: UUID,
        ownOnly: Boolean,
    ): Page<ContentReview> {
        val filter =
            """
            content_id = :contentId AND deleted_at IS NULL
            AND (author_id = :viewerId OR (NOT :ownOnly AND visibility = 'PUBLIC'))
            """.trimIndent()
        val total =
            db
                .sql("SELECT count(*) FROM content_user_review WHERE $filter")
                .param("contentId", contentId)
                .param("viewerId", viewerId)
                .param("ownOnly", ownOnly)
                .query(Long::class.java)
                .single()
        val items =
            db
                .sql(
                    """
                    SELECT $REVIEW_COLUMNS FROM content_user_review
                    WHERE $filter
                    ORDER BY created_at DESC, id DESC
                    LIMIT :limit OFFSET :offset
                    """.trimIndent(),
                ).param("contentId", contentId)
                .param("viewerId", viewerId)
                .param("ownOnly", ownOnly)
                .param("limit", page.size)
                .param("offset", page.offset)
                .query { row, _ -> review(row) }
                .list()
        return Page(items, page, total)
    }

    private fun JdbcClient.StatementSpec.bindLike(like: ContentLike) =
        param("likeId", like.likeId)
            .param("contentId", like.contentId)
            .param("userId", like.userId)
            .param("active", like.active)
            .param("version", like.version)
            .param("changedAt", like.changedAt.utc())

    private fun JdbcClient.StatementSpec.bindReview(review: ContentReview) =
        param("id", review.reviewId)
            .param("contentId", review.contentId)
            .param("authorId", review.authorId)
            .param("body", review.body)
            .param("visibility", review.visibility.name)
            .param("version", review.version)
            .param("createdAt", review.createdAt.utc())
            .param("updatedAt", review.updatedAt.utc())
            .param("deletedAt", review.deletedAt?.utc(), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)

    private fun like(row: ResultSet) =
        ContentLike(
            likeId = row.getObject("like_id", UUID::class.java),
            contentId = row.getObject("content_id", UUID::class.java),
            userId = row.getObject("user_id", UUID::class.java),
            active = row.getBoolean("active"),
            version = row.getInt("version"),
            changedAt = row.instant("changed_at")!!,
        )

    private fun review(row: ResultSet) =
        ContentReview(
            reviewId = row.getObject("id", UUID::class.java),
            contentId = row.getObject("content_id", UUID::class.java),
            authorId = row.getObject("author_id", UUID::class.java),
            body = row.getString("body"),
            visibility = ReviewVisibility.valueOf(row.getString("visibility")),
            version = row.getInt("version"),
            createdAt = row.instant("created_at")!!,
            updatedAt = row.instant("updated_at")!!,
            deletedAt = row.instant("deleted_at"),
        )

    private companion object {
        const val LIKE_COLUMNS = "like_id, content_id, user_id, active, version, changed_at"
        const val REVIEW_COLUMNS =
            "id, content_id, author_id, body, visibility, version, created_at, updated_at, deleted_at"
    }
}

private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

private fun Instant.utc() = atOffset(ZoneOffset.UTC)
