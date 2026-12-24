package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.catalog.adapter.ContentRequests
import com.github.teamjegl.content.catalog.adapter.ContentResponse
import com.github.teamjegl.content.catalog.adapter.OffsetPageMetadata
import com.github.teamjegl.content.catalog.adapter.pageInteger
import com.github.teamjegl.content.catalog.application.ETags
import com.github.teamjegl.content.catalog.application.WriteContext
import com.github.teamjegl.content.catalog.domain.ContentText
import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.application.ExternalProviderService
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalContentSummary
import com.github.teamjegl.content.external.domain.ExternalImportCommand
import com.github.teamjegl.content.external.domain.ExternalProviderPolicy
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.isUuid7
import com.github.teamjegl.content.shared.web.REVIEW_MANAGE
import com.github.teamjegl.content.shared.web.hasMfa
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.bind.annotation.GetMapping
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
@RequestMapping("/api/v1/external-providers", produces = [MediaType.APPLICATION_JSON_VALUE])
class ExternalProviderController(
    private val service: ExternalProviderService,
) {
    @GetMapping
    fun listPolicies(): ExternalProviderListResponse =
        ExternalProviderListResponse(service.listPolicies().map(ExternalProviderPolicyResponse::of))

    @GetMapping("/{provider}/search")
    fun search(
        @PathVariable provider: String,
        @RequestParam parameters: Map<String, String>,
        authentication: JwtAuthenticationToken,
    ): ExternalContentSearchPageResponse {
        val (query, categoryKey, page) = ExternalProviderRequests.parseSearch(parameters)
        return ExternalContentSearchPageResponse.of(
            service.search(provider, query, categoryKey, page, principalId(authentication)),
        )
    }

    @GetMapping("/{provider}/items/{externalId}")
    fun getItem(
        @PathVariable provider: String,
        @PathVariable externalId: String,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ExternalContentDetailResponse> {
        val detail = service.getDetail(provider, externalId, principalId(authentication))
        return ResponseEntity
            .ok()
            .cacheControl(CacheControl.noStore())
            .body(ExternalContentDetailResponse.of(detail))
    }

    @PostMapping("/{provider}/imports", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun importItem(
        @PathVariable provider: String,
        @RequestBody body: JsonNode,
        @RequestHeader("Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestHeader("traceparent", required = false) traceparent: String?,
        authentication: JwtAuthenticationToken,
    ): ResponseEntity<ContentResponse> {
        val (command, key) = ExternalProviderRequests.parseImport(body, idempotencyKey)
        val registration =
            service.importContent(
                rawProvider = provider,
                command = command,
                idempotencyKey = key,
                requestHash = ContentRequests.hash(body),
                context = WriteContext(viewer(authentication), traceparent?.takeIf(TRACEPARENT::matches)),
            )
        val content = registration.content
        return ResponseEntity
            .created(URI.create("/api/v1/contents/${content.id}"))
            .eTag(ETags.of(content.version))
            .body(ContentResponse.of(content))
    }

    private fun principalId(auth: JwtAuthenticationToken): UUID = UUID.fromString(auth.token.subject)

    private fun viewer(authentication: JwtAuthenticationToken): Viewer {
        val reviewer =
            authentication.authorities.any { it.authority == "SCOPE_$REVIEW_MANAGE" } && hasMfa(authentication.token)
        return Viewer(PrincipalRef(PrincipalType.USER, principalId(authentication)), reviewer)
    }

    private companion object {
        val TRACEPARENT = Regex("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$")
    }
}

internal object ExternalProviderRequests {
    private const val QUERY_MAX = 100
    private const val EXTERNAL_ID_MAX = 128
    private const val IDEMPOTENCY_POINTER = "#/header/Idempotency-Key"
    private val importFields = setOf("externalId", "categoryKey", "visibility")

    data class SearchParams(
        val query: String,
        val categoryKey: CategoryKey?,
        val page: PageRequest,
    )

    fun parseSearch(parameters: Map<String, String>): SearchParams {
        val query = parseQuery(parameters["query"])
        val categoryKey =
            parameters["categoryKey"]?.let { raw ->
                CategoryKey.parse(raw) ?: throw InvalidInput("#/query/categoryKey", "PATTERN")
            }
        val pageNumber = pageInteger(parameters["page"], "page", 0, 0..Int.MAX_VALUE)
        val pageSize =
            pageInteger(
                parameters["size"],
                "size",
                PageRequest.DEFAULT_PAGE_SIZE,
                1..PageRequest.MAX_PAGE_SIZE,
            )
        return SearchParams(query, categoryKey, PageRequest(pageNumber, pageSize))
    }

    private fun parseQuery(rawQuery: String?): String {
        val violation =
            when {
                rawQuery == null -> "REQUIRED"
                rawQuery.isBlank() -> "LENGTH"
                else -> ContentText.violation(rawQuery, 1, QUERY_MAX)
            }
        if (violation != null) throw InvalidInput("#/query/query", violation)
        return checkNotNull(rawQuery)
    }

    fun parseImport(
        body: JsonNode,
        idempotencyKey: String?,
    ): Pair<ExternalImportCommand, UUID> {
        val errors = ContentRequests.Errors()
        val key =
            when {
                idempotencyKey == null -> errors.fail(IDEMPOTENCY_POINTER, "REQUIRED")
                !isUuid7(idempotencyKey) -> errors.fail(IDEMPOTENCY_POINTER, "PATTERN")
                else -> UUID.fromString(idempotencyKey)
            }
        errors.document(body, requireMembers = false, allowed = importFields)
        val externalIdNode = body.get("externalId")
        val externalId =
            when {
                externalIdNode == null -> {
                    errors.fail("/externalId", "REQUIRED")
                }

                !externalIdNode.isString -> {
                    errors.fail("/externalId", "TYPE")
                }

                else -> {
                    val value = externalIdNode.stringValue()
                    val violation = ContentText.violation(value, 1, EXTERNAL_ID_MAX)
                    if (violation != null) errors.fail("/externalId", violation) else value
                }
            }
        val categoryKey = errors.categoryKey(body.get("categoryKey"), required = false)
        val visibility = parseImportVisibility(body.get("visibility"), errors)
        errors.throwIfAny()
        return ExternalImportCommand(checkNotNull(externalId), categoryKey, visibility) to checkNotNull(key)
    }

    private fun parseImportVisibility(
        node: JsonNode?,
        errors: ContentRequests.Errors,
    ): Visibility =
        when {
            node == null -> {
                Visibility.PUBLIC
            }

            !node.isString -> {
                errors.fail("/visibility", "TYPE")
                Visibility.PUBLIC
            }

            node.stringValue() == Visibility.PUBLIC.name -> {
                Visibility.PUBLIC
            }

            else -> {
                errors.fail("/visibility", "ENUM")
                Visibility.PUBLIC
            }
        }
}

data class ExternalProviderListResponse(
    val items: List<ExternalProviderPolicyResponse>,
)

data class ExternalProviderPolicyResponse(
    val provider: String,
    val enabled: Boolean,
    val usageMode: String,
    val nonCommercialOnly: Boolean,
    val supportedCategories: List<String>,
) {
    companion object {
        fun of(policy: ExternalProviderPolicy) =
            ExternalProviderPolicyResponse(
                provider = policy.provider.key,
                enabled = policy.enabled,
                usageMode = policy.usageMode.name,
                nonCommercialOnly = policy.nonCommercialOnly,
                supportedCategories = policy.supportedCategories.map(CategoryKey::value),
            )
    }
}

data class ExternalContentSummaryResponse(
    val provider: String,
    val externalId: String,
    val categoryKey: String,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val releaseDate: String?,
    val attributes: Map<String, Any>,
) {
    companion object {
        fun of(summary: ExternalContentSummary) =
            ExternalContentSummaryResponse(
                provider = summary.provider.key,
                externalId = summary.externalId,
                categoryKey = summary.categoryKey.value,
                title = summary.title,
                originalTitle = summary.originalTitle,
                description = summary.description,
                releaseDate = summary.releaseDate?.toString(),
                attributes = summary.attributes.values,
            )
    }
}

data class ExternalContentSearchPageResponse(
    val items: List<ExternalContentSummaryResponse>,
    val page: OffsetPageMetadata,
) {
    companion object {
        fun of(result: Page<ExternalContentSummary>) =
            ExternalContentSearchPageResponse(
                items = result.items.map(ExternalContentSummaryResponse::of),
                page =
                    OffsetPageMetadata(
                        result.request.number,
                        result.request.size,
                        result.totalElements,
                        result.totalPages,
                    ),
            )
    }
}

data class ExternalContentDetailResponse(
    val provider: String,
    val externalId: String,
    val categoryKey: String,
    val title: String,
    val originalTitle: String?,
    val description: String?,
    val releaseDate: String?,
    val tags: List<String>,
    val attributes: Map<String, Any>,
    val persisted: Boolean,
) {
    companion object {
        fun of(detail: ExternalContentDetail) =
            ExternalContentDetailResponse(
                provider = detail.provider.key,
                externalId = detail.externalId,
                categoryKey = detail.categoryKey.value,
                title = detail.title,
                originalTitle = detail.originalTitle,
                description = detail.description,
                releaseDate = detail.releaseDate?.toString(),
                tags = detail.tags,
                attributes = detail.attributes.values,
                persisted = detail.persisted,
            )
    }
}
