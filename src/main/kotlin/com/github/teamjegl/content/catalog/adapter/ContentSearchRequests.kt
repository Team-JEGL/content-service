package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.application.ContentSearch
import com.github.teamjegl.content.catalog.application.ContentSort
import com.github.teamjegl.content.catalog.domain.ContentTag
import com.github.teamjegl.content.catalog.domain.ContentText
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.isUuid7
import java.util.UUID

internal object ContentSearchRequests {
    fun parse(params: Map<String, String>): ContentSearch {
        val query =
            params["query"]?.also { value ->
                ContentText.violation(value, 1, 100)?.let { invalid("query", it) }
            }
        val category =
            params["categoryKey"]?.let { value ->
                CategoryKey.parse(value) ?: invalid("categoryKey", "PATTERN")
            }
        val tag =
            params["tag"]?.also { value ->
                ContentTag.violation(value)?.let { invalid("tag", it) }
            }
        val parent =
            params["parentId"]?.let { value ->
                if (!isUuid7(value)) invalid("parentId", "PATTERN")
                UUID.fromString(value)
            }
        val mine =
            when (params["mine"]) {
                null, "false" -> false
                "true" -> true
                else -> invalid("mine", "TYPE")
            }
        return ContentSearch(query, category, tag, parent, mine, page(params), params["sort"]?.let(::sort))
    }

    fun page(params: Map<String, String>): PageRequest {
        val number = pageInteger(params["page"], "page", 0, 0..Int.MAX_VALUE)
        val size = pageInteger(params["size"], "size", PageRequest.DEFAULT_PAGE_SIZE, 1..PageRequest.MAX_PAGE_SIZE)
        return PageRequest(number, size)
    }

    private fun sort(value: String): ContentSort {
        val parts = value.split(',')
        if (parts.size != 2 || parts[1] !in setOf("asc", "desc")) invalid("sort", "PATTERN")
        val field = ContentSort.Field.entries.find { it.wireName == parts[0] } ?: invalid("sort", "PATTERN")
        return ContentSort(field, parts[1] == "asc")
    }
}

internal fun pageInteger(
    raw: String?,
    name: String,
    default: Int,
    range: IntRange,
): Int {
    if (raw == null) return default
    val value = raw.toIntOrNull() ?: invalid(name, "TYPE")
    if (value !in range) invalid(name, "RANGE")
    return value
}

private fun invalid(
    name: String,
    code: String,
): Nothing = throw InvalidInput("#/query/$name", code)
