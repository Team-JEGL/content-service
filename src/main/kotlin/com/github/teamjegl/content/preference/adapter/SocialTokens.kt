package com.github.teamjegl.content.preference.adapter

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

internal class SocialTokens(
    private val tokenUrl: String,
    private val clientSecret: String,
    private val clientId: String,
    private val clock: Clock,
) {
    class Token(
        val value: String,
        val refreshAt: Instant,
    )

    private val cached = AtomicReference<Token>()
    private val lock = ReentrantLock()

    fun reject(token: Token) {
        cached.compareAndSet(token, null)
    }

    fun current(deadline: Long): Token {
        cached.get()?.takeIf { clock.instant() < it.refreshAt }?.let { return it }
        check(lock.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
        try {
            val now = clock.instant()
            return cached.get()?.takeIf { now < it.refreshAt } ?: issue(now, deadline).also(cached::set)
        } finally {
            lock.unlock()
        }
    }

    private fun issue(
        now: Instant,
        deadline: Long,
    ): Token {
        val uri = endpoint(tokenUrl)
        val form =
            mapOf(
                "grant_type" to "client_credentials",
                "scope" to SCOPE,
                "client_id" to clientId,
                "client_assertion_type" to "urn:ietf:params:oauth:client-assertion-type:jwt-bearer",
                "client_assertion" to assertion(now),
            ).entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val request =
            HttpRequest
                .newBuilder(uri)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
        val root = json(send(request, deadline))
        require(root.required("token_type").stringValue().equals("Bearer", true))
        require(!root.has("scope") || root.required("scope").stringValue() == SCOPE)
        val value = root.required("access_token").stringValue()
        require(value != null && BEARER.matches(value))
        val expiry = root.required("expires_in")
        require(expiry.isIntegralNumber && expiry.canConvertToLong() && expiry.longValue() > 0)
        val seconds = expiry.longValue()
        return Token(value, now.plusSeconds(seconds - minOf(60L, seconds / 2)))
    }

    private fun assertion(now: Instant): String {
        val key = RSAKey.parse(clientSecret)
        require(!key.keyID.isNullOrBlank() && clientId.isNotBlank())
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(clientId)
                .subject(clientId)
                .audience(tokenUrl)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(60)))
                .jwtID(UUID.randomUUID().toString())
                .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build()
        return SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
    }

    private companion object {
        const val SCOPE = "social.relationship.internal:read"
        val BEARER = Regex("[a-zA-Z0-9._~+/-]+=*")
    }
}
