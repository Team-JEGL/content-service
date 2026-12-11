package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.shared.domain.InvalidInput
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
        val number = integer(page, "page", 0, 0..Int.MAX_VALUE)
        val pageSize = integer(size, "size", PageRequest.DEFAULT_PAGE_SIZE, 1..PageRequest.MAX_PAGE_SIZE)
        val result = store.reviewQueue(filter, PageRequest(number, pageSize))
        return ContentPage(
            result.items.map(ContentResponse::of),
            OffsetPageMetadata(number, pageSize, result.totalElements, result.totalPages),
        )
    }

    private fun integer(
        raw: String?,
        name: String,
        default: Int,
        range: IntRange,
    ): Int {
        if (raw == null) return default
        val value = raw.toIntOrNull() ?: throw InvalidInput("#/query/$name", "TYPE")
        if (value !in range) throw InvalidInput("#/query/$name", "RANGE")
        return value
    }
}

data class ContentPage(
    val items: List<ContentResponse>,
    val page: OffsetPageMetadata,
)

data class OffsetPageMetadata(
    val number: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Long,
)
