package com.github.teamjegl.content.category.adapter

import com.github.teamjegl.content.category.application.CategoryService
import com.github.teamjegl.content.category.domain.Category
import com.github.teamjegl.content.shared.domain.Page
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.net.URI

@RestController
@RequestMapping("/api/v1/categories", produces = [MediaType.APPLICATION_JSON_VALUE])
class CategoryController(
    private val categories: CategoryService,
) {
    @GetMapping
    fun list(
        @RequestParam(required = false) parentKey: String?,
        @RequestParam(required = false) page: String?,
        @RequestParam(required = false) size: String?,
    ): CategoryPageResponse {
        val (parent, request) = CategoryRequests.listQuery(parentKey, page, size)
        return CategoryPageResponse.of(categories.list(parent, request))
    }

    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(
        @RequestBody body: JsonNode,
    ): ResponseEntity<CategoryResponse> {
        val category = categories.create(CategoryRequests.create(body))
        return ResponseEntity
            .created(URI.create("/api/v1/categories/${category.key}"))
            .body(CategoryResponse.of(category))
    }

    @PatchMapping("/{categoryKey}", consumes = [MERGE_PATCH])
    fun update(
        @PathVariable categoryKey: String,
        @RequestBody body: JsonNode,
    ): CategoryResponse {
        val key = CategoryRequests.pathKey(categoryKey)
        return CategoryResponse.of(categories.update(key, CategoryRequests.patch(body)))
    }

    private companion object {
        const val MERGE_PATCH = "application/merge-patch+json"
    }
}

data class CategoryResponse(
    val key: String,
    val parentKey: String?,
    val names: Map<String, String>,
    val active: Boolean,
    val createdAt: String,
    val updatedAt: String,
) {
    companion object {
        fun of(category: Category) =
            CategoryResponse(
                category.key.value,
                category.parentKey?.value,
                category.names.values,
                category.active,
                category.createdAt.toString(),
                category.updatedAt.toString(),
            )
    }
}

data class PageMetadata(
    val number: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Long,
)

data class CategoryPageResponse(
    val items: List<CategoryResponse>,
    val page: PageMetadata,
) {
    companion object {
        fun of(page: Page<Category>) =
            CategoryPageResponse(
                page.items.map(CategoryResponse::of),
                PageMetadata(page.request.number, page.request.size, page.totalElements, page.totalPages),
            )
    }
}
