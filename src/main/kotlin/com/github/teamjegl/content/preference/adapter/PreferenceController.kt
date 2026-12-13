package com.github.teamjegl.content.preference.adapter

import com.github.teamjegl.content.catalog.adapter.ContentRequests
import com.github.teamjegl.content.catalog.adapter.OffsetPageMetadata
import com.github.teamjegl.content.catalog.adapter.pageInteger
import com.github.teamjegl.content.catalog.application.ETags
import com.github.teamjegl.content.catalog.application.WriteContext
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.preference.application.PreferenceService
import com.github.teamjegl.content.preference.domain.ContentReview
import com.github.teamjegl.content.preference.domain.LikeState
import com.github.teamjegl.content.preference.domain.ReviewText
import com.github.teamjegl.content.preference.domain.ReviewVisibility
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.isUuid7
import com.github.teamjegl.content.shared.web.REVIEW_MANAGE
import com.github.teamjegl.content.shared.web.hasMfa
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.net.URI
import java.util.UUID

/** E4-01 likes and reviews of one content item. Only user tokens reach these handlers (ContentSecurity). */
@RestController
@RequestMapping("/api/v1/contents/{contentId}", produces = [MediaType.APPLICATION_JSON_VALUE])
class PreferenceController(
    private val preferences: PreferenceService,
) {
    @GetMapping("/like")
    fun likeState(
        @PathVariable contentId: String,
        authentication: JwtAuthenticationToken,
    ): LikeResponse = LikeResponse.of(preferences.likeState(contentPath(contentId), viewer(authentication)))

    /** Idempotent: liking an already liked item returns the same state and produces no event. */
    @PutMapping("/like")
    fun like(
        @PathVariable contentId: String,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): LikeResponse = LikeResponse.of(preferences.like(contentPath(contentId), context(authentication, traceparent)))

    /** Idempotent: removing an absent like returns the same state and produces no event. */
    @DeleteMapping("/like")
    fun unlike(
        @PathVariable contentId: String,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): LikeResponse = LikeResponse.of(preferences.unlike(contentPath(contentId), context(authentication, traceparent)))

    @GetMapping("/reviews")
    fun reviews(
        @PathVariable contentId: String,
        @RequestParam(required = false) page: String?,
        @RequestParam(required = false) size: String?,
        authentication: JwtAuthenticationToken,
    ): ReviewPage {
        val request =
            PageRequest(
                pageInteger(page, "page", 0, 0..Int.MAX_VALUE),
                pageInteger(size, "size", PageRequest.DEFAULT_PAGE_SIZE, 1..PageRequest.MAX_PAGE_SIZE),
            )
        val result = preferences.reviews(contentPath(contentId), request, viewer(authentication))
        return ReviewPage(
            result.items.map(ReviewResponse::of),
            OffsetPageMetadata(result.request.number, result.request.size, result.totalElements, result.totalPages),
        )
    }

    @PostMapping("/reviews", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun writeReview(
        @PathVariable contentId: String,
        @RequestBody body: JsonNode,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ReviewResponse> {
        val id = contentPath(contentId)
        val request = ReviewRequests.read(body, requireBody = true)
        val review =
            preferences.writeReview(
                id,
                checkNotNull(request.body),
                request.visibility ?: ReviewVisibility.PUBLIC,
                context(authentication, traceparent),
            )
        return ResponseEntity
            .created(URI.create("/api/v1/contents/$id/reviews/${review.reviewId}"))
            .eTag(ETags.of(review.version))
            .body(ReviewResponse.of(review))
    }

    @GetMapping("/reviews/{reviewId}")
    fun review(
        @PathVariable contentId: String,
        @PathVariable reviewId: String,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ReviewResponse> {
        val content = contentPath(contentId)
        return ok(preferences.review(content, reviewPath(reviewId), viewer(authentication)))
    }

    @PatchMapping("/reviews/{reviewId}", consumes = [MERGE_PATCH])
    fun editReview(
        @PathVariable contentId: String,
        @PathVariable reviewId: String,
        @RequestBody body: JsonNode,
        @RequestHeader(HttpHeaders.IF_MATCH, required = false) ifMatch: String?,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ReviewResponse> {
        val content = contentPath(contentId)
        val review = reviewPath(reviewId)
        val request = ReviewRequests.read(body, requireBody = false)
        val edited =
            preferences.editReview(
                content,
                review,
                request.body,
                request.visibility,
                ifMatch,
                context(authentication, traceparent),
            )
        return ok(edited)
    }

    @DeleteMapping("/reviews/{reviewId}")
    fun deleteReview(
        @PathVariable contentId: String,
        @PathVariable reviewId: String,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<Void> {
        val content = contentPath(contentId)
        preferences.deleteReview(content, reviewPath(reviewId), context(authentication, traceparent))
        return ResponseEntity.noContent().build()
    }

    private fun ok(review: ContentReview) =
        ResponseEntity
            .ok()
            .eTag(ETags.of(review.version))
            .body(ReviewResponse.of(review))

    private fun contentPath(raw: String): UUID = ContentRequests.pathId(raw)

    private fun reviewPath(raw: String): UUID {
        if (!isUuid7(raw)) throw ResourceNotFound(PreferenceService.REVIEW_NOT_FOUND)
        return UUID.fromString(raw)
    }

    private fun context(
        authentication: JwtAuthenticationToken,
        traceparent: String?,
    ) = WriteContext(viewer(authentication), traceparent?.takeIf(TRACEPARENT::matches))

    private fun viewer(authentication: JwtAuthenticationToken): Viewer {
        val reviewer =
            authentication.authorities.any { it.authority == "SCOPE_$REVIEW_MANAGE" } && hasMfa(authentication.token)
        return Viewer(PrincipalRef(PrincipalType.USER, UUID.fromString(authentication.token.subject)), reviewer)
    }

    private companion object {
        const val MERGE_PATCH = "application/merge-patch+json"
        val TRACEPARENT = Regex("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$")
    }
}

internal data class ReviewRequest(
    val body: String?,
    val visibility: ReviewVisibility?,
)

/** Strict reader of review create and patch documents. */
internal object ReviewRequests {
    private val fields = setOf("body", "visibility")

    fun read(
        document: JsonNode,
        requireBody: Boolean,
    ): ReviewRequest {
        val errors = ContentRequests.Errors()
        errors.document(document, requireMembers = !requireBody, allowed = fields)
        val node = document.takeIf { it.isObject }?.get("body")
        val text =
            when {
                !document.isObject -> null
                node == null -> if (requireBody) errors.fail("/body", "REQUIRED") else null
                !node.isString -> errors.fail("/body", "TYPE")
                else -> node.stringValue().also { checkText(it, errors) }
            }
        val visibilityNode = document.takeIf { it.isObject }?.get("visibility")
        val visibility =
            when {
                visibilityNode == null -> {
                    null
                }

                !visibilityNode.isString -> {
                    errors.fail("/visibility", "TYPE")
                }

                else -> {
                    ReviewVisibility.entries.firstOrNull { it.name == visibilityNode.stringValue() }
                        ?: errors.fail("/visibility", "ENUM")
                }
            }
        errors.throwIfAny()
        return ReviewRequest(text, visibility)
    }

    private fun checkText(
        value: String,
        errors: ContentRequests.Errors,
    ) {
        ReviewText.violation(value)?.let { errors.fail("/body", it) }
    }
}

data class LikeResponse(
    val contentId: String,
    val liked: Boolean,
    val likeCount: Long,
) {
    companion object {
        fun of(state: LikeState) = LikeResponse(state.contentId.toString(), state.liked, state.likeCount)
    }
}

data class ReviewResponse(
    val reviewId: String,
    val contentId: String,
    val author: Map<String, String>,
    val body: String,
    val visibility: ReviewVisibility,
    val version: Int,
    val createdAt: String,
    val updatedAt: String,
) {
    companion object {
        fun of(review: ContentReview) =
            ReviewResponse(
                reviewId = review.reviewId.toString(),
                contentId = review.contentId.toString(),
                author = linkedMapOf("type" to PrincipalType.USER.name, "id" to review.authorId.toString()),
                body = review.body,
                visibility = review.visibility,
                version = review.version,
                createdAt = review.createdAt.toString(),
                updatedAt = review.updatedAt.toString(),
            )
    }
}

data class ReviewPage(
    val items: List<ReviewResponse>,
    val page: OffsetPageMetadata,
)
