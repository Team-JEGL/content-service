package com.github.teamjegl.content

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.io.File

/** One PostgreSQL container shared by every Spring test class (one test set per run). */
object TestDatabase {
    private val postgres =
        PostgreSQLContainer("postgres:17.7-alpine")
            .withCommand("postgres", "-c", "max_connections=300")
            .apply { start() }

    fun register(
        registry: DynamicPropertyRegistry,
        kafka: Boolean = false,
    ) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl)
        registry.add("spring.datasource.username", postgres::getUsername)
        registry.add("spring.datasource.password", postgres::getPassword)
        registry.add("content.kafka.enabled") { kafka }
        registry.add("content.security.issuer", MockIssuer::issuer)
        registry.add("content.security.jwk-set-uri", MockIssuer::jwks)
    }
}

/** Started on first use only, by the outbox relay test. */
object TestKafka {
    val container: KafkaContainer by lazy {
        KafkaContainer(DockerImageName.parse("apache/kafka-native:4.1.0")).apply { start() }
    }
}

/** Validates real HTTP bodies against component schemas of the repository OpenAPI document. */
object OpenApiContract {
    private val document: JsonNode = YAMLMapper().readTree(File("contracts/openapi/content-service.openapi.yaml"))
    private val json = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build()

    fun violations(
        schema: String,
        body: String,
    ): List<String> {
        val root = document.deepCopy<ObjectNode>()
        root.put("\$schema", "https://json-schema.org/draft/2020-12/schema")
        root.put("\$ref", "#/components/schemas/$schema")
        return factory.getSchema(root, config).validate(json.readTree(body)).map { it.message }
    }

    fun document(): JsonNode = document
}
