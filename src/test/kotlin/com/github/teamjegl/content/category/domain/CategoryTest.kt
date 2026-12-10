package com.github.teamjegl.content.category.domain

import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.isUuid7
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant

class CategoryTest {
    private val created = Instant.parse("2026-12-10T00:00:00Z")
    private val later = Instant.parse("2026-12-10T01:00:00Z")

    @ParameterizedTest
    @ValueSource(strings = ["movie", "board-game", "a1", "x" + "0123456789012345678901234567890123456789"])
    fun `category keys follow the contract pattern`(raw: String) {
        val expectedValid = raw.length <= 40
        assertThat(CategoryKey.parse(raw)?.value).isEqualTo(if (expectedValid) raw else null)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "m", "Movie", "1movie", "-movie", "movie_game", "영화", "movie game"])
    fun `invalid category keys are rejected`(raw: String) {
        assertThat(CategoryKey.parse(raw)).isNull()
        assertThrows<IllegalArgumentException> { CategoryKey(raw) }
    }

    @Test
    fun `localized names need at least one valid language tag`() {
        assertThat(LocalizedNames.violations(mapOf("ko-KR" to "영화", "en" to "Movie"))).isEmpty()
        assertThat(LocalizedNames.violations(emptyMap())).containsExactly("" to "MIN_PROPERTIES")
        assertThat(LocalizedNames.violations(mapOf("korean" to "영화"))).containsExactly("korean" to "LANGUAGE_TAG")
        assertThat(LocalizedNames.violations(mapOf("ko-kr" to "영화"))).containsExactly("ko-kr" to "LANGUAGE_TAG")
        assertThat(LocalizedNames.violations(mapOf("ko" to ""))).containsExactly("ko" to "LENGTH")
        assertThat(LocalizedNames.violations(mapOf("ko" to "가".repeat(101)))).containsExactly("ko" to "LENGTH")
        assertThat(LocalizedNames.violations(mapOf("ko" to "가".repeat(100)))).isEmpty()
        assertThrows<IllegalArgumentException> { LocalizedNames(emptyMap()) }
    }

    @Test
    fun `name length counts code points and rejects characters jsonb cannot store`() {
        val emoji = "🎬" // U+1F3AC, two UTF-16 units
        assertThat(LocalizedNames.violations(mapOf("ko" to emoji.repeat(51)))).isEmpty()
        assertThat(LocalizedNames.violations(mapOf("ko" to emoji.repeat(100)))).isEmpty()
        assertThat(LocalizedNames.violations(mapOf("ko" to emoji.repeat(101)))).containsExactly("ko" to "LENGTH")
        assertThat(LocalizedNames.violations(mapOf("ko" to "영화\u0000"))).containsExactly("ko" to "CHARACTER")
        assertThat(LocalizedNames.violations(mapOf("ko" to "\uD800"))).containsExactly("ko" to "CHARACTER")
        assertThat(LocalizedNames.violations(mapOf("ko" to "\uDC00x"))).containsExactly("ko" to "CHARACTER")
        assertThrows<IllegalArgumentException> { LocalizedNames(mapOf("ko" to "\u0000")) }
    }

    @Test
    fun `localized names merge per language`() {
        val names = LocalizedNames(mapOf("ko-KR" to "영화"))
        val merged = names.merge(mapOf("en-US" to "Movie", "ko-KR" to "필름"))
        assertThat(merged.values).containsExactly(entry("en-US", "Movie"), entry("ko-KR", "필름"))
    }

    @Test
    fun `a new root category is active`() {
        val category = Category.create(newId(), CategoryKey("movie"), null, names("영화"), created)
        assertThat(category.parentKey).isNull()
        assertThat(category.active).isTrue()
        assertThat(category.createdAt).isEqualTo(created)
        assertThat(category.updatedAt).isEqualTo(created)
        assertThat(isUuid7(category.id.toString())).isTrue()
    }

    @Test
    fun `a child category needs an active parent`() {
        val game = Category.create(newId(), CategoryKey("game"), null, names("게임"), created)
        val boardGame = Category.create(newId(), CategoryKey("board-game"), game, names("보드게임"), created)
        assertThat(boardGame.parentKey).isEqualTo(game.key)

        val inactive = game.update(CategoryChange(active = false), null, later)
        val failure =
            assertThrows<InvalidInput> {
                Category.create(newId(), CategoryKey("card-game"), inactive, names("카드게임"), created)
            }
        assertThat(failure.violations.single().pointer).isEqualTo("/parentKey")
        assertThat(failure.violations.single().code).isEqualTo("INACTIVE")
    }

    @Test
    fun `update changes names, activity and parent but keeps the key`() {
        val movie = Category.create(newId(), CategoryKey("movie"), null, names("영화"), created)
        val series = Category.create(newId(), CategoryKey("series"), null, names("시리즈"), created)
        val updated =
            movie.update(
                CategoryChange(ParentChange.MoveTo(series.key), mapOf("en-US" to "Movie"), active = false),
                ParentCandidate(series, listOf(series.key)),
                later,
            )
        assertThat(updated.key).isEqualTo(movie.key)
        assertThat(updated.id).isEqualTo(movie.id)
        assertThat(updated.parentKey).isEqualTo(series.key)
        assertThat(updated.names.values).containsExactly(entry("en-US", "Movie"), entry("ko-KR", "영화"))
        assertThat(updated.active).isFalse()
        assertThat(updated.createdAt).isEqualTo(created)
        assertThat(updated.updatedAt).isEqualTo(later)

        val root = updated.update(CategoryChange(parent = ParentChange.MoveToRoot), null, later)
        assertThat(root.parentKey).isNull()
    }

    @Test
    fun `a category cannot move under itself or its descendants`() {
        val game = Category.create(newId(), CategoryKey("game"), null, names("게임"), created)
        val board = Category.create(newId(), CategoryKey("board-game"), game, names("보드게임"), created)
        val self =
            assertThrows<ContentConflict> {
                game.update(moveTo(game), ParentCandidate(game, listOf(game.key)), later)
            }
        assertThat(self.code).isEqualTo("CONTENT_PARENT_CYCLE")
        val descendant =
            assertThrows<ContentConflict> {
                game.update(
                    CategoryChange(parent = ParentChange.MoveTo(board.key)),
                    ParentCandidate(board, listOf(board.key, game.key)),
                    later,
                )
            }
        assertThat(descendant.code).isEqualTo("CONTENT_PARENT_CYCLE")
    }

    @Test
    fun `moving under an inactive parent is rejected`() {
        val game = Category.create(newId(), CategoryKey("game"), null, names("게임"), created)
        val book =
            Category
                .create(newId(), CategoryKey("book"), null, names("도서"), created)
                .update(CategoryChange(active = false), null, later)
        val failure =
            assertThrows<InvalidInput> {
                game.update(moveTo(book), ParentCandidate(book, listOf(book.key)), later)
            }
        assertThat(failure.violations.single().code).isEqualTo("INACTIVE")
    }

    @Test
    fun `an empty change is invalid`() {
        val game = Category.create(newId(), CategoryKey("game"), null, names("게임"), created)
        assertThrows<IllegalArgumentException> { game.update(CategoryChange(), null, later) }
    }

    @Test
    fun `uuid7 check accepts only lowercase version 7 values`() {
        assertThat(isUuid7(newId().toString())).isTrue()
        assertThat(isUuid7("01a22161-fe80-7000-8000-00000000a001")).isTrue()
        assertThat(isUuid7("01A22161-FE80-7000-8000-00000000A001")).isFalse()
        assertThat(isUuid7("01a22161-fe80-4000-8000-00000000a001")).isFalse()
        assertThat(isUuid7(null)).isFalse()
    }

    private fun names(korean: String) = LocalizedNames(mapOf("ko-KR" to korean))

    private fun moveTo(parent: Category) = CategoryChange(parent = ParentChange.MoveTo(parent.key))

    private fun entry(
        key: String,
        value: String,
    ) = java.util.Map.entry(key, value)
}
