package com.github.teamjegl.content.tag.adapter

import com.github.teamjegl.content.shared.domain.InvalidInput

internal data class TagQuery(
    val prefix: String,
    val limit: Int,
) {
    companion object {
        private const val MAX_PREFIX_LENGTH = 50
        private const val DEFAULT_LIMIT = 20
        private const val MAX_LIMIT = 100

        fun parse(
            prefix: String?,
            limit: String?,
        ): TagQuery {
            if (prefix == null) throw InvalidInput("#/query/prefix", "REQUIRED")
            if (prefix.codePointCount(0, prefix.length) !in 1..MAX_PREFIX_LENGTH) {
                throw InvalidInput("#/query/prefix", "LENGTH")
            }

            return TagQuery(prefix, parseLimit(limit))
        }

        private fun parseLimit(limit: String?): Int {
            if (limit == null) return DEFAULT_LIMIT
            val count = limit.toIntOrNull() ?: throw InvalidInput("#/query/limit", "TYPE")
            if (count !in 1..MAX_LIMIT) throw InvalidInput("#/query/limit", "RANGE")
            return count
        }
    }
}
