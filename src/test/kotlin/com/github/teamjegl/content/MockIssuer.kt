package com.github.teamjegl.content

import com.github.teamjegl.content.shared.domain.newId
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Instant

/** Local issuer: serves a JWKS over loopback HTTP and signs RS256 access tokens for tests. */
object MockIssuer {
    private val key = RSAKeyGenerator(2048).keyID("test-key").generate()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/jwks") { exchange ->
                val json = JWKSet(key.toPublicJWK()).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, json.size.toLong())
                exchange.responseBody.use { it.write(json) }
            }
            start()
        }

    val issuer = "http://127.0.0.1:${server.address.port}"
    val jwks = "$issuer/jwks"

    /** A user token issued to web-bff. [mfa] adds `mfa` to `amr`. */
    fun user(
        scope: String,
        mfa: Boolean = false,
        overrides: Map<String, Any> = emptyMap(),
    ): String {
        val now = Instant.now().epochSecond
        val claims =
            mapOf(
                "sub" to newId().toString(),
                "client_id" to "web-bff",
                "roles" to listOf("TEST_OPERATOR"),
                "sid" to newId().toString(),
                "auth_time" to now,
                "amr" to if (mfa) listOf("pwd", "mfa", "otp") else listOf("pwd"),
            )
        return sign(scope, claims + overrides)
    }

    /** A client_credentials token: subject equals client_id and there are no user claims. */
    fun service(
        clientId: String,
        scope: String,
    ): String = sign(scope, mapOf("sub" to clientId, "client_id" to clientId))

    private fun sign(
        scope: String,
        extra: Map<String, Any>,
    ): String {
        val now = Instant.now().epochSecond
        val claims =
            mutableMapOf<String, Any>(
                "iss" to issuer,
                "aud" to listOf("content-service", "another-service"),
                "exp" to now + 600,
                "iat" to now,
                "jti" to newId().toString(),
                "scope" to scope,
            )
        claims.putAll(extra)
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID(key.keyID)
                .type(JOSEObjectType("at+jwt"))
                .build()
        return JWSObject(header, Payload(claims)).apply { sign(RSASSASigner(key)) }.serialize()
    }
}
