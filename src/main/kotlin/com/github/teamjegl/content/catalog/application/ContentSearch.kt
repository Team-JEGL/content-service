package com.github.teamjegl.content.catalog.application

import com.github.teamjegl.content.catalog.domain.Content
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import java.util.UUID

data class ContentSearch(
    val query: String?,
    val category: CategoryKey?,
    val tag: String?,
    val parentId: UUID?,
    val mine: Boolean,
    val page: PageRequest,
    val sort: ContentSort?,
)

data class ContentSort(
    val field: Field,
    val ascending: Boolean,
) {
    enum class Field(
        val wireName: String,
    ) {
        TITLE("title"),
        RELEASE_DATE("releaseDate"),
        CREATED_AT("createdAt"),
    }
}

interface ContentSearchStore {
    fun findByExternalId(externalId: ExternalId): Content?

    fun findAll(ids: Set<UUID>): List<Content>

    fun children(
        parentId: UUID,
        page: PageRequest,
        viewer: Viewer,
    ): Page<Content>

    fun search(
        filter: ContentSearch,
        viewer: Viewer,
    ): Page<Content>
}
