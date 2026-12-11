package com.github.teamjegl.content.catalog

import com.github.teamjegl.content.catalog.adapter.ContentRequests
import com.github.teamjegl.content.shared.domain.InvalidInput
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper

class ExternalIdRequestsTest {
    private val json = JsonMapper.builder().build()

    @Test
    fun `patch distinguishes an absent array from a clear and preserves opaque values`() {
        assertThat(ContentRequests.patch(json.readTree("""{"title":"unchanged ids"}""")).externalIds).isNull()
        assertThat(ContentRequests.patch(json.readTree("""{"externalIds":[]}""")).externalIds).isEmpty()
        val id = "🎬".repeat(128)
        val patch = ContentRequests.patch(json.readTree("""{"externalIds":[{"provider":"ab-0","id":"$id"}]}"""))
        assertThat(patch.externalIds!!.single().id).isEqualTo(id)
    }

    @Test
    fun `patch reports invalid identifiers and extra properties by pointer`() {
        val body = """{"externalIds":[{"provider":"A","id":"","extra":true}]}"""
        val error = assertThrows<InvalidInput> { ContentRequests.patch(json.readTree(body)) }
        assertThat(error.violations.map { it.pointer to it.code }).containsExactlyInAnyOrder(
            "/externalIds/0/provider" to "PATTERN",
            "/externalIds/0/id" to "LENGTH",
            "/externalIds/0/extra" to "UNKNOWN_PROPERTY",
        )
    }

    @Test
    fun `query rejects a repeated provider instead of joining the values`() {
        val error =
            assertThrows<InvalidInput> {
                ContentRequests.ExternalIds.query(arrayOf("sample", "other"), arrayOf("catalog"))
            }
        assertThat(error.violations.map { it.pointer to it.code }).containsExactly("#/query/provider" to "DUPLICATE")
    }

    @Test
    fun `query rejects a repeated externalId instead of joining the values`() {
        val error =
            assertThrows<InvalidInput> { ContentRequests.ExternalIds.query(arrayOf("sample"), arrayOf("a", "b")) }
        assertThat(error.violations.map { it.pointer to it.code }).containsExactly("#/query/externalId" to "DUPLICATE")
    }
}
