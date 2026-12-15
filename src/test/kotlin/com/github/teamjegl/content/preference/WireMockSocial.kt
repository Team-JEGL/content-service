package com.github.teamjegl.content.preference

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2
import com.github.tomakehurst.wiremock.http.ResponseDefinition
import com.github.tomakehurst.wiremock.stubbing.ServeEvent
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.springframework.test.context.DynamicPropertyRegistry
import java.util.UUID

internal class WireMockSocial : ResponseDefinitionTransformerV2 {
    private val server = WireMockServer(options().dynamicPort().extensions(this))
    private val json = ObjectMapper()
    private val secret = RSAKeyGenerator(2048).keyID("test").generate().toJSONString()

    @Volatile
    var following: Set<Pair<UUID, UUID>> = emptySet()

    @Volatile
    var blocks: Set<Pair<UUID, UUID>> = emptySet()

    fun register(registry: DynamicPropertyRegistry) {
        server.start()
        registry.add("content.social.base-url") { server.baseUrl() }
        registry.add("content.social.token-url") { server.baseUrl() + "/oauth2/token" }
        registry.add("content.social.client-secret") { secret }
    }

    fun shutdownServer() = server.stop()

    fun reset() {
        following = emptySet()
        blocks = emptySet()
        server.resetAll()
        server.stubFor(
            post("/oauth2/token")
                .withFormParam("grant_type", equalTo("client_credentials"))
                .withFormParam("client_id", equalTo("svc-content"))
                .withFormParam("scope", equalTo("social.relationship.internal:read"))
                .willReturn(okJson("""{"access_token":"test-social","token_type":"Bearer","expires_in":3600}""")),
        )
        server.stubFor(
            post(LOOKUP)
                .withHeader("Authorization", equalTo("Bearer test-social"))
                .willReturn(aResponse().withTransformers(name)),
        )
    }

    fun unavailable() {
        server.stubFor(post(LOOKUP).atPriority(1).willReturn(aResponse().withStatus(503)))
    }

    fun requests() = server.findAll(postRequestedFor(urlEqualTo(LOOKUP))).map { json.readTree(it.body) }

    override fun getName() = "relationships"

    override fun applyGlobally() = false

    override fun transform(event: ServeEvent): ResponseDefinition {
        val body = json.readTree(event.request.body)
        val viewer = UUID.fromString(body.required("viewerId").asText())
        val items =
            body.required("authorIds").map {
                val author = UUID.fromString(it.asText())
                val blocked = (viewer to author) in blocks || (author to viewer) in blocks
                val follows = !blocked && (viewer to author) in following
                mapOf("authorId" to author, "following" to follows, "blocked" to blocked)
            }
        return okJson(json.writeValueAsString(mapOf("items" to items))).build()
    }

    private companion object {
        const val LOOKUP = "/api/v1/internal/relationships/lookup"
    }
}
