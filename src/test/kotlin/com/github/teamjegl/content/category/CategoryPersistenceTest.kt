package com.github.teamjegl.content.category

import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.category.application.CategoryStore
import com.github.teamjegl.content.category.domain.Category
import com.github.teamjegl.content.category.domain.CategoryChange
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.category.domain.LocalizedNames
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.isUuid7
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit

@SpringBootTest
class CategoryPersistenceTest
    @Autowired
    constructor(
        private val store: CategoryStore,
        private val db: JdbcClient,
        private val transactions: TransactionTemplate,
    ) {
        private val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)

        @Test
        fun `migration seeds the twelve scope categories with uuid7 ids and two languages`() {
            val rows =
                db
                    .sql(
                        """
                        SELECT id::text AS id, category_key, names->>'ko-KR' AS ko, names->>'en-US' AS en
                        FROM category WHERE parent_key IS NULL
                        """.trimIndent(),
                    ).query { row, _ -> listOf("id", "category_key", "ko", "en").map(row::getString) }
                    .list()
                    .associateBy { it[1] }
            assertThat(rows.keys).containsAll(CategoryApiTest.SEEDED)
            CategoryApiTest.SEEDED.forEach { key ->
                val row = rows.getValue(key)
                assertThat(isUuid7(row[0])).describedAs(key).isTrue()
                assertThat(row[2]).describedAs(key).isNotBlank()
                assertThat(row[3]).describedAs(key).isNotBlank()
            }
        }

        @Test
        fun `a stored category round trips`() {
            val parent = category("round-parent", null)
            val child = category("round-child", parent)
            transactions.executeWithoutResult {
                store.insert(parent)
                store.insert(child)
            }
            assertThat(store.find(child.key)).isEqualTo(child)
            assertThat(store.find(CategoryKey("round-missing"))).isNull()

            val change = CategoryChange(names = mapOf("en-US" to "Child"), active = false)
            val changed = child.update(change, null, now.plusSeconds(1))
            transactions.executeWithoutResult { store.update(changed) }
            assertThat(store.find(child.key)).isEqualTo(changed)
        }

        @Test
        fun `lineage runs from a category to its root`() {
            val top = category("lineage-top", null)
            val middle = category("lineage-middle", top)
            val bottom = category("lineage-bottom", middle)
            transactions.executeWithoutResult { listOf(top, middle, bottom).forEach(store::insert) }
            assertThat(store.lineage(bottom.key)).containsExactly(bottom.key, middle.key, top.key)
            assertThat(store.lineage(top.key)).containsExactly(top.key)
            assertThat(store.lineage(CategoryKey("lineage-none"))).isEmpty()
            assertThat(store.lineage(bottom.key, stopAt = middle.key)).containsExactly(bottom.key, middle.key)
            assertThat(store.lineage(bottom.key, stopAt = bottom.key)).containsExactly(bottom.key)
            assertThat(store.lineage(bottom.key, stopAt = CategoryKey("lineage-other"))).hasSize(3)
        }

        /**
         * Measures the cycle check without a depth limit: the walk is one primary key lookup per ancestor and stops
         * at the category being moved. The numbers go to the test output as evidence for the PR (no timing assert).
         */
        @Test
        fun `the cycle check walks deep chains with one indexed lookup per ancestor`() {
            val depth = 10_000
            db
                .sql(
                    """
                    INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
                    SELECT gen_random_uuid(), 'chain-' || i, CASE WHEN i = 0 THEN NULL ELSE 'chain-' || (i - 1) END,
                        '{"ko":"깊이"}'::jsonb, TRUE, now(), now()
                    FROM generate_series(0, :depth) AS i ORDER BY i
                    """.trimIndent(),
                ).param("depth", depth)
                .update()
            val bottom = CategoryKey("chain-$depth")
            store.lineage(bottom)
            val full = measure { store.lineage(bottom) }
            val early = measure { store.lineage(bottom, stopAt = CategoryKey("chain-${depth - 10}")) }
            assertThat(full.first).hasSize(depth + 1)
            assertThat(early.first).hasSize(11)
            println("category lineage depth=$depth full=${full.second}ms stopAt10=${early.second}ms")
        }

        @Test
        fun `lineage ends on a cycle written directly to the database`() {
            insertRaw("loop-a", null, """{"ko":"a"}""")
            insertRaw("loop-b", "loop-a", """{"ko":"b"}""")
            db.sql("UPDATE category SET parent_key = 'loop-b' WHERE category_key = 'loop-a'").update()
            val lineage = store.lineage(CategoryKey("loop-a"))
            assertThat(lineage).containsExactly(CategoryKey("loop-a"), CategoryKey("loop-b"))
        }

        private fun <T> measure(block: () -> T): Pair<T, Long> {
            val start = System.nanoTime()
            val result = block()
            return result to (System.nanoTime() - start) / 1_000_000
        }

        @Test
        fun `pages are ordered by key and filtered by parent`() {
            val parent = category("paged-parent", null)
            val children = listOf("paged-c", "paged-a", "paged-b").map { category(it, parent) }
            transactions.executeWithoutResult { (listOf(parent) + children).forEach(store::insert) }

            val first = store.page(parent.key, PageRequest(0, 2))
            assertThat(first.items.map { it.key.value }).containsExactly("paged-a", "paged-b")
            assertThat(first.totalElements).isEqualTo(3)
            assertThat(first.totalPages).isEqualTo(2)
            assertThat(store.page(parent.key, PageRequest(1, 2)).items.map { it.key.value }).containsExactly("paged-c")

            val all = store.page(null, PageRequest(0, 100))
            assertThat(all.items.map { it.key.value }).isSorted()
            assertThat(
                all.items
                    .first()
                    .key.value,
            ).isEqualTo("animation")
            val total = db.sql("SELECT count(*) FROM category").query(Long::class.java).single()
            assertThat(all.totalElements).isEqualTo(total)
        }

        @Test
        fun `database constraints back the domain rules`() {
            assertThrows<DataIntegrityViolationException> {
                insertRaw("Bad Key", null, """{"ko":"이름"}""")
            }
            assertThrows<DataIntegrityViolationException> {
                insertRaw("orphan-child", "no-such-parent", """{"ko":"이름"}""")
            }
            assertThrows<DataIntegrityViolationException> {
                insertRaw("empty-names", null, "{}")
            }
            assertThrows<DataIntegrityViolationException> {
                insertRaw("array-names", null, "[]")
            }
            assertThrows<DataIntegrityViolationException> {
                insertRaw("movie", null, """{"ko":"중복"}""")
            }
            assertThrows<DataIntegrityViolationException> {
                db.sql("UPDATE category SET parent_key = category_key WHERE category_key = 'custom'").update()
            }
        }

        private fun insertRaw(
            key: String,
            parent: String?,
            names: String,
        ) = db
            .sql(
                """
                INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
                VALUES (:id, :key, :parent, CAST(:names AS jsonb), TRUE, now(), now())
                """.trimIndent(),
            ).param("id", newId())
            .param("key", key)
            .param("parent", parent)
            .param("names", names)
            .update()

        private fun category(
            key: String,
            parent: Category?,
        ) = Category.create(newId(), CategoryKey(key), parent, LocalizedNames(mapOf("ko-KR" to key)), now)

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
