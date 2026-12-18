package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.application.ContentService
import com.github.teamjegl.content.catalog.application.ETags
import com.github.teamjegl.content.catalog.application.WriteContext
import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.shared.web.REVIEW_MANAGE
import com.github.teamjegl.content.shared.web.hasMfa
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.net.URI
import java.util.UUID

@RestController
@RequestMapping("/api/v1", produces = [MediaType.APPLICATION_JSON_VALUE])
class ContentController(
    private val contents: ContentService,
) {
    @PostMapping("/contents", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun register(
        @RequestBody body: JsonNode,
        @RequestHeader("Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ContentResponse> {
        val (draft, key) = ContentRequests.create(body, idempotencyKey)
        val registration =
            contents.register(draft, key, ContentRequests.hash(body), context(authentication, traceparent))
        val content = registration.content
        return ResponseEntity
            .created(URI.create("/api/v1/contents/${content.id}"))
            .eTag(ETags.of(content.version))
            .body(ContentResponse.of(content))
    }

    @GetMapping("/contents")
    fun search(
        @RequestParam parameters: Map<String, String>,
        authentication: JwtAuthenticationToken,
    ): ContentPage = ContentPage.of(contents.search(ContentSearchRequests.parse(parameters), viewer(authentication)))

    @GetMapping("/contents/{contentId}")
    fun get(
        @PathVariable contentId: String,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ContentResponse> {
        val content = contents.get(ContentRequests.pathId(contentId), viewer(authentication))
        return ok(content)
    }

    @GetMapping("/contents/{contentId}/children")
    fun children(
        @PathVariable contentId: String,
        @RequestParam parameters: Map<String, String>,
        authentication: JwtAuthenticationToken,
    ): ContentPage {
        val id = ContentRequests.pathId(contentId)
        return ContentPage.of(contents.children(id, ContentSearchRequests.page(parameters), viewer(authentication)))
    }

    @GetMapping("/external-content-ids")
    fun getByExternalId(
        request: HttpServletRequest,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ContentResponse> {
        val query =
            ContentRequests.ExternalIds.query(
                request.getParameterValues("provider"),
                request.getParameterValues("externalId"),
            )
        return ok(contents.getByExternalId(query, viewer(authentication)))
    }

    @PostMapping("/contents/{contentId}/review-decisions", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun review(
        @PathVariable contentId: String,
        @RequestBody body: JsonNode,
        @RequestHeader("Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ContentResponse> {
        val id = ContentRequests.pathId(contentId)
        val (decision, key) = ContentRequests.review(body, idempotencyKey)
        return ok(contents.decideReview(id, decision, key, context(authentication, traceparent)))
    }

    @PatchMapping("/contents/{contentId}", consumes = [MERGE_PATCH])
    fun update(
        @PathVariable contentId: String,
        @RequestBody body: JsonNode,
        @RequestHeader(HttpHeaders.IF_MATCH, required = false) ifMatch: String?,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ContentResponse> {
        val id = ContentRequests.pathId(contentId)
        val change = ContentRequests.patch(body)
        return ok(contents.update(id, change, ifMatch, context(authentication, traceparent)))
    }

    private fun ok(content: Content) =
        ResponseEntity
            .ok()
            .eTag(ETags.of(content.version))
            .body(ContentResponse.of(content))

    private fun context(
        authentication: JwtAuthenticationToken,
        traceparent: String?,
    ) = WriteContext(viewer(authentication), traceparent?.takeIf(TRACEPARENT::matches))

    /** Only user tokens reach these handlers (ContentSecurity), so the subject is the user's UUID v7. */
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

data class ContentResponse(
    val contentId: String,
    val categoryKey: String,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val parentId: String?,
    val tags: List<String>,
    val externalIds: List<ExternalId>,
    val releaseDate: String?,
    val attributes: Map<String, Any>,
    val visibility: String,
    val reviewStatus: String,
    val registeredBy: Map<String, String>,
    val version: Int,
    val createdAt: String,
    val updatedAt: String,
) {
    companion object {
        fun of(content: Content) =
            ContentResponse(
                contentId = content.id.toString(),
                categoryKey = content.categoryKey.value,
                title = content.title,
                originalTitle = content.originalTitle,
                description = content.description,
                parentId = content.parentId?.toString(),
                tags = content.tags,
                externalIds = content.externalIds,
                releaseDate = content.releaseDate?.toString(),
                attributes = content.attributes.values,
                visibility = content.visibility.name,
                reviewStatus = content.reviewStatus.name,
                registeredBy =
                    linkedMapOf(
                        "type" to content.registeredBy.type.name,
                        "id" to content.registeredBy.id.toString(),
                    ),
                version = content.version,
                createdAt = content.createdAt.toString(),
                updatedAt = content.updatedAt.toString(),
            )
    }
}
