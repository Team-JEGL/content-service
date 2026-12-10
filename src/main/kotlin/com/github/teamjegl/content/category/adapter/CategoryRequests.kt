package com.github.teamjegl.content.category.adapter

import com.github.teamjegl.content.category.application.NewCategory
import com.github.teamjegl.content.category.domain.CategoryChange
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.category.domain.LocalizedNames
import com.github.teamjegl.content.category.domain.ParentChange
import com.github.teamjegl.content.shared.domain.FieldViolation
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import tools.jackson.databind.JsonNode

/**
 * Strict readers for the CategoryCreate and CategoryPatch schemas (additionalProperties false).
 * Every rejected field is reported with its JSON pointer, so callers see all problems at once.
 */
internal object CategoryRequests {
    private val createFields = setOf("key", "parentKey", "names")
    private val patchFields = setOf("parentKey", "names", "active")

    fun create(body: JsonNode): NewCategory {
        val errors = Errors()
        if (!body.isObject) errors.fail("", "TYPE")
        errors.unknown(body, createFields)
        val key = errors.key(body, "key", required = true)
        val parent = if (body.has("parentKey")) errors.nullableKey(body.get("parentKey"), "/parentKey") else null
        val names = errors.names(body, required = true)
        errors.throwIfAny()
        return NewCategory(key!!, parent, LocalizedNames(names!!))
    }

    fun patch(body: JsonNode): CategoryChange {
        val errors = Errors()
        if (!body.isObject) errors.fail("", "TYPE")
        if (body.isObject && body.isEmpty) errors.fail("", "MIN_PROPERTIES")
        errors.unknown(body, patchFields)
        val parent =
            body.get("parentKey")?.let { node ->
                errors.nullableKey(node, "/parentKey")?.let(ParentChange::MoveTo) ?: ParentChange.MoveToRoot
            }
        val names = errors.names(body, required = false)
        val active =
            body.get("active")?.let { node ->
                if (node.isBoolean) node.booleanValue() else errors.fail("/active", "TYPE")
            }
        errors.throwIfAny()
        return CategoryChange(parent, names, active)
    }

    /** A path key that cannot match the key pattern names no category, so it is treated as not found. */
    fun pathKey(raw: String): CategoryKey = CategoryKey.parse(raw) ?: throw ResourceNotFound()

    fun listQuery(
        parentKey: String?,
        page: String?,
        size: String?,
    ): Pair<CategoryKey?, PageRequest> {
        val errors = Errors()
        val parent = parentKey?.let { CategoryKey.parse(it) ?: errors.fail("#/query/parentKey", "PATTERN") }
        val number = errors.integer(page, "page", 0, 0..Int.MAX_VALUE)
        val pageSize = errors.integer(size, "size", PageRequest.DEFAULT_PAGE_SIZE, 1..PageRequest.MAX_PAGE_SIZE)
        errors.throwIfAny()
        return parent to PageRequest(number!!, pageSize!!)
    }

    private class Errors {
        private val violations = mutableListOf<FieldViolation>()

        fun fail(
            pointer: String,
            code: String,
        ): Nothing? {
            violations += FieldViolation(pointer, code)
            return null
        }

        fun throwIfAny() {
            if (violations.isNotEmpty()) throw InvalidInput(violations.toList())
        }

        fun unknown(
            body: JsonNode,
            allowed: Set<String>,
        ) {
            if (!body.isObject) return
            body.propertyNames().filterNot(allowed::contains).forEach { fail("/${escape(it)}", "UNKNOWN_PROPERTY") }
        }

        fun key(
            body: JsonNode,
            name: String,
            required: Boolean,
        ): CategoryKey? {
            val node = body.get(name) ?: return if (required) fail("/$name", "REQUIRED") else null
            return when {
                !node.isString -> fail("/$name", "TYPE")
                else -> CategoryKey.parse(node.stringValue()) ?: fail("/$name", "PATTERN")
            }
        }

        fun nullableKey(
            node: JsonNode,
            pointer: String,
        ): CategoryKey? =
            when {
                node.isNull -> null
                !node.isString -> fail(pointer, "TYPE")
                else -> CategoryKey.parse(node.stringValue()) ?: fail(pointer, "PATTERN")
            }

        fun names(
            body: JsonNode,
            required: Boolean,
        ): Map<String, String>? {
            val node = body.get("names")
            return when {
                node == null -> if (required) fail("/names", "REQUIRED") else null
                !node.isObject -> fail("/names", "TYPE")
                else -> nameValues(node)
            }
        }

        private fun nameValues(node: JsonNode): Map<String, String>? {
            val values = linkedMapOf<String, String>()
            node.properties().forEach { (tag, value) ->
                if (value.isString) values[tag] = value.stringValue() else fail("/names/${escape(tag)}", "TYPE")
            }
            val violations = LocalizedNames.violations(if (node.isEmpty) emptyMap() else values)
            violations.forEach { (tag, code) -> fail(if (tag.isEmpty()) "/names" else "/names/${escape(tag)}", code) }
            return values.takeIf { violations.isEmpty() && values.size == node.size() }
        }

        fun integer(
            raw: String?,
            name: String,
            default: Int,
            range: IntRange,
        ): Int? {
            val value = raw?.toIntOrNull()
            return when {
                raw == null -> default
                value == null -> fail("#/query/$name", "TYPE")
                value in range -> value
                else -> fail("#/query/$name", "RANGE")
            }
        }

        /** RFC 6901 escaping of one reference token. */
        private fun escape(token: String) = token.replace("~", "~0").replace("/", "~1")
    }
}
