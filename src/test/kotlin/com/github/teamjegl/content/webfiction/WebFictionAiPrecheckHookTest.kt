package com.github.teamjegl.content.webfiction

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.Unprocessable
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.webfiction.adapter.WebFictionProperties
import com.github.teamjegl.content.webfiction.application.WebFictionAiPrecheckHook
import com.github.teamjegl.content.webfiction.application.WebFictionPrecheckOutcome
import com.github.teamjegl.content.webfiction.application.WebFictionPrecheckRequest
import com.github.teamjegl.content.webfiction.application.WebFictionWorkflowStore
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.ScrapingGuard
import com.github.teamjegl.content.webfiction.domain.VerificationMode
import com.github.teamjegl.content.webfiction.domain.VerificationStage
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies the AI primary pre-check extension point when explicitly enabled in the future (default is OFF).
 * Even when enabled, content remains PENDING until administrator verification.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    classes = [
        com.github.teamjegl.content.ContentApplication::class,
        WebFictionAiPrecheckHookTest.StubAiPrecheckConfig::class,
    ],
)
class WebFictionAiPrecheckHookTest
    @Autowired
    constructor(
        private val workflowStore: WebFictionWorkflowStore,
        private val recorder: RecordingAiPrecheckHook,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val user = MockIssuer.user("content.catalog:read content.catalog:write")

        @Test
        fun `when ai precheck is enabled, hook runs on metadata only and still waits for admin approval`() {
            val response =
                call(
                    """{"categoryKey":"webnovel","title":"연결점 검증 웹소설","tags":["판타지"]}""",
                )
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            val body = json.readTree(response.body())
            assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")

            val contentId = UUID.fromString(body.path("contentId").asText())
            val workflow = checkNotNull(workflowStore.find(contentId))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.AI_PRIMARY_THEN_ADMIN)
            assertThat(workflow.stage).isEqualTo(VerificationStage.AI_PRECHECK_COMPLETED)
            assertThat(workflow.aiPrecheckStatus).isEqualTo(AiPrecheckStatus.PASSED)
            assertThat(workflow.aiPrecheckSummary).isEqualTo("METADATA_CHECK_OK")
            assertThat(recorder.seen.map { it.contentId }).contains(contentId)
            assertThat(recorder.txActiveAtInvocation).containsOnly(false)
        }

        @Test
        fun `hook failure degrades gracefully to FAILED precheck while keeping admin review pending`() {
            val response = call("""{"categoryKey":"webtoon","title":"TRIGGER_FAIL"}""")
            assertThat(response.statusCode()).isEqualTo(201)
            val body = json.readTree(response.body())
            assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")

            val contentId = UUID.fromString(body.path("contentId").asText())
            val workflow = checkNotNull(workflowStore.find(contentId))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.AI_PRIMARY_THEN_ADMIN)
            assertThat(workflow.aiPrecheckStatus).isEqualTo(AiPrecheckStatus.FAILED)
        }

        @Test
        fun `ai precheck enforces configured timeout-ms and degrades to FAILED without blocking`() {
            val started = System.nanoTime()
            val response = call("""{"categoryKey":"webtoon","title":"TRIGGER_TIMEOUT"}""")
            val elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis()

            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            assertThat(elapsedMs).isLessThan(1200L)
            val body = json.readTree(response.body())
            assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")

            val contentId = UUID.fromString(body.path("contentId").asText())
            val workflow = checkNotNull(workflowStore.find(contentId))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.AI_PRIMARY_THEN_ADMIN)
            assertThat(workflow.stage).isEqualTo(VerificationStage.AI_PRECHECK_COMPLETED)
            assertThat(workflow.aiPrecheckStatus).isEqualTo(AiPrecheckStatus.FAILED)
            assertThat(workflow.aiPrecheckSummary).isEqualTo("AI_PRECHECK_TIMEOUT")
        }

        @Test
        fun `hook returning DISABLED falls back cleanly to ADMIN_ONLY without 500`() {
            val response = call("""{"categoryKey":"webnovel","title":"TRIGGER_DISABLED"}""")
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            val contentId = UUID.fromString(json.readTree(response.body()).path("contentId").asText())
            val workflow = checkNotNull(workflowStore.find(contentId))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.ADMIN_ONLY)
            assertThat(workflow.stage).isEqualTo(VerificationStage.AWAITING_ADMIN_REVIEW)
            assertThat(workflow.aiPrecheckStatus).isEqualTo(AiPrecheckStatus.DISABLED)
        }

        @Test
        fun `default properties keep ai precheck off and scraping guard blocks outbound web-fiction hosts`() {
            val defaults = WebFictionProperties()
            assertThat(defaults.aiPrecheckEnabled).isFalse()
            assertThat(defaults.scrapingGuard.enabled).isTrue()
            assertThrows<IllegalArgumentException> {
                WebFictionProperties(scrapingGuard = WebFictionProperties.ScrapingGuardProperties(enabled = false))
            }
            assertThrows<IllegalArgumentException> {
                WebFictionProperties(
                    scrapingGuard = WebFictionProperties.ScrapingGuardProperties(blockedHosts = emptyList()),
                )
            }
            assertThrows<IllegalArgumentException> {
                WebFictionProperties(
                    scrapingGuard = WebFictionProperties.ScrapingGuardProperties(blockedHosts = listOf("  ")),
                )
            }

            val guard =
                ScrapingGuard(
                    blockedHosts = defaults.scrapingGuard.blockedHosts.toSet(),
                    blockedProviderTokens = defaults.scrapingGuard.blockedProviderTokens.toSet(),
                )
            assertThrows<Unprocessable> { guard.assertOutboundAllowed(URI.create("https://comic.naver.com/webtoon")) }
            assertThrows<Unprocessable> { guard.assertOutboundAllowed(URI.create("https://m.page.kakao.com/home")) }
            guard.assertOutboundAllowed(URI.create("https://api.themoviedb.org/3/movie/550"))
        }

        private fun call(body: String): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/contents"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer $user")
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", newId().toString())
                    .POST(BodyPublishers.ofString(body))
                    .build()
            return http.send(request, HttpResponse.BodyHandlers.ofString())
        }

        @TestConfiguration
        class StubAiPrecheckConfig {
            @Bean
            @Primary
            fun recordingAiPrecheckHook(): RecordingAiPrecheckHook = RecordingAiPrecheckHook()
        }

        class RecordingAiPrecheckHook : WebFictionAiPrecheckHook {
            val seen = CopyOnWriteArrayList<WebFictionPrecheckRequest>()
            val txActiveAtInvocation = CopyOnWriteArrayList<Boolean>()

            override fun precheck(request: WebFictionPrecheckRequest): WebFictionPrecheckOutcome {
                seen += request
                txActiveAtInvocation += TransactionSynchronizationManager.isActualTransactionActive()
                return when (request.title) {
                    "TRIGGER_FAIL" -> {
                        error("simulated ai precheck failure")
                    }

                    "TRIGGER_DISABLED" -> {
                        WebFictionPrecheckOutcome(AiPrecheckStatus.DISABLED)
                    }

                    "TRIGGER_TIMEOUT" -> {
                        Thread.sleep(1500L)
                        WebFictionPrecheckOutcome(AiPrecheckStatus.PASSED, "LATE")
                    }

                    else -> {
                        WebFictionPrecheckOutcome(AiPrecheckStatus.PASSED, "METADATA_CHECK_OK")
                    }
                }
            }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("content.webfiction.ai-precheck.enabled") { true }
                registry.add("content.webfiction.ai-precheck.timeout-ms") { 200 }
            }
        }
    }
