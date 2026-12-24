package com.github.teamjegl.content.webfiction

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.webfiction.application.WebFictionWorkflowStore
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.VerificationMode
import com.github.teamjegl.content.webfiction.domain.VerificationStage
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/**
 * Reviewer reproduction for PR #13 item 2:
 * Enabling content.webfiction.ai-precheck.enabled=true without a real hook bean must NOT return 500;
 * it skips pre-check and keeps the request in ADMIN_ONLY / AWAITING_ADMIN_REVIEW.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebFictionAiPrecheckFlagOnlyApiTest
    @Autowired
    constructor(
        private val workflowStore: WebFictionWorkflowStore,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val user = MockIssuer.user("content.catalog:read content.catalog:write")

        @Test
        fun `enabling ai precheck flag without a real hook skips precheck and stays ADMIN_ONLY without 500`() {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/contents"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer $user")
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", newId().toString())
                    .POST(BodyPublishers.ofString("""{"categoryKey":"webtoon","title":"플래그만 켠 웹툰"}"""))
                    .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())

            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            assertThat(OpenApiContract.violations("Content", response.body())).isEmpty()
            val body = json.readTree(response.body())
            assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")

            val contentId = UUID.fromString(body.path("contentId").asText())
            val workflow = checkNotNull(workflowStore.find(contentId))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.ADMIN_ONLY)
            assertThat(workflow.stage).isEqualTo(VerificationStage.AWAITING_ADMIN_REVIEW)
            assertThat(workflow.aiPrecheckStatus).isEqualTo(AiPrecheckStatus.DISABLED)
            assertThat(workflow.aiPrecheckedAt).isNull()
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("content.webfiction.ai-precheck.enabled") { true }
            }
        }
    }
