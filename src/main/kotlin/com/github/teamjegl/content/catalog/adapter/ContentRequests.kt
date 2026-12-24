package com.github.teamjegl.content.catalog.adapter

import com.github.teamjegl.content.catalog.application.ContentService
import com.github.teamjegl.content.catalog.domain.Assign
import com.github.teamjegl.content.catalog.domain.ContentAttributes
import com.github.teamjegl.content.catalog.domain.ContentChange
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.ContentTag
import com.github.teamjegl.content.catalog.domain.ContentText
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.catalog.domain.ReviewStatus
import com.github.teamjegl.content.catalog.domain.Visibility
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.shared.domain.FieldViolation
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.isUuid7
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.HexFormat
import java.util.UUID

/**
 * Strict readers for the ContentCreate and ContentPatch schemas (additionalProperties false). Every rejected field
 * is reported with its JSON pointer.
 */
internal object ContentRequests {
    private val fields =
        setOf(
            "categoryKey",
            "title",
            "originalTitle",
            "description",
            "parentId",
            "tags",
            "externalIds",
            "releaseDate",
            "attributes",
            "visibility",
        )
    private val reviewFields = setOf("decision", "reasonCode")
    private val date = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")

    fun create(
        body: JsonNode,
        idempotencyKey: String?,
    ): Pair<ContentDraft, UUID> {
        val errors = Errors()
        val key = parseKey(idempotencyKey, errors)
        errors.document(body, requireMembers = false)
        val category = errors.categoryKey(body.get("categoryKey"), required = true)
        val title = errors.title(body.get("title"), required = true)
        val draft =
            ContentDraft(
                categoryKey = category ?: PLACEHOLDER_KEY,
                title = title ?: "",
                originalTitle = errors.text(body, "originalTitle", ContentText.TITLE_MAX)?.value,
                description = errors.text(body, "description", ContentText.DESCRIPTION_MAX)?.value,
                parentId = errors.parentId(body)?.value,
                releaseDate = errors.releaseDate(body)?.value,
                attributes = ContentAttributes(errors.attributes(body).orEmpty()),
                visibility = errors.visibility(body) ?: Visibility.PUBLIC,
                tags = TagBody.read(body, errors).orEmpty(),
                externalIds = ExternalIds.read(body, errors).orEmpty(),
            )
        errors.throwIfAny()
        return draft to key!!
    }

    fun patch(body: JsonNode): ContentChange {
        val errors = Errors()
        errors.document(body, requireMembers = true)
        val change =
            ContentChange(
                categoryKey = errors.categoryKey(body.get("categoryKey"), required = false),
                title = errors.title(body.get("title"), required = false),
                originalTitle = errors.text(body, "originalTitle", ContentText.TITLE_MAX),
                description = errors.text(body, "description", ContentText.DESCRIPTION_MAX),
                parentId = errors.parentId(body),
                releaseDate = errors.releaseDate(body),
                attributes = errors.attributes(body),
                visibility = errors.visibility(body),
                tags = TagBody.read(body, errors),
                externalIds = ExternalIds.read(body, errors),
            )
        errors.throwIfAny()
        return change
    }

    fun review(
        body: JsonNode,
        idempotencyKey: String?,
    ): Pair<ReviewStatus, UUID> {
        val errors = Errors()
        val key = parseKey(idempotencyKey, errors)
        errors.document(body, requireMembers = false, allowed = reviewFields)
        val decision = body.get("decision")
        val status =
            when {
                decision == null -> errors.fail("/decision", "REQUIRED")
                !decision.isString -> errors.fail("/decision", "TYPE")
                decision.stringValue() == "APPROVE" -> ReviewStatus.APPROVED
                decision.stringValue() == "REJECT" -> ReviewStatus.REJECTED
                else -> errors.fail("/decision", "ENUM")
            }
        val reason = body.get("reasonCode")
        if (reason != null && !reason.isNull) errors.fail("/reasonCode", "UNSUPPORTED")
        errors.throwIfAny()
        return checkNotNull(status) to checkNotNull(key)
    }

    /** A path id that cannot match the Uuid7 pattern names no content, so it is treated as not found. */
    fun pathId(raw: String): UUID {
        if (!isUuid7(raw)) throw ResourceNotFound(ContentService.NOT_FOUND)
        return UUID.fromString(raw)
    }

    /** SHA-256 of the body with object members sorted, so member order does not make a different request. */
    fun hash(body: JsonNode): String {
        val canonical = StringBuilder().also { canonical(body, it) }.toString()
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()))
    }

    private fun canonical(
        node: JsonNode,
        out: StringBuilder,
    ) {
        when {
            node.isObject -> {
                out.append('{')
                node.propertyNames().sorted().forEachIndexed { index, name ->
                    if (index > 0) out.append(',')
                    out.append(quote(name)).append(':')
                    canonical(node.get(name), out)
                }
                out.append('}')
            }

            node.isArray -> {
                out.append('[')
                node.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    canonical(item, out)
                }
                out.append(']')
            }

            else -> {
                out.append(node.toString())
            }
        }
    }

    private fun quote(name: String) = "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun parseDate(value: String): LocalDate? =
        try {
            LocalDate.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }

    private const val IDEMPOTENCY_POINTER = "#/header/Idempotency-Key"
    private val PLACEHOLDER_KEY = CategoryKey("invalid")

    private fun parseKey(
        raw: String?,
        errors: Errors,
    ): UUID? =
        when {
            raw == null -> errors.fail(IDEMPOTENCY_POINTER, "REQUIRED")
            !isUuid7(raw) -> errors.fail(IDEMPOTENCY_POINTER, "PATTERN")
            else -> UUID.fromString(raw)
        }

    internal class Errors {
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

        fun document(
            body: JsonNode,
            requireMembers: Boolean,
            allowed: Set<String> = fields,
        ) {
            if (!body.isObject) {
                fail("", "TYPE")
                return
            }
            if (requireMembers && body.isEmpty) fail("", "MIN_PROPERTIES")
            body.propertyNames().filterNot(allowed::contains).forEach { fail("/${escape(it)}", "UNKNOWN_PROPERTY") }
        }

        fun categoryKey(
            node: JsonNode?,
            required: Boolean,
        ): CategoryKey? =
            when {
                node == null -> if (required) fail("/categoryKey", "REQUIRED") else null
                !node.isString -> fail("/categoryKey", "TYPE")
                else -> CategoryKey.parse(node.stringValue()) ?: fail("/categoryKey", "PATTERN")
            }

        fun title(
            node: JsonNode?,
            required: Boolean,
        ): String? =
            when {
                node == null -> if (required) fail("/title", "REQUIRED") else null
                !node.isString -> fail("/title", "TYPE")
                else -> checked("/title", node.stringValue(), 1, ContentText.TITLE_MAX)
            }

        /** A nullable text member: absent → null, JSON null → `Assign(null)`. */
        fun text(
            body: JsonNode,
            name: String,
            max: Int,
        ): Assign<String?>? =
            nullable(body, name) { node ->
                if (node.isString) checked("/$name", node.stringValue(), 0, max) else fail("/$name", "TYPE")
            }

        fun parentId(body: JsonNode): Assign<UUID?>? =
            nullable(body, "parentId") { node ->
                when {
                    !node.isString -> fail("/parentId", "TYPE")
                    !isUuid7(node.stringValue()) -> fail("/parentId", "PATTERN")
                    else -> UUID.fromString(node.stringValue())
                }
            }

        fun releaseDate(body: JsonNode): Assign<LocalDate?>? =
            nullable(body, "releaseDate") { node ->
                when {
                    !node.isString -> fail("/releaseDate", "TYPE")
                    !date.matches(node.stringValue()) -> fail("/releaseDate", "FORMAT")
                    else -> parseDate(node.stringValue()) ?: fail("/releaseDate", "FORMAT")
                }
            }

        fun attributes(body: JsonNode): Map<String, Any>? {
            val node = body.get("attributes")
            return when {
                node == null -> null
                !node.isObject -> fail("/attributes", "TYPE")
                else -> attributeValues(node)
            }
        }

        private fun attributeValues(node: JsonNode): Map<String, Any>? {
            val values = linkedMapOf<String, Any>()
            node.properties().forEach { (name, value) ->
                when {
                    value.isString -> values[name] = value.stringValue()
                    value.isBoolean -> values[name] = value.booleanValue()
                    value.isNumber -> values[name] = value.decimalValue()
                    else -> fail("/attributes/${escape(name)}", "TYPE")
                }
            }
            val violations = ContentAttributes.violations(values)
            violations.forEach { (name, code) ->
                fail(if (name.isEmpty()) "/attributes" else "/attributes/${escape(name)}", code)
            }
            return values.takeIf { violations.isEmpty() && values.size == node.size() }
        }

        fun visibility(body: JsonNode): Visibility? {
            val node = body.get("visibility")
            return when {
                node == null -> null
                !node.isString -> fail("/visibility", "TYPE")
                else -> Visibility.entries.firstOrNull { it.name == node.stringValue() } ?: fail("/visibility", "ENUM")
            }
        }

        private fun <T> nullable(
            body: JsonNode,
            name: String,
            read: (JsonNode) -> T?,
        ): Assign<T?>? {
            val node = body.get(name)
            return when {
                node == null -> null
                node.isNull -> Assign(null)
                else -> read(node)?.let(::Assign)
            }
        }

        private fun checked(
            pointer: String,
            value: String,
            min: Int,
            max: Int,
        ): String? {
            val violation = ContentText.violation(value, min, max) ?: return value
            return fail(pointer, violation)
        }
    }

    internal object ExternalIds {
        /** Each parameter must arrive exactly once; repeats would otherwise be joined with commas. */
        fun query(
            providers: Array<String>?,
            ids: Array<String>?,
        ): ExternalId {
            val errors = Errors()
            val providerPointer = "#/query/provider"
            val idPointer = "#/query/externalId"
            val provider = single(providers, providerPointer, errors)
            val id = single(ids, idPointer, errors)
            val identifier = externalId(provider, id, providerPointer, idPointer, errors)
            errors.throwIfAny()
            return checkNotNull(identifier)
        }

        private fun single(
            values: Array<String>?,
            pointer: String,
            errors: Errors,
        ): String? =
            when {
                values.isNullOrEmpty() -> errors.fail(pointer, "REQUIRED")
                values.size > 1 -> errors.fail(pointer, "DUPLICATE")
                else -> values.single()
            }

        fun read(
            body: JsonNode,
            errors: Errors,
        ): List<ExternalId>? {
            val node = body.get("externalIds") ?: return null
            return when {
                !node.isArray -> errors.fail("/externalIds", "TYPE")
                node.size() > ExternalId.MAX_ITEMS -> errors.fail("/externalIds", "LENGTH")
                else -> node.mapIndexedNotNull { index, item -> externalItem(index, item, errors) }
            }
        }

        private fun externalItem(
            index: Int,
            node: JsonNode,
            errors: Errors,
        ): ExternalId? {
            val pointer = "/externalIds/$index"
            if (!node.isObject) return errors.fail(pointer, "TYPE")
            node.propertyNames().filterNot { it == "provider" || it == "id" }.forEach {
                errors.fail("$pointer/${escape(it)}", "UNKNOWN_PROPERTY")
            }
            val provider = requiredString(node.get("provider"), "$pointer/provider", errors)
            val id = requiredString(node.get("id"), "$pointer/id", errors)
            return externalId(provider, id, "$pointer/provider", "$pointer/id", errors, enforceStorable = true)
        }

        private fun requiredString(
            node: JsonNode?,
            pointer: String,
            errors: Errors,
        ): String? =
            when {
                node == null -> errors.fail(pointer, "REQUIRED")
                !node.isString -> errors.fail(pointer, "TYPE")
                else -> node.stringValue()
            }

        private fun externalId(
            provider: String?,
            id: String?,
            providerPointer: String,
            idPointer: String,
            errors: Errors,
            enforceStorable: Boolean = false,
        ): ExternalId? {
            val checkedProvider = provider?.takeIf(ExternalId::validProvider)
            if (provider != null && checkedProvider == null) errors.fail(providerPointer, "PATTERN")
            val storageViolation =
                if (enforceStorable && checkedProvider != null) {
                    ExternalProviderKey.manualWriteViolation(checkedProvider)
                } else {
                    null
                }
            if (storageViolation != null) errors.fail(providerPointer, storageViolation)
            val idViolation = id?.let(ExternalId::idViolation)
            if (idViolation != null) errors.fail(idPointer, idViolation)
            val providerValid = checkedProvider != null && storageViolation == null
            val idValid = id != null && idViolation == null
            return if (providerValid && idValid) ExternalId(checkedProvider, id) else null
        }
    }

    private object TagBody {
        fun read(
            body: JsonNode,
            errors: Errors,
        ): List<String>? {
            val node = body.get("tags")
            return when {
                node == null -> {
                    null
                }

                !node.isArray -> {
                    errors.fail("/tags", "TYPE")
                }

                node.size() > ContentTag.MAX_ITEMS -> {
                    errors.fail("/tags", "LENGTH")
                }

                else -> {
                    val seen = mutableSetOf<String>()
                    node.mapIndexedNotNull { index, item -> tag(item, index, seen, errors) }
                }
            }
        }

        private fun tag(
            item: JsonNode,
            index: Int,
            seen: MutableSet<String>,
            errors: Errors,
        ): String? {
            val pointer = "/tags/$index"
            if (!item.isString) return errors.fail(pointer, "TYPE")
            val value = item.stringValue()
            val violation = ContentTag.violation(value)
            return when {
                violation != null -> errors.fail(pointer, violation)
                !seen.add(value) -> errors.fail(pointer, "DUPLICATE")
                else -> value
            }
        }
    }

    /** RFC 6901 escaping of one reference token. */
    private fun escape(token: String) = token.replace("~", "~0").replace("/", "~1")
}
