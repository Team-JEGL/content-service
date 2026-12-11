package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class ContentReviewQueueController(
    private val store: JdbcContentStore,
) {
    @GetMapping("/api/v1/content-reviews", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) page: String?,
        @RequestParam(required = false) size: String?,
    ): ContentPage {
        val filter =
            if (status == null) {
                ReviewStatus.PENDING
            } else {
                ReviewStatus.entries.find { it.name == status } ?: throw InvalidInput("#/query/status", "ENUM")
            }
        val number = pageInteger(page, "page", 0, 0..Int.MAX_VALUE)
        val pageSize = pageInteger(size, "size", PageRequest.DEFAULT_PAGE_SIZE, 1..PageRequest.MAX_PAGE_SIZE)
        val result = store.reviewQueue(filter, PageRequest(number, pageSize))
        return ContentPage.of(result)
    }
}

data class ContentPage(
    val items: List<ContentResponse>,
    val page: OffsetPageMetadata,
) {
    companion object {
        fun of(result: Page<Content>) =
            ContentPage(
                result.items.map(ContentResponse::of),
                OffsetPageMetadata(result.request.number, result.request.size, result.totalElements, result.totalPages),
            )
    }
}

data class OffsetPageMetadata(
    val number: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Long,
)
