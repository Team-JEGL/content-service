package com.github.teamjegl.content.external

import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * Regression test for V10..V13 migrations: legacy spotify/anilist external ID rows present at V9
 * must not prevent startup, must be cleaned without deleting content rows, and the CHECK constraint
 * must end up validated.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExternalProviderMigrationTest
    @Autowired
    constructor(
        private val dataSource: DataSource,
    ) {
        @Test
        fun `v10 to v13 cleans legacy spotify and anilist external ids, keeps content rows, and validates check`() {
            val schema = "v10_legacy_${newId().toString().replace("-", "").take(12)}"
            executeSql("CREATE SCHEMA $schema")
            try {
                migrate(schema, target = "9")
                val contentId = newId()
                seedLegacyRows(schema, contentId)
                migrate(schema, target = null)

                assertThat(countContent(schema, contentId)).isOne()
                assertThat(remainingProviders(schema, contentId)).containsExactly("sample")
                assertThat(constraintValidated(schema)).isTrue()
                assertForbiddenInsertsRejected(schema, contentId)
            } finally {
                executeSql("DROP SCHEMA IF EXISTS $schema CASCADE")
            }
        }

        private fun migrate(
            schema: String,
            target: String?,
        ) {
            val config =
                Flyway
                    .configure()
                    .dataSource(dataSource)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
            if (target != null) config.target(target)
            config.load().migrate()
        }

        private fun seedLegacyRows(
            schema: String,
            contentId: UUID,
        ) {
            dataSource.connection.use { conn ->
                insertLegacyContent(conn, schema, contentId, newId())
                insertLegacyExternalIds(conn, schema, contentId)
            }
        }

        private fun insertLegacyContent(
            conn: Connection,
            schema: String,
            contentId: UUID,
            registrantId: UUID,
        ) {
            val sql =
                """
                INSERT INTO $schema.content (
                    id, category_key, title, attributes, visibility, review_status,
                    registered_by_type, registered_by_id, version, created_at, updated_at
                )
                VALUES (?, 'music', 'Legacy Track', '{}'::jsonb, 'PUBLIC', 'APPROVED',
                    'USER', ?, 1, now(), now())
                """.trimIndent()
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, contentId)
                ps.setObject(2, registrantId)
                ps.executeUpdate()
            }
        }

        private fun insertLegacyExternalIds(
            conn: Connection,
            schema: String,
            contentId: UUID,
        ) {
            val sql =
                """
                INSERT INTO $schema.content_external_id (provider, external_id, content_id, position)
                VALUES
                    ('spotify', 'track:123', ?, 0),
                    ('anilist', '154587', ?, 1),
                    ('sample', 'kept-1', ?, 2)
                """.trimIndent()
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, contentId)
                ps.setObject(2, contentId)
                ps.setObject(3, contentId)
                ps.executeUpdate()
            }
        }

        private fun countContent(
            schema: String,
            contentId: UUID,
        ): Long =
            dataSource.connection.use { conn ->
                conn.prepareStatement("SELECT count(*) FROM $schema.content WHERE id = ?").use { ps ->
                    ps.setObject(1, contentId)
                    ps.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }

        private fun remainingProviders(
            schema: String,
            contentId: UUID,
        ): List<String> =
            dataSource.connection.use { conn ->
                val sql =
                    "SELECT provider FROM $schema.content_external_id " +
                        "WHERE content_id = ? ORDER BY position"
                conn.prepareStatement(sql).use { ps ->
                    ps.setObject(1, contentId)
                    ps.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) add(rs.getString(1))
                        }
                    }
                }
            }

        private fun constraintValidated(schema: String): Boolean =
            dataSource.connection.use { conn ->
                val sql =
                    """
                    SELECT c.convalidated
                    FROM pg_constraint c
                    JOIN pg_namespace n ON n.oid = c.connamespace
                    WHERE n.nspname = ? AND c.conname = 'content_external_id_storable_provider_chk'
                    """.trimIndent()
                conn.prepareStatement(sql).use { ps ->
                    ps.setString(1, schema)
                    ps.executeQuery().use { rs ->
                        assertThat(rs.next()).isTrue()
                        rs.getBoolean(1)
                    }
                }
            }

        private fun assertForbiddenInsertsRejected(
            schema: String,
            contentId: UUID,
        ) {
            dataSource.connection.use { conn ->
                val sql =
                    """
                    INSERT INTO $schema.content_external_id (provider, external_id, content_id, position)
                    VALUES (?, 'new-id', ?, 3)
                    """.trimIndent()
                for (forbidden in listOf("spotify", "anilist")) {
                    assertThrows<SQLException> {
                        conn.prepareStatement(sql).use { ps ->
                            ps.setString(1, forbidden)
                            ps.setObject(2, contentId)
                            ps.executeUpdate()
                        }
                    }
                }
            }
        }

        private fun executeSql(sql: String) {
            dataSource.connection.use { conn ->
                conn.createStatement().use { it.execute(sql) }
            }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
