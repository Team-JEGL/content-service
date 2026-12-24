package com.github.teamjegl.content.external.adapter

import com.github.teamjegl.content.external.application.ExternalProviderService
import com.github.teamjegl.content.shared.domain.DependencyUnavailable
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.webfiction.domain.ScrapingGuard
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

@Component
class ExternalHttpClient(
    private val properties: ExternalProviderProperties,
    private val mapper: JsonMapper,
    private val scrapingGuard: ScrapingGuard,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val permits = Semaphore(properties.maxConcurrent)
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofMillis(properties.timeoutMs))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    fun getJson(
        provider: String,
        uri: URI,
        headers: Map<String, String> = emptyMap(),
    ): JsonNode {
        val safeUri = validatedUri(uri)
        scrapingGuard.assertOutboundAllowed(safeUri)
        val builder = HttpRequest.newBuilder(safeUri).GET()
        headers.forEach(builder::header)
        return executeJson(provider, builder)
    }

    fun postJson(
        provider: String,
        uri: URI,
        payload: Map<String, Any?>,
        headers: Map<String, String> = emptyMap(),
    ): JsonNode {
        val safeUri = validatedUri(uri)
        scrapingGuard.assertOutboundAllowed(safeUri)
        val body = mapper.writeValueAsBytes(payload)
        val builder =
            HttpRequest
                .newBuilder(safeUri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        headers.forEach(builder::header)
        return executeJson(provider, builder)
    }

    private fun executeJson(
        provider: String,
        builder: HttpRequest.Builder,
    ): JsonNode {
        acquirePermit(provider)
        return try {
            val request =
                builder
                    .header("Accept", "application/json")
                    .timeout(Duration.ofMillis(properties.timeoutMs))
                    .build()
            val response =
                client.send(
                    request,
                    HttpResponse.BodyHandlers.limiting(
                        HttpResponse.BodyHandlers.ofByteArray(),
                        properties.maxResponseBytes,
                    ),
                )
            parseResponse(provider, response)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            failDependency(provider, "interrupted", failure)
        } catch (failure: IOException) {
            failDependency(provider, "io", failure)
        } catch (failure: JacksonException) {
            failDependency(provider, "json", failure)
        } finally {
            permits.release()
        }
    }

    private fun acquirePermit(provider: String) {
        val acquired =
            try {
                permits.tryAcquire(properties.timeoutMs, TimeUnit.MILLISECONDS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                failDependency(provider, "permit-interrupted", failure)
            }
        if (!acquired) {
            logger.warn("External provider concurrency limit reached provider={}", provider)
            throw DependencyUnavailable()
        }
    }

    private fun failDependency(
        provider: String,
        stage: String,
        failure: Throwable,
    ): Nothing {
        logger.warn(
            "External provider call failed provider={} stage={} reason={}",
            provider,
            stage,
            failure.javaClass.simpleName,
        )
        throw DependencyUnavailable()
    }

    private fun parseResponse(
        provider: String,
        response: HttpResponse<ByteArray>,
    ): JsonNode =
        when (response.statusCode()) {
            HttpURLConnection.HTTP_OK -> {
                mapper.readTree(response.body())
            }

            HttpURLConnection.HTTP_NOT_FOUND -> {
                throw ResourceNotFound(ExternalProviderService.EXTERNAL_NOT_FOUND)
            }

            else -> {
                logger.warn("External provider non-200 response provider={} status={}", provider, response.statusCode())
                throw DependencyUnavailable()
            }
        }

    companion object {
        fun validatedUri(uri: URI): URI {
            require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
                "Invalid external provider URI"
            }
            require(uri.fragment == null) { "External provider URI must not contain a fragment" }
            return uri
        }

        fun buildUri(
            baseUrl: String,
            path: String,
            query: Map<String, String> = emptyMap(),
        ): URI {
            val normalizedBase = baseUrl.trimEnd('/')
            val normalizedPath = if (path.startsWith("/")) path else "/$path"
            val querySuffix =
                if (query.isEmpty()) {
                    ""
                } else {
                    query.entries.joinToString("&", prefix = "?") { (key, value) ->
                        "${encode(key)}=${encode(value)}"
                    }
                }
            return validatedUri(URI.create("$normalizedBase$normalizedPath$querySuffix"))
        }

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
    }
}
