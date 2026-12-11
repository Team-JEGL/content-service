package com.github.teamjegl.content.catalog

import com.github.teamjegl.content.catalog.adapter.ContentSearchRequests
import com.github.teamjegl.content.catalog.application.ContentSort
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.PageRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ContentSearchRequestsTest {
    @Test
    fun `defaults and explicit sort are parsed`() {
        val defaults = ContentSearchRequests.parse(emptyMap())
        assertThat(defaults.mine).isFalse()
        assertThat(defaults.page).isEqualTo(PageRequest(0, 20))
        assertThat(defaults.sort).isNull()

        val explicit =
            ContentSearchRequests.parse(
                mapOf("sort" to "releaseDate,desc", "mine" to "true", "size" to "100"),
            )
        assertThat(explicit.sort).isEqualTo(ContentSort(ContentSort.Field.RELEASE_DATE, false))
        assertThat(explicit.mine).isTrue()
        assertThat(explicit.page.size).isEqualTo(100)
    }

    @Test
    fun `invalid search parameters have query pointers`() {
        val invalid =
            mapOf(
                "query" to "",
                "categoryKey" to "MOVIE",
                "tag" to "tag#",
                "parentId" to "missing",
                "mine" to "yes",
                "page" to "-1",
                "size" to "101",
                "sort" to "title,asc,id",
            )
        invalid.forEach { (key, value) ->
            val failure = assertThrows<InvalidInput> { ContentSearchRequests.parse(mapOf(key to value)) }
            assertThat(failure.violations.single().pointer).isEqualTo("#/query/$key")
        }
    }
}
