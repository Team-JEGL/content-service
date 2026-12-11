package com.github.teamjegl.content.tag

import com.github.teamjegl.content.shared.domain.FieldViolation
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.tag.adapter.TagQuery
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TagQueryTest {
    @Test
    fun `prefix is literal and its length is measured in Unicode code points`() {
        val unicode = "🏔".repeat(50)
        assertThat(TagQuery.parse(unicode, "100")).isEqualTo(TagQuery(unicode, 100))
        assertThat(TagQuery.parse(" %_", null)).isEqualTo(TagQuery(" %_", 20))
        assertThat(TagQuery.parse("a", "1").limit).isEqualTo(1)
    }

    @Test
    fun `missing or oversized prefixes identify the invalid parameter`() {
        assertViolation(null, null, FieldViolation("#/query/prefix", "REQUIRED"))
        assertViolation("", null, FieldViolation("#/query/prefix", "LENGTH"))
        assertViolation("🏔".repeat(51), null, FieldViolation("#/query/prefix", "LENGTH"))
    }

    @Test
    fun `limit must be an integer between one and one hundred`() {
        listOf("0", "-1", "101").forEach { assertViolation("a", it, FieldViolation("#/query/limit", "RANGE")) }
        listOf("", "1.5").forEach { assertViolation("a", it, FieldViolation("#/query/limit", "TYPE")) }
    }

    private fun assertViolation(
        prefix: String?,
        limit: String?,
        expected: FieldViolation,
    ) {
        val problem = assertThrows<InvalidInput> { TagQuery.parse(prefix, limit) }
        assertThat(problem.violations).containsExactly(expected)
    }
}
